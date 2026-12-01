package ch.nokillswit.auth

import ch.nokillswit.infra.db.nowMillis
import ch.nokillswit.plugins.JwtConfig
import ch.nokillswit.flowusers.Feature
import ch.nokillswit.flowusers.FlowUser
import ch.nokillswit.flowusers.FlowUserRole
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import java.util.Date
import ch.nokillswit.infra.maskedSecret
import java.util.UUID

/** `typ` claim values distinguishing the two token kinds signed with the same HMAC secret. */
const val TOKEN_TYPE_ACCESS = "access"
const val TOKEN_TYPE_REFRESH = "refresh"

/** A freshly minted JWT and its expiry as epoch millis. A live, signed token: [toString] masks it. */
data class IssuedToken(val token: String, val expiresAt: Long) {
    override fun toString() = "IssuedToken(token=${maskedSecret(token)}, expiresAt=$expiresAt)"
}

internal fun JwtConfig.authResponse(userId: UInt, user: FlowUser, sso: SsoSession? = null): LoginResponse {
    val roles = user.additionalRoles
    val access = issueAccessToken(userId, user.email, roles, user.disabledFeatures, user.credentialRevision, sso)
    val refresh = issueRefreshToken(userId, user.email, roles, user.disabledFeatures, user.credentialRevision, sso)
    return LoginResponse(
        token = access.token,
        expiresAt = access.expiresAt,
        refreshToken = refresh.token,
        refreshExpiresAt = refresh.expiresAt,
        userId = userId,
        roles = roles.sortedBy { it.name },
        disabledFeatures = user.disabledFeatures.sortedBy { it.name },
        // The SPA reads the language from this response; emails read it fresh at send time.
        language = user.language,
    )
}

/**
 * Short-lived token carried as the API bearer. It carries the user's [credentialRevision] (like the refresh
 * token): the per-request check in `plugins/Security.kt` compares it, and the token's `roles`, with the
 * stored row, so a password change or a role change ends the token at the next request.
 */
fun JwtConfig.issueAccessToken(
    userId: UInt,
    email: String,
    roles: Set<FlowUserRole>,
    disabledFeatures: Set<Feature>,
    credentialRevision: Long,
): IssuedToken =
    issueAccessToken(userId, email, roles, disabledFeatures, credentialRevision, null)

internal fun JwtConfig.issueAccessToken(
    userId: UInt,
    email: String,
    roles: Set<FlowUserRole>,
    disabledFeatures: Set<Feature>,
    credentialRevision: Long,
    sso: SsoSession?,
): IssuedToken =
    issueToken(userId, email, roles, disabledFeatures, TOKEN_TYPE_ACCESS, accessExpiresInSeconds, credentialRevision, sso)

/** Longer-lived token exchanged at POST /api/v1/refresh for a fresh pair. */
fun JwtConfig.issueRefreshToken(
    userId: UInt,
    email: String,
    roles: Set<FlowUserRole>,
    disabledFeatures: Set<Feature>,
    credentialRevision: Long,
): IssuedToken =
    issueRefreshToken(userId, email, roles, disabledFeatures, credentialRevision, null)

internal fun JwtConfig.issueRefreshToken(
    userId: UInt,
    email: String,
    roles: Set<FlowUserRole>,
    disabledFeatures: Set<Feature>,
    credentialRevision: Long,
    sso: SsoSession?,
): IssuedToken =
    issueToken(
        userId,
        email,
        roles,
        disabledFeatures,
        TOKEN_TYPE_REFRESH,
        refreshExpiresInSeconds,
        credentialRevision,
        sso,
    )

private fun JwtConfig.issueToken(
    userId: UInt,
    email: String,
    roles: Set<FlowUserRole>,
    disabledFeatures: Set<Feature>,
    typ: String,
    ttlSeconds: Long,
    credentialRevision: Long,
    sso: SsoSession?,
): IssuedToken {
    val now = nowMillis()
    val expiresAt = minOf(now + ttlSeconds * 1000, sso?.expiresAt ?: Long.MAX_VALUE)
    val token = JWT.create()
        .withAudience(audience)
        .withIssuer(issuer)
        .withIssuedAt(Date(now))
        .withJWTId(UUID.randomUUID().toString())
        .withClaim("email", email)
        .withClaim("userId", userId.toLong())
        .withArrayClaim("roles", roles.map { it.name }.sorted().toTypedArray())
        .withArrayClaim("disabledFeatures", disabledFeatures.map { it.name }.sorted().toTypedArray())
        .withClaim("typ", typ)
        .withClaim("credentialRevision", credentialRevision)
        .apply {
            if (sso != null) {
                withKeyId(SSO_SIGNING_KEY_ID)
                withClaim(SSO_PROVIDER_CLAIM, sso.providerHash)
                withClaim(SSO_REVISION_CLAIM, sso.revision)
                withClaim(SSO_EXPIRY_CLAIM, sso.expiresAt)
            }
        }
        .withExpiresAt(Date(expiresAt))
        .sign(if (sso == null) Algorithm.HMAC256(secret) else ssoSigningAlgorithm())
    return IssuedToken(token, expiresAt)
}
