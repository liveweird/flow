package ch.nokillswit

import ch.nokillswit.auth.LoginResponse
import ch.nokillswit.auth.RefreshRequest
import ch.nokillswit.auth.sso.SSO_CALLBACK_PATH
import ch.nokillswit.auth.sso.SSO_COOKIE_NAME
import ch.nokillswit.auth.sso.SSO_EXCHANGE_PATH
import ch.nokillswit.auth.sso.SSO_START_PATH
import ch.nokillswit.auth.sso.SsoExchangeRequest
import ch.nokillswit.auth.sso.SsoHttp
import ch.nokillswit.auth.sso.SsoHttpKey
import ch.nokillswit.auth.sso.SsoHttpResponse
import ch.nokillswit.flowusers.Feature
import ch.nokillswit.flowusers.FlowUserFeaturesUpdateRequest
import ch.nokillswit.flowusers.FlowUserResponse
import ch.nokillswit.flowusers.FlowUserRole
import ch.nokillswit.flowusers.FlowUserService.FlowUsers
import ch.nokillswit.flowusers.FlowUserUpdateRequest
import ch.nokillswit.plugins.JwtConfigKey
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.auth0.jwt.exceptions.SignatureVerificationException
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.cookie
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.decodeURLPart
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.time.Instant
import java.util.Base64
import java.util.Date
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SsoLoginTest {
    @Test
    fun `Okta is off by default and password sign in stays available`() = testApplication {
        usePostgresTestcontainer()
        val api = jsonClient()
        val response = api.get("/api/v1/login/options")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
        assertEquals(JsonNull, response.body<JsonObject>()["sso"])
        assertEquals(HttpStatusCode.NotFound, api.get(SSO_START_PATH).status)
        assertEquals(HttpStatusCode.NotFound, api.get(SSO_CALLBACK_PATH).status)
        assertEquals(HttpStatusCode.NotFound, api.postJson(SSO_EXCHANGE_PATH, SsoExchangeRequest("unused")).status)
        val email = uniqueEmail("sso-off")
        TestUsers.seed(email, "test-password-123", role = FlowUserRole.USER)
        assertEquals(HttpStatusCode.OK, authedClient(email, "test-password-123").get("/api/v1/teams").status)
    }

    @Test
    fun `only admins can approve and email or MFA changes clear approval`() = testApplication {
        usePostgresTestcontainer()
        val adminEmail = uniqueEmail("sso-admin")
        val userEmail = uniqueEmail("sso-user")
        TestUsers.seed(adminEmail, "test-password-123")
        val id = TestUsers.seed(userEmail, "test-password-123", role = FlowUserRole.USER)
        val admin = authedClient(adminEmail, "test-password-123")
        val user = authedClient(userEmail, "test-password-123")
        val path = "/api/v1/flow-users/$id"
        val request = FlowUserUpdateRequest("Okta User", userEmail, emptyList(), ssoAllowed = true)

        assertEquals(HttpStatusCode.Forbidden, user.putJson(path, request).status)
        assertFalse(admin.get(path).body<FlowUserResponse>().ssoAllowed)
        assertEquals(HttpStatusCode.NoContent, admin.putJson(path, request).status)
        assertTrue(admin.get(path).body<FlowUserResponse>().ssoAllowed)

        val changed = request.copy(email = uniqueEmail("sso-new"))
        assertEquals(HttpStatusCode.NoContent, admin.putJson(path, changed).status)
        assertFalse(admin.get(path).body<FlowUserResponse>().ssoAllowed)
        assertEquals(HttpStatusCode.NoContent, admin.putJson(path, changed).status)
        assertTrue(admin.get(path).body<FlowUserResponse>().ssoAllowed)

        assertEquals(HttpStatusCode.NoContent, admin.putJson("$path/features", FlowUserFeaturesUpdateRequest(emptyList())).status)
        assertFalse(admin.get(path).body<FlowUserResponse>().ssoAllowed)
        assertEquals(HttpStatusCode.NoContent, admin.putJson(path, changed).status)
        assertFalse(admin.get(path).body<FlowUserResponse>().ssoAllowed)
        assertEquals(
            HttpStatusCode.NoContent,
            admin.putJson("$path/features", FlowUserFeaturesUpdateRequest(listOf(Feature.MFA))).status,
        )
        assertFalse(admin.get(path).body<FlowUserResponse>().ssoAllowed)
    }

    @Test
    fun `Okta exchange is browser bound and rotated sessions cannot outlive approval`() = testApplication {
        val email = uniqueEmail("sso-success")
        val stub = StubSso(email)
        val api = ssoClient(stub)
        val admin = seededClient("sso-approver", FlowUserRole.ADMIN)
        val id = TestUsers.seed(email, "local-password", role = FlowUserRole.USER)
        val account = "/api/v1/flow-users/$id"
        val approval = FlowUserUpdateRequest("Okta User", email, emptyList(), ssoAllowed = true)
        assertEquals(HttpStatusCode.NoContent, admin.putJson(account, approval).status)
        val (attempt, code) = api.handoff(stub)
        assertEquals(HttpStatusCode.Unauthorized, api.exchange(code, "unrelated-browser").status)
        assertEquals(HttpStatusCode.BadRequest, api.exchange("invalid-format", attempt).status)
        val accepted = api.exchange(code, attempt)
        assertEquals(HttpStatusCode.OK, accepted.status)
        assertEquals("no-store", accepted.headers[HttpHeaders.CacheControl])
        val session = accepted.body<LoginResponse>()
        assertEquals(id, session.userId)
        assertEquals(emptyList(), session.roles)
        assertEquals(HttpStatusCode.Unauthorized, api.exchange(code, attempt).status)
        assertEquals(HttpStatusCode.OK, api.get(account) { header(HttpHeaders.Authorization, "Bearer ${session.token}") }.status)

        val jwt = application.attributes[JwtConfigKey]
        assertFailsWith<SignatureVerificationException> {
            JWT.require(Algorithm.HMAC256(jwt.secret)).build().verify(session.token)
        }
        val rotated = api.postJson("/api/v1/refresh", RefreshRequest(session.refreshToken)).body<LoginResponse>()
        val firstExpiry = JWT.decode(session.refreshToken).getClaim("ssoExpiresAt").asLong()
        assertNotNull(firstExpiry)
        assertEquals(firstExpiry, JWT.decode(rotated.refreshToken).getClaim("ssoExpiresAt").asLong())

        val local = authedClient(email, "local-password")
        assertEquals(HttpStatusCode.NoContent, admin.putJson(account, approval.copy(ssoAllowed = false)).status)
        assertEquals(HttpStatusCode.NoContent, admin.putJson(account, approval).status)
        assertEquals(HttpStatusCode.Unauthorized, api.get(account) { header(HttpHeaders.Authorization, "Bearer ${rotated.token}") }.status)
        assertEquals(HttpStatusCode.Unauthorized, api.postJson("/api/v1/refresh", RefreshRequest(rotated.refreshToken)).status)
        assertEquals(HttpStatusCode.OK, local.get(account).status)
    }

    @Test
    fun `a pending handoff is invalid after promotion and a deleted identity cannot move accounts`() = testApplication {
        val email = uniqueEmail("sso-retired")
        val stub = StubSso(email)
        val api = ssoClient(stub)
        val admin = seededClient("sso-admin", FlowUserRole.ADMIN)
        val id = TestUsers.seed(email, "local-password", role = FlowUserRole.USER)
        val account = "/api/v1/flow-users/$id"
        val approval = FlowUserUpdateRequest("Okta User", email, emptyList(), ssoAllowed = true)
        assertEquals("/login#sso_error=not_allowed", api.callback(stub).second.headers[HttpHeaders.Location])
        assertEquals(HttpStatusCode.NoContent, admin.putJson(account, approval).status)
        val (attempt, code) = api.handoff(stub)
        assertEquals(HttpStatusCode.NoContent, admin.putJson(account, approval.copy(roles = listOf(FlowUserRole.ADMIN))).status)
        assertEquals(HttpStatusCode.Unauthorized, api.exchange(code, attempt).status)
        assertEquals("/login#sso_error=not_allowed", api.callback(stub).second.headers[HttpHeaders.Location])
        assertEquals(HttpStatusCode.NoContent, admin.delete(account).status)
        val replacement = TestUsers.seed(email, "another-password", role = FlowUserRole.USER)
        assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/flow-users/$replacement", approval).status)
        assertEquals("/login#sso_error=not_allowed", api.callback(stub).second.headers[HttpHeaders.Location])
    }

    @Test
    fun `legacy email updates do not carry approval or SSO tokens to the new address`() = testApplication {
        val email = uniqueEmail("sso-legacy")
        val stub = StubSso(email)
        val api = ssoClient(stub)
        val admin = seededClient("sso-approver", FlowUserRole.ADMIN)
        val id = TestUsers.seed(email, "local-password", role = FlowUserRole.USER)
        val account = "/api/v1/flow-users/$id"
        assertEquals(
            HttpStatusCode.NoContent,
            admin.putJson(account, FlowUserUpdateRequest("Okta User", email, emptyList(), ssoAllowed = true)).status,
        )
        val (attempt, code) = api.handoff(stub)
        val session = api.exchange(code, attempt).body<LoginResponse>()
        val newEmail = uniqueEmail("new-address")
        // Simulate an email update by a build without the SSO columns in its user service.
        suspendTransaction(sharedDatabaseForTests()) {
            FlowUsers.update({ FlowUsers.id eq id }) { it[FlowUsers.email] = newEmail }
        }
        assertFalse(admin.get(account).body<FlowUserResponse>().ssoAllowed)
        assertEquals(HttpStatusCode.Unauthorized, api.get(account) { header(HttpHeaders.Authorization, "Bearer ${session.token}") }.status)
        assertEquals(HttpStatusCode.Unauthorized, api.postJson("/api/v1/refresh", RefreshRequest(session.refreshToken)).status)
        stub.email = newEmail
        assertEquals("/login#sso_error=not_allowed", api.callback(stub).second.headers[HttpHeaders.Location])
    }

    @Test
    fun `a throttled browser callback returns to sign in without its query`() = testApplication {
        val api = ssoClient(StubSso(uniqueEmail("sso-throttled")), "security.rateLimit.ssoPerMinute" to "1")
        assertEquals(HttpStatusCode.Found, api.get(SSO_START_PATH).status)
        val response = api.get("$SSO_CALLBACK_PATH?code=test-code&state=sensitive-state")
        assertEquals(HttpStatusCode.Found, response.status)
        assertEquals("/login#sso_error=failed", response.headers[HttpHeaders.Location])
        assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
    }

    private suspend fun ApplicationTestBuilder.ssoClient(stub: StubSso, vararg overrides: Pair<String, String>): HttpClient {
        configureApp(
            "sso.enabled" to "true",
            "sso.issuer" to TEST_ISSUER,
            "sso.clientId" to TEST_CLIENT_ID,
            "sso.clientSecret" to TEST_CLIENT_SECRET,
            "sso.redirectUri" to "http://localhost$SSO_CALLBACK_PATH",
            *overrides,
        )
        application { attributes.put(SsoHttpKey, stub) }
        startApplication()
        return createClient {
            followRedirects = false
            flowTestClientDefaults()
        }
    }

    private suspend fun HttpClient.handoff(stub: StubSso): Pair<String, String> {
        val (cookie, response) = callback(stub)
        val location = assertNotNull(response.headers[HttpHeaders.Location])
        assertTrue(location.startsWith("/login/sso#code="), location)
        return cookie to location.substringAfter("#code=")
    }

    private suspend fun HttpClient.callback(stub: StubSso): Pair<String, HttpResponse> {
        val started = get(SSO_START_PATH)
        assertEquals(HttpStatusCode.Found, started.status)
        assertEquals("no-store", started.headers[HttpHeaders.CacheControl])
        val header = assertNotNull(started.headers[HttpHeaders.SetCookie])
        assertTrue(header.contains("HttpOnly"))
        assertTrue(header.contains("SameSite=Lax"))
        val cookie = header.substringBefore(';').substringAfter('=').decodeURLPart()
        val authorization = Url(assertNotNull(started.headers[HttpHeaders.Location]))
        assertEquals("S256", authorization.parameters["code_challenge_method"])
        stub.nonce = assertNotNull(authorization.parameters["nonce"])
        val state = assertNotNull(authorization.parameters["state"])
        val result = get("$SSO_CALLBACK_PATH?code=test-code&state=$state") { cookie(SSO_COOKIE_NAME, cookie) }
        assertEquals(HttpStatusCode.Found, result.status)
        assertEquals("no-store", result.headers[HttpHeaders.CacheControl])
        return cookie to result
    }

    private suspend fun HttpClient.exchange(code: String, attempt: String): HttpResponse =
        post(SSO_EXCHANGE_PATH) {
            contentType(ContentType.Application.Json)
            cookie(SSO_COOKIE_NAME, attempt)
            setBody(SsoExchangeRequest(code))
        }

    private class StubSso(var email: String) : SsoHttp {
        lateinit var nonce: String
        private val subject = UUID.randomUUID().toString()

        override suspend fun getJson(url: String): SsoHttpResponse = when (url) {
            "$TEST_ISSUER/.well-known/openid-configuration" -> SsoHttpResponse(
                200,
                """{"issuer":"$TEST_ISSUER","authorization_endpoint":"$TEST_ISSUER/authorize",""" +
                    """"token_endpoint":"$TEST_ISSUER/token","jwks_uri":"$TEST_ISSUER/jwks"}""",
            )
            "$TEST_ISSUER/jwks" -> {
                val public = keyPair.public as RSAPublicKey
                val encoder = Base64.getUrlEncoder().withoutPadding()
                val modulus = encoder.encodeToString(public.modulus.toByteArray())
                val exponent = encoder.encodeToString(public.publicExponent.toByteArray())
                SsoHttpResponse(200, """{"keys":[{"kid":"test","kty":"RSA","n":"$modulus","e":"$exponent"}]}""")
            }
            else -> error("Unexpected IdP request")
        }

        override suspend fun postForm(url: String, fields: Map<String, String>, basicAuth: Pair<String, String>): SsoHttpResponse {
            assertEquals("$TEST_ISSUER/token", url)
            assertEquals(TEST_CLIENT_ID to TEST_CLIENT_SECRET, basicAuth)
            assertEquals("test-code", fields["code"])
            assertNotNull(fields["code_verifier"])
            val now = Instant.now()
            val token = JWT.create()
                .withKeyId("test")
                .withIssuer(TEST_ISSUER)
                .withAudience(TEST_CLIENT_ID)
                .withSubject(subject)
                .withIssuedAt(Date.from(now))
                .withExpiresAt(Date.from(now.plusSeconds(60)))
                .withClaim("email", email)
                .withClaim("email_verified", true)
                .withClaim("nonce", nonce)
                .sign(Algorithm.RSA256(keyPair.public as RSAPublicKey, keyPair.private as RSAPrivateKey))
            return SsoHttpResponse(200, """{"id_token":"$token"}""")
        }
    }

    companion object {
        private const val TEST_ISSUER = "http://localhost:9001"
        private const val TEST_CLIENT_ID = "flow-test-client"
        private const val TEST_CLIENT_SECRET = "flow-test-client-secret"
        private val keyPair by lazy { KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair() }
    }
}
