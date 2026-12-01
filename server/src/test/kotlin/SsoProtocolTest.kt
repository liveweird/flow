package ch.nokillswit

import ch.nokillswit.auth.sso.IdTokenRejectedException
import ch.nokillswit.auth.sso.IdTokenVerifier
import ch.nokillswit.auth.sso.SsoConfig
import ch.nokillswit.auth.sso.SsoConfigException
import ch.nokillswit.auth.sso.SsoDiscovery
import ch.nokillswit.auth.sso.SsoHttp
import ch.nokillswit.auth.sso.SsoHttpResponse
import ch.nokillswit.auth.sso.SsoStateCookie
import ch.nokillswit.auth.sso.SsoStore
import ch.nokillswit.auth.sso.SsoOutcome
import ch.nokillswit.auth.sso.SsoUpstreamException
import ch.nokillswit.auth.sso.bindHash
import ch.nokillswit.auth.sso.parseObject
import ch.nokillswit.flowusers.FlowUserRole
import ch.nokillswit.infra.db.R2dbcDatabaseKey
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.testApplication
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.Base64
import java.util.Date
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class SsoProtocolTest {
    private val base = arrayOf(
        "sso.enabled" to "true",
        "sso.issuer" to "https://tenant.okta.com/oauth2/default",
        "sso.clientId" to "client-1",
        "sso.clientSecret" to "super-secret-value",
    )

    private fun config(
        vararg overrides: Pair<String, String>,
        development: Boolean = true,
        appUrl: String? = "http://localhost:8084",
    ) = SsoConfig.fromConfig(MapApplicationConfig(*base, *overrides), development, appUrl)

    @Test
    fun `disabled SSO does not read provider configuration`() {
        assertNull(SsoConfig.fromConfig(MapApplicationConfig(), development = false, appUrl = null))
        assertNull(
            SsoConfig.fromConfig(
                MapApplicationConfig("sso.enabled" to "false", "sso.issuer" to "not a URL"),
                development = false,
                appUrl = null,
            ),
        )
    }

    @Test
    fun `enabled SSO validates URLs credentials and exact email domains`() {
        val value = assertNotNull(config("sso.allowedEmailDomains" to " @Example.com, corp.example.com "))
        assertEquals("http://localhost:8084/api/v1/login/sso/callback", value.redirectUri)
        assertTrue(value.isEmailAllowed("person@example.com"))
        assertFalse(value.isEmailAllowed("person@sub.example.com"))
        assertFailsWith<SsoConfigException> {
            config("sso.issuer" to "http://tenant.example.test", development = false, appUrl = "https://flow.test")
        }
        val failure = assertFailsWith<SsoConfigException> { config("sso.clientSecret" to " ") }
        assertTrue("sso.clientSecret" in failure.message.orEmpty())
        assertFalse("super-secret-value" in value.toString())
    }

    @Test
    fun `provider fingerprint and state cookie are bound to issuer and client`() {
        val first = assertNotNull(config())
        val other = assertNotNull(config("sso.clientId" to "client-2"))
        val otherPolicy = assertNotNull(config("sso.allowedEmailDomains" to "example.test"))
        assertNotEquals(first.providerHash, other.providerHash)
        assertNotEquals(first.providerHash, otherPolicy.providerHash)
        val clock = MutableSsoClock(1_000)
        val cookie = SsoStateCookie("jwt-secret", first.providerHash, clock)
        val sealed = cookie.seal(cookie.newAttempt())
        assertNotNull(cookie.open(sealed))
        assertNull(SsoStateCookie("jwt-secret", other.providerHash, clock).open(sealed))
        clock.millis += 10 * 60 * 1000 + 1
        assertNull(cookie.open(sealed))
    }

    @Test
    fun `provider JSON is refused before an adversarially deep tree is parsed`() {
        assertNull(parseObject("[".repeat(65) + "]".repeat(65)))
        assertNotNull(parseObject("""{"issuer":"https://issuer.example.test"}"""))
    }

    @Test
    fun `production discovery cannot steer the backchannel or browser to another origin`() = runBlocking {
        val issuer = "https://issuer.example.test"
        val value = assertNotNull(
            config(
                "sso.issuer" to issuer,
                "sso.redirectUri" to "https://flow.test/api/v1/login/sso/callback",
                development = false,
            ),
        )
        val http = object : SsoHttp {
            override suspend fun getJson(url: String) = SsoHttpResponse(
                200,
                """{"issuer":"$issuer","authorization_endpoint":"https://attacker.test/auth",${
                    "\"token_endpoint\":\"$issuer/token\",\"jwks_uri\":\"$issuer/keys\""
                }}""",
            )

            override suspend fun postForm(
                url: String,
                fields: Map<String, String>,
                basicAuth: Pair<String, String>,
            ) = error("not used")
        }
        assertFailsWith<SsoUpstreamException> { SsoDiscovery(value, { http }).endpoints() }
        Unit
    }

    @Test
    fun `ID token requires valid times verified email a matching audience and nonce`() = runBlocking {
        val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val publicKey = keyPair.public as RSAPublicKey
        val issuer = "https://issuer.example.test"
        val value = assertNotNull(
            config(
                "sso.issuer" to issuer,
                "sso.redirectUri" to "https://flow.test/api/v1/login/sso/callback",
                development = false,
            ),
        )
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val modulus = publicKey.modulus.toByteArray().let { if (it.first() == 0.toByte()) it.copyOfRange(1, it.size) else it }
        val jwks = """{"keys":[{"kty":"RSA","use":"sig","kid":"key-1","n":"${
            encoder.encodeToString(modulus)
        }","e":"${encoder.encodeToString(publicKey.publicExponent.toByteArray())}"}]}"""
        val http = object : SsoHttp {
            override suspend fun getJson(url: String): SsoHttpResponse = if (url.endsWith("openid-configuration")) {
                SsoHttpResponse(
                    200,
                    """{"issuer":"$issuer","authorization_endpoint":"$issuer/auth","token_endpoint":"$issuer/token",${
                        "\"jwks_uri\":\"$issuer/keys\""
                    }}""",
                )
            } else {
                SsoHttpResponse(200, jwks)
            }

            override suspend fun postForm(
                url: String,
                fields: Map<String, String>,
                basicAuth: Pair<String, String>,
            ) = error("not used")
        }
        val discovery = SsoDiscovery(value, { http })
        val verifier = IdTokenVerifier(value, discovery, { http })
        val now = System.currentTimeMillis()
        fun standardClaims() = JWT.create().withKeyId("key-1").withIssuer(issuer)
            .withAudience("client-1").withSubject("subject-1")
            .withClaim("email", "person@example.test").withClaim("email_verified", true)
            .withClaim("nonce", "nonce-1").withIssuedAt(Date(now)).withExpiresAt(Date(now + 60_000))
        val signer = Algorithm.RSA256(null, keyPair.private as RSAPrivateKey)
        val valid = standardClaims().sign(signer)
        assertEquals("subject-1", verifier.verify(valid, "nonce-1").subject)
        val invalid = listOf(
            standardClaims().withAudience("client-1", "untrusted-client").sign(signer),
            standardClaims().withNullClaim("exp").sign(signer),
            standardClaims().withNullClaim("iat").sign(signer),
            standardClaims().withClaim("nbf", "tomorrow").sign(signer),
        )
        for (token in invalid) {
            assertEquals("id_token_invalid", assertFailsWith<IdTokenRejectedException> { verifier.verify(token, "nonce-1") }.reason)
        }
        assertEquals("id_token_invalid", assertFailsWith<IdTokenRejectedException> { verifier.verify(valid, "different-nonce") }.reason)
        val unverified = standardClaims().withClaim("email_verified", "true").sign(signer)
        assertEquals(
            "email_unverified",
            assertFailsWith<IdTokenRejectedException> { verifier.verify(unverified, "nonce-1") }.reason,
        )
    }

    @Test
    fun `handoff is cross-instance single use and bound to browser and provider`() = testApplication {
        usePostgresTestcontainer()
        startApplication()
        val database = application.attributes[R2dbcDatabaseKey]
        val first = SsoStore(database)
        val second = SsoStore(database)
        val userId = TestUsers.seed(
            email = "sso-protocol-${UUID.randomUUID()}@example.test",
            password = "valid-test-password",
            role = FlowUserRole.USER,
        )
        val provider = "a".repeat(64)
        val browser = bindHash("browser-one")
        val code = first.issueHandoff(userId, 3, 5, provider, browser, SsoOutcome.LINKED)

        assertNull(second.consumeHandoff(code, "b".repeat(64), browser))
        assertNull(second.consumeHandoff(code, provider, bindHash("browser-two")))
        val handoff = assertNotNull(second.consumeHandoff(code, provider, browser))
        assertEquals(userId, handoff.userId)
        assertEquals(3, handoff.credentialRevision)
        assertEquals(5, handoff.ssoRevision)
        assertNull(first.consumeHandoff(code, provider, browser))
    }
}

private class MutableSsoClock(var millis: Long) : Clock() {
    override fun getZone(): ZoneId = ZoneId.of("UTC")
    override fun withZone(zone: ZoneId?): Clock = this
    override fun instant(): Instant = Instant.ofEpochMilli(millis)
}
