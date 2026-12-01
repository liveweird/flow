package ch.nokillswit.auth.sso

import ch.nokillswit.audit.audit
import ch.nokillswit.infra.catchingFailures
import io.ktor.http.URLBuilder
import java.net.URI
import java.security.MessageDigest

internal const val SSO_ERROR_CANCELLED = "cancelled"
internal const val SSO_ERROR_EXPIRED = "expired"
internal const val SSO_ERROR_FAILED = "failed"
internal const val SSO_ERROR_NOT_ALLOWED = "not_allowed"
internal fun ssoErrorLocation(error: String) = "/login#sso_error=$error"
private const val MAX_AUTHORIZATION_CODE_LENGTH = 4096

class SsoFlowException(
    val reason: String,
    val error: String,
    val clearCookie: Boolean = true,
) : RuntimeException("SSO sign-in failed: $reason")

class SsoCallbackResult(val code: String)

internal class SsoFlow(
    private val config: SsoConfig,
    private val http: () -> SsoHttp,
    private val discovery: SsoDiscovery,
    private val verifier: IdTokenVerifier,
    private val cookies: SsoStateCookie,
    private val store: SsoStore,
    private val accounts: SsoAccounts,
    private val onUnexpected: (Throwable) -> Unit = {},
) {
    fun newAttempt() = cookies.newAttempt()
    fun seal(attempt: SsoAttempt) = cookies.seal(attempt)
    fun open(cookie: String?) = cookies.open(cookie)

    suspend fun authorizationUrl(attempt: SsoAttempt): String = failuresAsSso {
        URLBuilder(discovery.endpoints().authorizationEndpoint).apply {
            parameters.append("response_type", "code")
            parameters.append("response_mode", "query")
            parameters.append("client_id", config.clientId)
            parameters.append("redirect_uri", config.redirectUri)
            parameters.append("scope", SSO_SCOPES)
            parameters.append("state", attempt.state)
            parameters.append("nonce", attempt.nonce)
            parameters.append("code_challenge", pkceChallenge(attempt.verifier))
            parameters.append("code_challenge_method", "S256")
        }.buildString()
    }

    suspend fun callback(cookie: String?, code: String?, state: String?, error: String?): SsoCallbackResult = failuresAsSso {
        val attempt = cookies.open(cookie) ?: throw SsoFlowException("state_invalid", SSO_ERROR_EXPIRED)
        if (state == null || !MessageDigest.isEqual(state.toByteArray(), attempt.state.toByteArray())) {
            throw SsoFlowException("state_invalid", SSO_ERROR_FAILED, clearCookie = false)
        }
        if (error != null) {
            throw SsoFlowException("idp_error", if (error == "access_denied") SSO_ERROR_CANCELLED else SSO_ERROR_FAILED)
        }
        if (code.isNullOrEmpty() || code.length > MAX_AUTHORIZATION_CODE_LENGTH) {
            throw SsoFlowException("state_invalid", SSO_ERROR_FAILED, clearCookie = false)
        }
        if (!store.firstUseState(attempt.state, attempt.exp)) {
            throw SsoFlowException("state_invalid", SSO_ERROR_FAILED, clearCookie = false)
        }
        val rawIdToken = exchangeCode(code, attempt)
        val token = verifier.verify(rawIdToken, attempt.nonce)
        val resolved = try {
            accounts.resolve(config.issuer, token)
        } catch (_: SsoAccountRefusedException) {
            throw SsoFlowException("account_not_allowed", SSO_ERROR_NOT_ALLOWED)
        }
        if (resolved.outcome == SsoOutcome.LINKED) {
            audit("user.sso_linked", "userId" to resolved.userId.toLong(), "issuerHost" to URI(config.issuer).host)
        }
        SsoCallbackResult(
            store.issueHandoff(
                resolved.userId,
                resolved.credentialRevision,
                resolved.ssoRevision,
                config.providerHash,
                bindHash(attempt.bind),
                resolved.outcome,
            ),
        )
    }

    private suspend fun exchangeCode(code: String, attempt: SsoAttempt): String {
        val response = http().postForm(
            discovery.endpoints().tokenEndpoint,
            mapOf(
                "grant_type" to "authorization_code",
                "code" to code,
                "redirect_uri" to config.redirectUri,
                "code_verifier" to attempt.verifier,
            ),
            config.clientId to config.clientSecret,
        )
        return (if (response.status == 200) parseObject(response.body)?.string("id_token") else null)
            ?: throw SsoFlowException("token_exchange_failed", SSO_ERROR_FAILED)
    }

    private suspend fun <T> failuresAsSso(block: suspend () -> T): T = catchingFailures({ block() }) { cause ->
        throw when (cause) {
            is SsoFlowException -> cause
            is IdTokenRejectedException -> SsoFlowException(
                cause.reason,
                if (cause.reason == "id_token_invalid") SSO_ERROR_FAILED else SSO_ERROR_NOT_ALLOWED,
            )
            is SsoHttpException -> SsoFlowException("idp_unavailable", SSO_ERROR_FAILED)
            is SsoUpstreamException -> SsoFlowException("idp_unavailable", SSO_ERROR_FAILED)
            is SsoStore.CapacityExceededException -> SsoFlowException("handoff_capacity", SSO_ERROR_FAILED)
            else -> {
                onUnexpected(cause)
                SsoFlowException("internal_error", SSO_ERROR_FAILED)
            }
        }
    }
}
