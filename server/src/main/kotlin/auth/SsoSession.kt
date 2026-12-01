package ch.nokillswit.auth

import ch.nokillswit.infra.db.nowMillis
import ch.nokillswit.plugins.JwtConfig
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.auth0.jwt.exceptions.JWTDecodeException
import com.auth0.jwt.interfaces.JWTVerifier
import com.auth0.jwt.interfaces.DecodedJWT
import io.ktor.util.AttributeKey
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Deployment identity published by the optional OIDC module. Null when SSO cannot accept sessions. */
internal val SsoProviderHashKey = AttributeKey<String>("SsoProviderHash")
internal const val SSO_PROVIDER_CLAIM = "ssoProvider"
internal const val SSO_REVISION_CLAIM = "ssoRevision"
internal const val SSO_EXPIRY_CLAIM = "ssoExpiresAt"
internal const val SSO_SIGNING_KEY_ID = "flow-sso-v1"
private const val SSO_SESSION_MILLIS = 8 * 60 * 60 * 1000L

internal data class SsoSession(val providerHash: String, val revision: Long, val expiresAt: Long) {
    companion object {
        fun start(providerHash: String, revision: Long) = SsoSession(providerHash, revision, nowMillis() + SSO_SESSION_MILLIS)
    }
}

internal fun DecodedJWT.isSsoToken(): Boolean =
    keyId == SSO_SIGNING_KEY_ID || SSO_PROVIDER_CLAIM in claims || SSO_REVISION_CLAIM in claims || SSO_EXPIRY_CLAIM in claims

/** Used only when at least one SSO claim is present. Partial, malformed or stale claims fail closed. */
internal fun DecodedJWT.ssoSession(activeProviderHash: String?): SsoSession? {
    val providerHash = getClaim(SSO_PROVIDER_CLAIM).asString()
    if (keyId != SSO_SIGNING_KEY_ID || providerHash == null || providerHash != activeProviderHash) return null
    val revision = strictLongClaim(SSO_REVISION_CLAIM)?.takeIf { it >= 0 } ?: return null
    val expiresAt = strictLongClaim(SSO_EXPIRY_CLAIM)?.takeIf { it > nowMillis() } ?: return null
    return SsoSession(providerHash, revision, expiresAt)
}

/** Separate key material makes old Flow builds reject these tokens during rollbacks and rolling deploys. */
internal fun JwtConfig.ssoSigningAlgorithm(): Algorithm {
    val hmac = Mac.getInstance("HmacSHA256")
    hmac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
    return Algorithm.HMAC256(hmac.doFinal("flow-sso-token-signing-v1".toByteArray()))
}

internal class FlowJwtVerifiers(private val config: JwtConfig, private val requireExpiry: Boolean = false) {
    private fun build(algorithm: Algorithm): JWTVerifier =
        JWT.require(algorithm).withAudience(config.audience).withIssuer(config.issuer).apply {
            if (requireExpiry) withClaimPresence("exp")
        }.build()

    private val password = build(Algorithm.HMAC256(config.secret))
    private val sso = build(config.ssoSigningAlgorithm())

    fun forToken(encoded: String): JWTVerifier? = try {
        forKey(JWT.decode(encoded).keyId)
    } catch (_: JWTDecodeException) {
        null
    }

    fun verify(encoded: String): DecodedJWT {
        val decoded = JWT.decode(encoded)
        val verifier = forKey(decoded.keyId) ?: throw JWTDecodeException("Unknown signing key")
        return verifier.verify(decoded)
    }

    private fun forKey(id: String?): JWTVerifier? = when (id) {
        null -> password
        SSO_SIGNING_KEY_ID -> sso
        else -> null
    }
}
