package ch.nokillswit.auth.sso

import java.net.URI
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

class SsoUpstreamException(message: String) : RuntimeException(message)

class SsoEndpoints(
    val authorizationEndpoint: String,
    val tokenEndpoint: String,
    val jwksUri: String,
)

private const val DISCOVERY_TTL_MILLIS = 60 * 60 * 1000L

class SsoDiscovery(
    private val config: SsoConfig,
    private val http: () -> SsoHttp,
    clock: () -> Long = System::currentTimeMillis,
) {
    private val cache = StaleServingCache(DISCOVERY_TTL_MILLIS, clock) { fetch() }

    suspend fun endpoints(): SsoEndpoints = cache.get()
    private suspend fun fetch(): SsoEndpoints {
        val url = config.issuer.let { if (it.endsWith('/')) it else "$it/" } + ".well-known/openid-configuration"
        val response = http().getJson(url)
        if (response.status != 200) throw SsoUpstreamException("Discovery returned a non-success status")
        val document = parseObject(response.body) ?: throw SsoUpstreamException("Discovery document is invalid")
        if (document.string("issuer") != config.issuer) throw SsoUpstreamException("Discovery issuer mismatch")
        return SsoEndpoints(
            endpoint(document, "authorization_endpoint", browserEndpoint = true), endpoint(document, "token_endpoint"),
            endpoint(document, "jwks_uri"),
        )
    }

    private fun endpoint(document: JsonObject, name: String, browserEndpoint: Boolean = false): String =
        checkedEndpoint(name, document.string(name) ?: throw SsoUpstreamException("Discovery is missing $name"), browserEndpoint)

    private fun checkedEndpoint(name: String, value: String, browserEndpoint: Boolean): String {
        val uri = runCatching { URI(value) }.getOrNull()
        val valid = uri != null && !uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.rawFragment == null &&
            (sameOrigin(uri, URI(config.issuer)) || (config.allowHttp && browserEndpoint && uri.isLoopbackHttp()))
        if (!valid) throw SsoUpstreamException("Discovery $name is not an acceptable URL")
        return value
    }

    private fun sameOrigin(left: URI, right: URI): Boolean =
        left.scheme == right.scheme && left.host.equals(right.host, ignoreCase = true) && effectivePort(left) == effectivePort(right)

    private fun effectivePort(uri: URI): Int = if (uri.port != -1) uri.port else if (uri.scheme == "https") 443 else 80

    private fun URI.isLoopbackHttp(): Boolean = scheme == "http" && host in setOf("localhost", "127.0.0.1", "[::1]")
}

private val strictJson = Json { isLenient = false; ignoreUnknownKeys = true }
private const val MAX_JSON_DEPTH = 64
private const val MAX_JSON_STRUCTURAL_TOKENS = 65_536

internal fun parseObject(body: String): JsonObject? = if (!jsonWithinBounds(body)) {
    null
} else try {
    strictJson.parseToJsonElement(body).jsonObject
} catch (_: SerializationException) {
    null
} catch (_: IllegalArgumentException) {
    null
}
internal fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** Refuse adversarially deep or dense JSON before kotlinx builds its object tree. */
private fun jsonWithinBounds(body: String): Boolean {
    val bounds = JsonBounds()
    return body.all(bounds::accept) && bounds.complete()
}

private class JsonBounds {
    private var depth = 0
    private var tokens = 0
    private var quoted = false
    private var escaped = false

    fun accept(char: Char): Boolean = if (quoted) acceptQuoted(char) else acceptStructural(char)

    fun complete(): Boolean = depth == 0 && !quoted && !escaped

    private fun acceptQuoted(char: Char): Boolean {
        when {
            escaped -> escaped = false
            char == '\\' -> escaped = true
            char == '"' -> quoted = false
        }
        return true
    }

    private fun acceptStructural(char: Char): Boolean = when (char) {
        '"' -> startQuote()
        '{', '[' -> withinBounds(++depth, ++tokens)
        '}', ']' -> withinBounds(--depth, ++tokens)
        ',', ':' -> ++tokens <= MAX_JSON_STRUCTURAL_TOKENS
        else -> true
    }

    private fun withinBounds(newDepth: Int, newTokens: Int): Boolean =
        newDepth in 0..MAX_JSON_DEPTH && newTokens <= MAX_JSON_STRUCTURAL_TOKENS

    private fun startQuote(): Boolean {
        quoted = true
        return true
    }
}
