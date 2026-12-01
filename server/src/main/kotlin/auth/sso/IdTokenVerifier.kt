package ch.nokillswit.auth.sso

import ch.nokillswit.infra.validation.canonicalEmail
import ch.nokillswit.flowusers.validateEmail
import com.auth0.jwt.JWT
import com.auth0.jwt.JWTVerifier
import com.auth0.jwt.algorithms.Algorithm
import com.auth0.jwt.exceptions.JWTDecodeException
import com.auth0.jwt.exceptions.JWTVerificationException
import com.auth0.jwt.interfaces.DecodedJWT
import io.ktor.server.plugins.BadRequestException
import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.interfaces.RSAPublicKey
import java.security.spec.InvalidKeySpecException
import java.security.spec.RSAPublicKeySpec
import java.time.Clock
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

class VerifiedIdToken(val subject: String, val email: String)
class IdTokenRejectedException(val reason: String) : RuntimeException("ID token rejected: $reason")

private const val MIN_RSA_BITS = 2048
private const val JWKS_TTL_MILLIS = 60 * 60 * 1000L
private const val CLOCK_LEEWAY_SECONDS = 60L
private const val MAX_ID_TOKEN_LENGTH = 16_384
private const val MAX_SUBJECT_LENGTH = 255

class IdTokenVerifier(
    private val config: SsoConfig,
    private val discovery: SsoDiscovery,
    private val http: () -> SsoHttp,
    private val clock: Clock = Clock.systemUTC(),
) {
    private class Jwks(val keys: Map<String, RSAPublicKey?>)
    private val jwks = StaleServingCache(JWKS_TTL_MILLIS, clock::millis) { fetchJwks() }

    suspend fun verify(raw: String, expectedNonce: String): VerifiedIdToken {
        if (raw.length > MAX_ID_TOKEN_LENGTH) throw invalid()
        val decoded = try {
            JWT.decode(raw)
        } catch (_: JWTDecodeException) {
            throw invalid()
        }
        val kid = decoded.keyId
        if (decoded.algorithm != "RS256" || kid.isNullOrEmpty()) throw invalid()
        val key = jwks.get { kid !in it.keys }.keys[kid] ?: throw invalid()
        val token = try {
            val verification = JWT.require(Algorithm.RSA256(key, null)).withIssuer(config.issuer)
                .withAudience(config.clientId).withClaimPresence("sub").withClaimPresence("exp")
                .withClaimPresence("iat").acceptLeeway(CLOCK_LEEWAY_SECONDS)
            (verification as JWTVerifier.BaseVerification).build(clock).verify(decoded)
        } catch (_: JWTVerificationException) {
            throw invalid()
        }
        return claims(token, expectedNonce)
    }

    private fun claims(token: DecodedJWT, expectedNonce: String): VerifiedIdToken {
        // java-jwt skips age checks when a date claim cannot be decoded. Required dates
        // must be valid NumericDates even when the claim key exists.
        if (token.expiresAtAsInstant == null || token.issuedAtAsInstant == null) throw invalid()
        val notBefore = token.getClaim("nbf")
        if (!notBefore.isMissing && notBefore.asInstant() == null) throw invalid()
        if (token.audience.any { it != config.clientId }) throw invalid()
        val azp = token.getClaim("azp")
        if (!azp.isMissing && !azp.isNull && azp.asString() != config.clientId) throw invalid()
        val nonce = token.getClaim("nonce").asString()
        if (nonce == null || !MessageDigest.isEqual(nonce.toByteArray(), expectedNonce.toByteArray())) throw invalid()
        val subject = token.subject?.takeIf { it.isNotEmpty() && it.length <= MAX_SUBJECT_LENGTH } ?: throw invalid()
        val email = token.getClaim("email").asString()?.let(::canonicalEmail) ?: throw invalid()
        try {
            validateEmail(email)
        } catch (_: BadRequestException) {
            throw invalid()
        }
        if (token.getClaim("email_verified").asBoolean() != true) {
            throw IdTokenRejectedException("email_unverified")
        }
        if (!config.isEmailAllowed(email)) throw IdTokenRejectedException("domain_not_allowed")
        return VerifiedIdToken(subject, email)
    }

    private suspend fun fetchJwks(): Jwks {
        val response = http().getJson(discovery.endpoints().jwksUri)
        if (response.status != 200) throw SsoUpstreamException("JWKS returned a non-success status")
        val document = parseObject(response.body) ?: throw SsoUpstreamException("JWKS document is invalid")
        val keys = LinkedHashMap<String, RSAPublicKey?>()
        (document["keys"] as? JsonArray).orEmpty().forEach { element ->
            val jwk = element as? JsonObject ?: return@forEach
            val kid = jwk.string("kid") ?: return@forEach
            if (kid !in keys) keys[kid] = rsaKey(jwk)
        }
        return Jwks(keys)
    }

    private fun rsaKey(jwk: JsonObject): RSAPublicKey? {
        if (jwk.string("kty") != "RSA" || jwk.string("use")?.let { it != "sig" } == true) return null
        val modulus = jwk.string("n")?.let(::unsigned) ?: return null
        val exponent = jwk.string("e")?.let(::unsigned) ?: return null
        if (modulus.bitLength() < MIN_RSA_BITS) return null
        return try {
            KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(modulus, exponent)) as? RSAPublicKey
        } catch (_: InvalidKeySpecException) {
            null
        }
    }

    private fun unsigned(encoded: String): BigInteger? = try {
        BigInteger(1, Base64.getUrlDecoder().decode(encoded))
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun invalid() = IdTokenRejectedException("id_token_invalid")
}
