package ch.nokillswit.auth.sso

import ch.nokillswit.flowusers.SsoUserAccounts
import ch.nokillswit.infra.catchingFailures
import ch.nokillswit.plugins.isUniqueViolation

internal class SsoAccountRefusedException : RuntimeException("account_not_allowed")

internal data class SsoResolved(
    val userId: UInt,
    val outcome: SsoOutcome,
    val credentialRevision: Long,
    val ssoRevision: Long,
)

internal class SsoAccounts(private val accounts: SsoUserAccounts) {
    suspend fun resolve(issuer: String, token: VerifiedIdToken): SsoResolved =
        catchingFailures({ resolveOnce(issuer, token) }) { failure ->
            // A concurrent first link can win identity uniqueness. Re-read its committed binding.
            if (!failure.isUniqueViolation()) throw failure
            resolveOnce(issuer, token)
        }

    private suspend fun resolveOnce(issuer: String, token: VerifiedIdToken): SsoResolved {
        val account = accounts.resolve(issuer, token.subject, token.email)
            ?: throw SsoAccountRefusedException()
        val outcome = if (account.newlyLinked) SsoOutcome.LINKED else SsoOutcome.EXISTING
        return SsoResolved(account.userId, outcome, account.credentialRevision, account.ssoRevision)
    }
}
