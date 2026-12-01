package ch.nokillswit.plugins

import ch.nokillswit.audit.audit
import ch.nokillswit.auth.AccessVerdict
import ch.nokillswit.auth.FlowJwtVerifiers
import ch.nokillswit.auth.SsoProviderHashKey
import ch.nokillswit.auth.TOKEN_TYPE_ACCESS
import ch.nokillswit.auth.TokenBlocklistServiceKey
import ch.nokillswit.auth.isSsoToken
import ch.nokillswit.auth.ssoSession
import ch.nokillswit.auth.strictLongClaim
import ch.nokillswit.infra.catchingFailures
import ch.nokillswit.infra.config.requireConfigLong
import ch.nokillswit.infra.maskedSecret
import com.auth0.jwt.JWT
import com.auth0.jwt.exceptions.JWTDecodeException
import com.auth0.jwt.interfaces.DecodedJWT
import io.ktor.http.auth.HttpAuthHeader
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.auth.jwt.*
import io.ktor.server.plugins.csrf.*
import io.ktor.util.AttributeKey

data class JwtConfig(
    val secret: String,
    val issuer: String,
    val audience: String,
    val realm: String,
    val accessExpiresInSeconds: Long,
    val refreshExpiresInSeconds: Long,
) {
    override fun toString(): String =
        "JwtConfig(secret=${maskedSecret(secret)}, issuer=$issuer, audience=$audience, realm=$realm, " +
            "accessExpiresInSeconds=$accessExpiresInSeconds, refreshExpiresInSeconds=$refreshExpiresInSeconds)"
}

/**
 * Set on the call when the token-blocklist lookup inside `validate` threw: the challenge answers
 * the catch-all's 500 instead of the 401 a missing principal would otherwise produce — an outage
 * must never read as an invalid bearer token (ported from Lettuce; see "JWT model" in
 * `.claude/docs/security.md`).
 */
private val BlocklistFailureKey = AttributeKey<Throwable>("BlocklistFailure")

/** Set on the call when the per-request check found a once-valid access token no longer acceptable (the `access.rejected` reason). */
private val AccessRejectionKey = AttributeKey<String>("AccessRejection")

/**
 * The coalescing window of the `access.rejected` audit event (one per user and reason per minute, like `rate_limit.exceeded`):
 * a client replaying a stale token on every request must not write a line per request. Read at request time, so a test can swap it.
 */
internal val AccessRejectionAuditKey = AttributeKey<RateLimitAuditThrottle>("AccessRejectionAudit")

val JwtConfigKey = AttributeKey<JwtConfig>("JwtConfig")

/** Upper bound (one year) for either token lifetime — far above any sane setting, far below the *1000 overflow. */
private const val MAX_TOKEN_LIFETIME_SECONDS = 365L * 24 * 3600

fun Application.configureSecurity() {
    // Fail closed like the sibling gates (http.exposeOpenApi, http.behindProxy): a missing or
    // blank property means the documented default — OFF — never an accidental install.
    val csrfEnabled = environment.config.propertyOrNull("security.csrf.enabled")?.getString()
        ?.takeIf { it.isNotBlank() }?.toBoolean() ?: false
    if (csrfEnabled) {
        install(CSRF) {
            allowOrigin("http://localhost:8084")
            originMatchesHost()
            checkHeader("X-CSRF-Token")
            // The plugin's default rejection is a text/plain 400 and runs before StatusPages —
            // emit the RFC 7807 body here so every error response stays problem+json.
            onFailure { message ->
                respondProblem(HttpStatusCode.BadRequest, "Cross-site request validation failed: $message")
            }
        }
    }
    val jwtConfig = JwtConfig(
        secret = environment.config.property("jwt.secret").getString(),
        issuer = environment.config.property("jwt.issuer").getString(),
        audience = environment.config.property("jwt.audience").getString(),
        realm = environment.config.property("jwt.realm").getString(),
        // Boot-validated (requireConfigLong): a non-numeric value, 0/negative (tokens born expired) or one
        // near Long.MAX_VALUE (overflows the millis arithmetic into an already-past expiry) refuses startup.
        accessExpiresInSeconds = requireConfigLong(
            environment.config, "jwt.accessExpiresInSeconds", min = 1, max = MAX_TOKEN_LIFETIME_SECONDS,
        ),
        refreshExpiresInSeconds = requireConfigLong(
            environment.config, "jwt.refreshExpiresInSeconds", min = 1, max = MAX_TOKEN_LIFETIME_SECONDS,
        ),
    )
    // Production uses a private 32-byte key encoded as 64 hex characters (the documented
    // `openssl rand -hex 32` format). The structural check cannot prove entropy; operators
    // must generate the key randomly. Development keeps its committed demo-key behavior.
    val burnedSecrets = setOf(
        "secret",
        // Committed to docker-compose.yaml for the local clone-&-run demo — public, thus burned.
        "dev-only-6923ce629cb95ce814e8e2464ca2c40124802f6b7738c1fced65ae115817faa8",
        // The k8s/secret.yaml template placeholder — applying the template verbatim must not boot.
        "CHANGE-ME-openssl-rand-hex-32",
    )
    val validKeyShape = jwtConfig.secret.matches(Regex("[0-9a-fA-F]{64}")) &&
        jwtConfig.secret.lowercase().toSet().size > 1
    if (jwtConfig.secret in burnedSecrets || !validKeyShape) {
        val message = "JWT secret must be a private 64-character hex key (openssl rand -hex 32)."
        if (developmentMode) log.warn("$message (permitted in development only)")
        else error(message)
    }
    attributes.put(JwtConfigKey, jwtConfig)
    attributes.put(AccessRejectionAuditKey, RateLimitAuditThrottle())
    val accessVerifiers = FlowJwtVerifiers(jwtConfig)
    authentication {
        jwt {
            realm = jwtConfig.realm
            verifier { header: HttpAuthHeader -> (header as? HttpAuthHeader.Single)?.blob?.let(accessVerifiers::forToken) }
            validate { credential -> accessPrincipal(credential, jwtConfig) }
            // The challenge runs outside StatusPages, so emit the RFC 7807 body here too.
            challenge { _, _ ->
                val failure = call.attributes.getOrNull(BlocklistFailureKey)
                if (failure != null) {
                    call.respondInternalError(failure)
                } else if (call.attributes.contains(AccessRejectionKey)) {
                    // One text for every reason (the reason is in the audit trail, not on the wire).
                    call.respondProblem(HttpStatusCode.Unauthorized, "Access token is no longer valid - refresh or sign in again")
                } else {
                    call.respondProblem(HttpStatusCode.Unauthorized, "Missing or invalid bearer token")
                }
            }
        }
    }
}

/**
 * The principal of one access token, or null (a `401` via the challenge). Structurally invalid tokens (wrong audience or
 * `typ`, no `jti`) are rejected without touching the database and without an audit event; a token that is ours but
 * lacks a claim the check needs (`malformed`) or whose account has moved on goes through [reject] (`access.rejected`).
 * The account check is ONE uncached statement ([ch.nokillswit.auth.TokenBlocklistService.accessVerdict]): blocklist,
 * liveness, credential revision and roles. A lookup that THROWS is an outage and stashes its cause for the challenge's 500.
 */
private suspend fun ApplicationCall.accessPrincipal(credential: JWTCredential, jwtConfig: JwtConfig): JWTPrincipal? {
    val payload = credential.payload
    val audOk = payload.audience.contains(jwtConfig.audience)
    // Only access tokens authenticate API calls; a refresh token used as a bearer is rejected.
    val typOk = payload.getClaim("typ").asString() == TOKEN_TYPE_ACCESS
    // Every server-minted token carries a jti; one without it could never be blocklisted, so it is rejected outright.
    val jti = payload.id
    if (!audOk || !typOk || jti == null) return null
    // The numeric claims go through `strictLongClaim`, the very function `/refresh` uses (integral JSON numbers only), which needs
    // the raw token: Ktor hands `validate` a parsed Payload, so the (already verified) bearer is decoded once more.
    val token = verifiedBearer(jti) ?: return null
    val userId = token.strictLongClaim("userId")?.takeIf { it in 1..UInt.MAX_VALUE.toLong() }
    val revision = token.strictLongClaim("credentialRevision")?.takeIf { it >= 0 }
    val roles = payload.getClaim("roles").asList(String::class.java)?.toSet()
    if (userId == null || revision == null || roles == null) return reject("malformed", userId)
    val ssoRevision = if (token.isSsoToken()) {
        token.ssoSession(application.attributes.getOrNull(SsoProviderHashKey))?.revision
            ?: return reject("sso_ineligible", userId)
    } else {
        null
    }
    // A cancelled call (client gone) mid-lookup unwinds - catchingFailures never swallows cancellation.
    val blocklist = application.attributes[TokenBlocklistServiceKey]
    val verdict = catchingFailures({ blocklist.accessVerdict(jti, userId.toUInt(), revision, roles, ssoRevision) }) { cause ->
        // The lookup itself failed (database unreachable, pool acquire timeout) - an outage, not an invalid token. Ktor's
        // JWT provider turns ANY throw out of validate into a plain challenge, so the cause is stashed on the call for
        // the challenge to answer with the catch-all's 500 instead of a 401 (which the SPA reads as session expiry).
        attributes.put(BlocklistFailureKey, cause)
        return null
    }
    return if (verdict == AccessVerdict.LIVE) JWTPrincipal(payload) else reject(verdict.name.lowercase(), userId)
}

/** The bearer token of this call decoded again (signature already verified by Ktor), only when it is the token [jti] names. */
private fun ApplicationCall.verifiedBearer(jti: String): DecodedJWT? {
    val blob = (request.parseAuthorizationHeader() as? HttpAuthHeader.Single)?.blob ?: return null
    val decoded = try {
        JWT.decode(blob)
    } catch (_: JWTDecodeException) {
        return null
    }
    return decoded.takeIf { it.id == jti }
}

/**
 * Rejects the call: the challenge answers 401. The audit event is coalesced per user and reason ([AccessRejectionAuditKey]),
 * `suppressed` counting the rejections folded into it since the previous one; `userId` is null when the claim is absent or out of range.
 */
private fun ApplicationCall.reject(reason: String, userId: Long?): JWTPrincipal? {
    application.attributes[AccessRejectionAuditKey].admit("access.rejected:$userId:$reason")?.let { suppressed ->
        audit("access.rejected", "reason" to reason, "userId" to userId, "suppressed" to suppressed)
    }
    attributes.put(AccessRejectionKey, reason)
    return null
}
