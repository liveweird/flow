package ch.nokillswit.auth.sso

import kotlinx.serialization.Serializable

@Serializable
data class SsoOption(val label: String)

@Serializable
data class LoginOptionsResponse(val sso: SsoOption?)

@Serializable
data class SsoExchangeRequest(val code: String)
