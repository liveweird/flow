package ch.nokillswit.auth.sso

import ch.nokillswit.audit.audit
import ch.nokillswit.auth.SsoProviderHashKey
import ch.nokillswit.auth.SsoSession
import ch.nokillswit.auth.authResponse
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.UnauthorizedException
import ch.nokillswit.flowusers.FlowUserService
import ch.nokillswit.flowusers.FlowUserServiceKey
import ch.nokillswit.flowusers.SsoUserAccounts
import ch.nokillswit.infra.db.R2dbcDatabaseKey
import ch.nokillswit.infra.mail.mailAppUrl
import ch.nokillswit.plugins.JwtConfig
import ch.nokillswit.plugins.JwtConfigKey
import ch.nokillswit.plugins.RateLimits
import ch.nokillswit.plugins.servesApi
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.decodeURLPart
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.log
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.util.date.GMTDate
import java.net.URI

private const val ATTEMPT_COOKIE_SECONDS = 10 * 60
private val HANDOFF_CODE = Regex("[A-Za-z0-9_-]{$MAX_SSO_HANDOFF_CODE_LENGTH}")

/** Match the callback path the same way for navigation, rate-limit responses and trace redaction. */
internal fun isSsoPath(path: String, target: String): Boolean {
    if (path == target) return true
    if ('%' !in path && "//" !in path && !path.endsWith('/')) return false
    val normalized = path.split('/').filter(String::isNotEmpty).joinToString("/", prefix = "/")
    return runCatching { normalized.decodeURLPart() }.getOrNull() == target
}

fun Application.configureSso() {
    if (!servesApi()) return
    val config = SsoConfig.fromConfig(environment.config, developmentMode, mailAppUrl())
    routing {
        get(LOGIN_OPTIONS_PATH) { call.respond(LoginOptionsResponse(config?.let { SsoOption(it.label) })) }
    }
    if (config == null) {
        routing {
            get(SSO_START_PATH) { throw NotFoundException("Resource not found") }
            get(SSO_CALLBACK_PATH) { throw NotFoundException("Resource not found") }
            post(SSO_EXCHANGE_PATH) { throw NotFoundException("Resource not found") }
        }
        return
    }

    config.bootWarnings().forEach(log::warn)
    attributes.put(SsoProviderHashKey, config.providerHash)
    val jwt = attributes[JwtConfigKey]
    val database = attributes[R2dbcDatabaseKey]
    val store = SsoStore(database)
    val http by lazy { attributes.getOrNull(SsoHttpKey) ?: BoundedSsoHttp(config) }
    val discovery = SsoDiscovery(config, { http })
    val flow = SsoFlow(
        config, { http }, discovery, IdTokenVerifier(config, discovery, { http }),
        SsoStateCookie(jwt.secret, config.providerHash), store, SsoAccounts(SsoUserAccounts(database)),
        onUnexpected = { log.warn("Unexpected Okta sign-in failure ({})", it.javaClass.simpleName) },
    )
    val routes = SsoEndpointsHandler(
        flow, store, attributes[FlowUserServiceKey], jwt, config.providerHash,
        secureCookie = URI(config.redirectUri).scheme == "https",
    )
    routing {
        rateLimit(RateLimitName(RateLimits.SSO)) { routes.register(this) }
    }
}

private class SsoEndpointsHandler(
    private val flow: SsoFlow,
    private val store: SsoStore,
    private val users: FlowUserService,
    private val jwt: JwtConfig,
    private val providerHash: String,
    private val secureCookie: Boolean,
) {
    private val cookieName = ssoCookieName(secureCookie)

    fun register(route: Route) = with(route) {
        get(SSO_START_PATH) { start(call) }
        get(SSO_CALLBACK_PATH) { callback(call) }
        post(SSO_EXCHANGE_PATH) { exchange(call) }
    }

    private suspend fun start(call: ApplicationCall) {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val attempt = flow.newAttempt()
        try {
            val location = flow.authorizationUrl(attempt)
            call.response.cookies.append(attemptCookie(flow.seal(attempt), ATTEMPT_COOKIE_SECONDS))
            call.respondRedirect(location)
        } catch (failure: SsoFlowException) {
            call.redirectFailure(failure)
        }
    }

    private suspend fun callback(call: ApplicationCall) {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        try {
            val query = call.request.queryParameters
            if (listOf("code", "state", "error").any { (query.getAll(it)?.size ?: 0) > 1 }) {
                throw SsoFlowException("state_invalid", SSO_ERROR_FAILED, clearCookie = false)
            }
            val result = flow.callback(call.request.cookies[cookieName], query["code"], query["state"], query["error"])
            call.respondRedirect("/login/sso#code=${result.code}")
        } catch (failure: SsoFlowException) {
            call.redirectFailure(failure)
        }
    }

    private suspend fun exchange(call: ApplicationCall) {
        val code = call.receive<SsoExchangeRequest>().code
        if (!HANDOFF_CODE.matches(code)) {
            audit("login.sso_failure", "reason" to "handoff_malformed")
            throw BadRequestException("Invalid sign-in code format")
        }
        val attempt = flow.open(call.request.cookies[cookieName]) ?: rejectExchange()
        val handoff = store.consumeHandoff(code, providerHash, bindHash(attempt.bind)) ?: rejectExchange()
        call.response.cookies.append(attemptCookie("", 0, GMTDate.START))
        val user = users.read(handoff.userId) ?: rejectExchange()
        if (!user.canUseSso || user.credentialRevision != handoff.credentialRevision || user.ssoRevision != handoff.ssoRevision) {
            rejectExchange()
        }
        audit("login.sso_success", "userId" to handoff.userId.toLong(), "outcome" to handoff.outcome.wire)
        call.respond(jwt.authResponse(handoff.userId, user, SsoSession.start(providerHash, handoff.ssoRevision)))
    }

    private suspend fun ApplicationCall.redirectFailure(failure: SsoFlowException) {
        audit("login.sso_failure", "reason" to failure.reason)
        if (failure.clearCookie) response.cookies.append(attemptCookie("", 0, GMTDate.START))
        respondRedirect(ssoErrorLocation(failure.error))
    }

    private fun rejectExchange(): Nothing {
        audit("login.sso_failure", "reason" to "handoff_invalid")
        throw UnauthorizedException("Invalid or expired sign-in code")
    }

    private fun attemptCookie(value: String, maxAge: Int, expires: GMTDate? = null) = Cookie(
        name = cookieName, value = value, maxAge = maxAge, expires = expires, path = "/",
        secure = secureCookie, httpOnly = true, extensions = mapOf("SameSite" to "Lax"),
    )
}
