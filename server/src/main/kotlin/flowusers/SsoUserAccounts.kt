package ch.nokillswit.flowusers

import ch.nokillswit.flowusers.FlowUserService.FlowUsers
import ch.nokillswit.flowusers.FlowUserService.UserDisabledFeatures
import ch.nokillswit.infra.db.active
import ch.nokillswit.infra.validation.canonicalEmail
import kotlinx.coroutines.flow.firstOrNull
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update

internal data class SsoUserAccount(
    val userId: UInt,
    val credentialRevision: Long,
    val ssoRevision: Long,
    val newlyLinked: Boolean,
)

/** Owns the association with a Flow user. A deleted, changed or different account cannot inherit an Okta subject. */
internal class SsoUserAccounts(private val database: R2dbcDatabase) {
    suspend fun resolve(issuer: String, subject: String, verifiedEmail: String): SsoUserAccount? =
        suspendTransaction(database) {
            val email = canonicalEmail(verifiedEmail)
            // Include deleted rows: their identity association remains reserved.
            val bound = FlowUsers.selectAll()
                .where { (FlowUsers.ssoIssuer eq issuer) and (FlowUsers.ssoSubject eq subject) }
                .forUpdate()
                .firstOrNull()
            val row = bound ?: FlowUsers.selectAll()
                .where { (FlowUsers.email eq email) and FlowUsers.active() }
                .forUpdate()
                .firstOrNull()
                ?: return@suspendTransaction null
            if (row[FlowUsers.markedAsDeleted] || row[FlowUsers.email] != email ||
                row[FlowUsers.role] != FlowUserRole.USER.name || row[FlowUsers.ssoApprovedEmail] != email
            ) return@suspendTransaction null

            val existingIssuer = row[FlowUsers.ssoIssuer]
            if (existingIssuer != null && (existingIssuer != issuer || row[FlowUsers.ssoSubject] != subject)) {
                return@suspendTransaction null
            }
            val id = row[FlowUsers.id].value
            val mfaDisabled = UserDisabledFeatures.select(UserDisabledFeatures.userId)
                .where { (UserDisabledFeatures.userId eq id) and (UserDisabledFeatures.feature eq Feature.MFA.name) }
                .firstOrNull() != null
            if (!mfaDisabled) return@suspendTransaction null

            val newlyLinked = existingIssuer == null
            if (newlyLinked) {
                FlowUsers.update({ FlowUsers.id eq id }) {
                    it[ssoIssuer] = issuer
                    it[ssoSubject] = subject
                }
            }
            SsoUserAccount(id, row[FlowUsers.credentialRevision], row[FlowUsers.ssoRevision], newlyLinked)
        }
}
