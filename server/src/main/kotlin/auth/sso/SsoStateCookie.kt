package ch.nokillswit.auth.sso

import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal const val SSO_COOKIE_NAME = "flow_sso"
internal const val SSO_HOST_COOKIE_NAME = "__Host-$SSO_COOKIE_NAME"
internal fun ssoCookieName(production: Boolean) = if (production) SSO_HOST_COOKIE_NAME else SSO_COOKIE_NAME

private const val STATE_KEY_LABEL = "flow-sso-state"
private const val STATE_TTL_MILLIS = 10 * 60 * 1000L
private const val MAX_COOKIE_LENGTH = 2048
private const val RANDOM_BYTES = 32

@Serializable
class SsoAttempt(
    val state: String,
    val nonce: String,
    val verifier: String,
    val bind: String,
    val exp: Long,
)

class SsoStateCookie(jwtSecret: String, providerHash: String, private val clock: Clock = Clock.systemUTC()) {
    private val key = SecretKeySpec(
        hmac(jwtSecret.toByteArray(), "$STATE_KEY_LABEL\u0000$providerHash".toByteArray()),
        "HmacSHA256",
    )

    fun newAttempt() = SsoAttempt(randomToken(), randomToken(), randomToken(), randomToken(), clock.millis() + STATE_TTL_MILLIS)

    fun seal(attempt: SsoAttempt): String {
        val payload = encoder.encodeToString(json.encodeToString(SsoAttempt.serializer(), attempt).toByteArray())
        return "$payload.${encoder.encodeToString(sign(payload))}"
    }

    fun open(value: String?): SsoAttempt? {
        if (value.isNullOrEmpty() || value.length > MAX_COOKIE_LENGTH) return null
        val parts = value.split('.')
        if (parts.size != 2) return null
        val signature = runCatching { Base64.getUrlDecoder().decode(parts[1]) }.getOrNull() ?: return null
        if (!MessageDigest.isEqual(signature, sign(parts[0]))) return null
        val attempt = runCatching {
            val bytes = Base64.getUrlDecoder().decode(parts[0])
            json.decodeFromString(SsoAttempt.serializer(), bytes.toString(Charsets.UTF_8))
        }.getOrNull() ?: return null
        return attempt.takeIf { it.exp > clock.millis() }
    }

    private fun sign(payload: String) = hmac(key.encoded, payload.toByteArray(Charsets.US_ASCII))

    private companion object {
        val random = SecureRandom()
        val encoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
        val json = Json { ignoreUnknownKeys = false }

        fun randomToken() = encoder.encodeToString(ByteArray(RANDOM_BYTES).also(random::nextBytes))
        fun hmac(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(if (key.isEmpty()) ByteArray(1) else key, "HmacSHA256"))
            doFinal(data)
        }
    }
}

internal fun pkceChallenge(verifier: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(
    MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)),
)

internal fun bindHash(bind: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(bind.toByteArray())
