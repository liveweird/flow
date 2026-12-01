package ch.nokillswit.auth.sso

import ch.nokillswit.flowusers.FlowUserService
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.R2dbcTransaction
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

enum class SsoOutcome(val wire: String) { EXISTING("existing"), LINKED("linked") }

private const val HANDOFF_CODE_BYTES = 32
internal const val MAX_SSO_HANDOFF_CODE_LENGTH = (HANDOFF_CODE_BYTES * 4 + 2) / 3
private const val HANDOFF_TTL_MILLIS = 60_000L
private const val MAX_PENDING_HANDOFFS = 10_000L
private const val MAX_TRACKED_STATES = 10_000L
private const val STORE_ADVISORY_LOCK = 0x53534f4cL

/** Durable replay protection and a token-free browser handoff shared by all API replicas. */
class SsoStore(
    private val database: R2dbcDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
    private val handoffCap: Long = MAX_PENDING_HANDOFFS,
    private val stateCap: Long = MAX_TRACKED_STATES,
) {
    object SeenStates : Table("sso_seen_states") {
        val stateHash = char("state_hash", 64)
        val expiresAt = long("expires_at")
        override val primaryKey = PrimaryKey(stateHash)
    }

    object Handoffs : Table("sso_handoffs") {
        val codeHash = char("code_hash", 64)
        val userId = reference("user_id", FlowUserService.FlowUsers)
        val credentialRevision = long("credential_revision")
        val ssoRevision = long("sso_revision")
        val providerHash = char("provider_hash", 64)
        val bindHash = binary("bind_hash", 32)
        val outcome = varchar("outcome", 16)
        val expiresAt = long("expires_at")
        override val primaryKey = PrimaryKey(codeHash)
    }

    class CapacityExceededException : RuntimeException("SSO transient state capacity is exhausted")

    class Handoff(val userId: UInt, val credentialRevision: Long, val ssoRevision: Long, val outcome: SsoOutcome) {
        override fun toString(): String = "Handoff(userId=$userId)"
    }

    suspend fun firstUseState(state: String, expiresAt: Long): Boolean = suspendTransaction(database) {
        lockStore()
        val now = clock()
        SeenStates.deleteWhere { SeenStates.expiresAt lessEq now }
        val hash = sha256(state)
        if (SeenStates.selectAll().where { SeenStates.stateHash eq hash }.count() != 0L) return@suspendTransaction false
        if (SeenStates.selectAll().count() >= stateCap) throw CapacityExceededException()
        SeenStates.insert {
            it[stateHash] = hash
            it[SeenStates.expiresAt] = expiresAt
        }
        true
    }

    suspend fun issueHandoff(
        userId: UInt,
        credentialRevision: Long,
        ssoRevision: Long,
        providerHash: String,
        bindHash: ByteArray,
        outcome: SsoOutcome,
    ): String = suspendTransaction(database) {
        lockStore()
        Handoffs.deleteWhere { expiresAt lessEq clock() }
        if (Handoffs.selectAll().count() >= handoffCap) throw CapacityExceededException()
        val code = randomCode()
        Handoffs.insert {
            it[codeHash] = sha256(code)
            it[Handoffs.userId] = userId
            it[Handoffs.credentialRevision] = credentialRevision
            it[Handoffs.ssoRevision] = ssoRevision
            it[Handoffs.providerHash] = providerHash
            it[Handoffs.bindHash] = bindHash
            it[Handoffs.outcome] = outcome.wire
            it[expiresAt] = clock() + HANDOFF_TTL_MILLIS
        }
        code
    }

    suspend fun consumeHandoff(code: String, providerHash: String, expectedBindHash: ByteArray): Handoff? =
        suspendTransaction(database) {
            val hash = sha256(code)
            val row = Handoffs.selectAll().where { Handoffs.codeHash eq hash }.forUpdate().toList().singleOrNull()
                ?: return@suspendTransaction null
            if (row[Handoffs.expiresAt] <= clock()) {
                Handoffs.deleteWhere { Handoffs.codeHash eq hash }
                return@suspendTransaction null
            }
            if (!MessageDigest.isEqual(row[Handoffs.bindHash], expectedBindHash) ||
                !MessageDigest.isEqual(row[Handoffs.providerHash].toByteArray(), providerHash.toByteArray())
            ) return@suspendTransaction null
            Handoffs.deleteWhere { Handoffs.codeHash eq hash }
            Handoff(
                row[Handoffs.userId].value,
                row[Handoffs.credentialRevision],
                row[Handoffs.ssoRevision],
                SsoOutcome.entries.single { it.wire == row[Handoffs.outcome] },
            )
        }

    private suspend fun R2dbcTransaction.lockStore() {
        exec("SELECT pg_advisory_xact_lock(?)", listOf(LongColumnType() to STORE_ADVISORY_LOCK))
    }

    private companion object {
        val random = SecureRandom()
        fun randomCode(): String = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(ByteArray(HANDOFF_CODE_BYTES).also(random::nextBytes))
        fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
