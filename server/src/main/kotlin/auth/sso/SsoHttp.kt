package ch.nokillswit.auth.sso

import ch.nokillswit.infra.outbound.guardedOkHttpClient
import ch.nokillswit.infra.outbound.publicAddressesOnly
import io.ktor.util.AttributeKey
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder
import java.util.Base64
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.Request
import okhttp3.Response

val SsoHttpKey = AttributeKey<SsoHttp>("SsoHttp")

internal const val MAX_SSO_HTTP_BODY_BYTES = 1024 * 1024
private const val TIMEOUT_SECONDS = 10L

enum class SsoHttpFailure { INVALID_URL, TIMEOUT, UNAVAILABLE, TOO_LARGE }

/** Safe fields only: never a URL path, query, credential, token or response body. */
class SsoHttpException(kind: SsoHttpFailure) :
    RuntimeException("SSO provider request failed: ${kind.name}")

class SsoHttpResponse(val status: Int, val body: String) {
    override fun toString(): String = "SsoHttpResponse(status=$status)"
}

interface SsoHttp {
    suspend fun getJson(url: String): SsoHttpResponse
    suspend fun postForm(url: String, fields: Map<String, String>, basicAuth: Pair<String, String>): SsoHttpResponse
}

/**
 * No redirects, cookies, ambient proxies or unverified DNS targets. Production reaches public
 * HTTPS addresses only. Development additionally admits the configured issuer's HTTP host so
 * the in-repository identity-provider stub can run on loopback or the Compose network.
 */
class BoundedSsoHttp(private val config: SsoConfig) : SsoHttp {
    private val issuer = URI(config.issuer)
    private val client = guardedOkHttpClient(
        allowedHost = { it.equals(issuer.host, ignoreCase = true) },
        timeoutSeconds = TIMEOUT_SECONDS,
        addressAllowed = ::addressAllowed,
        schemeFor = { issuer.scheme },
        originAllowed = ::originAllowed,
    )

    override suspend fun getJson(url: String): SsoHttpResponse = execute(
        Request.Builder().url(checked(url)).header("Accept", "application/json").get().build(),
    )

    override suspend fun postForm(
        url: String,
        fields: Map<String, String>,
        basicAuth: Pair<String, String>,
    ): SsoHttpResponse {
        val body = FormBody.Builder().apply { fields.forEach { (key, value) -> add(key, value) } }.build()
        val credentials = Base64.getEncoder().encodeToString(
            "${formEncode(basicAuth.first)}:${formEncode(basicAuth.second)}".toByteArray(),
        )
        return execute(
            Request.Builder().url(checked(url)).header("Accept", "application/json")
                .header("Authorization", "Basic $credentials").post(body).build(),
        )
    }

    private fun checked(raw: String): String {
        val uri = runCatching { URI(raw.trim()) }.getOrNull()
        if (uri == null || !originAllowed(uri.scheme.orEmpty(), uri.host.orEmpty(), effectivePort(uri)) ||
            uri.rawUserInfo != null || uri.rawFragment != null
        ) throw SsoHttpException(SsoHttpFailure.INVALID_URL)
        return raw
    }

    private fun originAllowed(scheme: String, host: String, port: Int): Boolean =
        scheme == issuer.scheme && host.equals(issuer.host, ignoreCase = true) && port == effectivePort(issuer)

    private fun addressAllowed(host: String, address: InetAddress): Boolean =
        publicAddressesOnly(host, address) || (config.allowHttp && host.equals(issuer.host, true))

    private suspend fun execute(request: Request): SsoHttpResponse = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!continuation.isActive) return
                val kind = if (e is java.net.SocketTimeoutException) SsoHttpFailure.TIMEOUT else SsoHttpFailure.UNAVAILABLE
                continuation.resumeWithException(SsoHttpException(kind))
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (!continuation.isActive) return
                    try {
                        val declared = response.body.contentLength()
                        if (declared > MAX_SSO_HTTP_BODY_BYTES) throw SsoHttpException(SsoHttpFailure.TOO_LARGE)
                        val source = response.body.source()
                        source.request(MAX_SSO_HTTP_BODY_BYTES.toLong() + 1)
                        if (source.buffer.size > MAX_SSO_HTTP_BODY_BYTES) throw SsoHttpException(SsoHttpFailure.TOO_LARGE)
                        continuation.resume(SsoHttpResponse(response.code, source.readUtf8()))
                    } catch (failure: Exception) {
                        continuation.resumeWithException(failure)
                    }
                }
            }
        })
        continuation.invokeOnCancellation { call.cancel() }
    }

    private fun formEncode(value: String) = URLEncoder.encode(value, Charsets.UTF_8)

    private fun effectivePort(uri: URI): Int = if (uri.port != -1) uri.port else if (uri.scheme == "https") 443 else 80
}
