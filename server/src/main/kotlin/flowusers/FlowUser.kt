package ch.nokillswit.flowusers

import ch.nokillswit.infra.maskedSecret
import kotlinx.serialization.Serializable

/**
 * The stored account role. Unlike a plain capability set, storage is a single column with a
 * CHECK constraint (V1): every account is exactly one of these, [USER] being the baseline.
 * On the wire (JWT `roles` claim, LoginResponse.roles) only ADDITIONAL roles travel — a
 * regular user serializes as the empty array — so adding a future role never changes the
 * shape for existing accounts.
 *
 * [ADMIN] — the management role: may reset any user's password (and future admin surfaces).
 * [USER] — the implicit baseline; never transmitted.
 */
@Serializable
enum class FlowUserRole { ADMIN, USER }

/**
 * Per-user feature flags (V5) — stored as the DISABLED set (`user_disabled_features`,
 * no row = enabled), replaced wholesale by `PUT /flow-users/{id}/features` (ADMIN). The Kotlin
 * enum is the whitelist — a future gateable feature is just a new value here (no migration).
 * [MFA] is the one INVERTED-DEFAULT, login-scoped flag: every user starts with the disabled
 * row present (the V5 seed + the `FlowUserService.create` chokepoint), so email MFA is opt-in;
 * it gates the LOGIN FLOW only — no route names it in `requireFeatureEnabled` (which awaits
 * its first area-gating consumer).
 */
@Serializable
enum class Feature { MFA }

@Serializable
data class FlowUser(
    val name: String,
    val email: String,
    val passwordHash: String,
    val role: FlowUserRole = FlowUserRole.USER,
    // Per-user feature flags (V5) — the DISABLED set, empty = full access. Rides the domain
    // object like the role so /login and /refresh mint the claim from the same read. Never
    // client-settable via PUT — replaced only by PUT /flow-users/{id}/features (ADMIN).
    val disabledFeatures: Set<Feature> = emptySet(),
    // Epoch millis of the last password change (0 = never). Retained as account metadata;
    // refresh invalidation uses the exact monotonic revision below.
    val passwordChangedAt: Long = 0,
    // Incremented atomically with every password mutation and copied into refresh tokens.
    // Equality on /refresh avoids timestamp precision and clock-ordering ambiguity.
    val credentialRevision: Long = 0,
    // Per-user language (V1, Lettuce's V61): the UI language at sign-in and the language
    // of every email sent to the user. Set at create; never client-settable via the
    // whole-user PUT — changed only by PUT /flow-users/{id}/language (target user or ADMIN).
    val language: String = "en",
    val ssoAllowed: Boolean = false,
    val ssoRevision: Long = 0,
) {
    // The bcrypt hash is a credential in its own right (offline cracking), so it never renders.
    override fun toString(): String =
        "FlowUser(name=$name, email=$email, passwordHash=${maskedSecret(passwordHash)}, role=$role, " +
            "disabledFeatures=$disabledFeatures, passwordChangedAt=$passwordChangedAt, " +
            "credentialRevision=$credentialRevision, language=$language)"

    /** The wire/claim shape: additional roles only — empty for a regular user. */
    val additionalRoles: Set<FlowUserRole>
        get() = role.asAdditionalRoles()

    internal val canUseSso: Boolean
        get() = ssoAllowed && role == FlowUserRole.USER && Feature.MFA in disabledFeatures
}

/** The wire/audit shape of one stored role: additional roles only — empty for the baseline. */
fun FlowUserRole.asAdditionalRoles(): Set<FlowUserRole> =
    if (this == FlowUserRole.ADMIN) setOf(FlowUserRole.ADMIN) else emptySet()

@Serializable
data class FlowUserCreateRequest(
    val name: String,
    val email: String,
    // Client-generated (the SPA's utils/password.ts) and shown to the admin exactly once —
    // the server stores only the bcrypt hash and never returns plaintext.
    val password: String,
    val roles: List<FlowUserRole>? = null,
    /** Create-only (the whole-user PUT never touches it); omitted = English. */
    val language: String? = null,
) {
    override fun toString(): String =
        "FlowUserCreateRequest(name=$name, email=$email, password=${maskedSecret(password)}, roles=$roles, " +
            "language=$language)"
}

@Serializable
data class FlowUserUpdateRequest(
    val name: String,
    val email: String,
    val roles: List<FlowUserRole>,
    val ssoAllowed: Boolean? = null,
)

@Serializable
data class FlowUserResponse(
    val id: UInt,
    val name: String,
    val email: String,
    /** Additional roles only — empty for a regular user (the standing wire shape). */
    val roles: List<FlowUserRole>,
    /** Per-user feature flags (V5) — the admin-disabled set; empty = full access. */
    val disabledFeatures: List<Feature>,
    /** The stored per-user language (V1) — the ONE synced language (UI + emails). */
    val language: String,
    val ssoAllowed: Boolean = false,
)

fun FlowUser.toResponse(id: UInt) = FlowUserResponse(
    id = id,
    name = name,
    email = email,
    roles = additionalRoles.sortedBy { it.name },
    disabledFeatures = disabledFeatures.sortedBy { it.name },
    language = language,
    ssoAllowed = ssoAllowed,
)

/** Body of PUT /flow-users/{id}/language (target user or ADMIN — the switcher's save). */
@Serializable
data class FlowUserLanguageUpdateRequest(val language: String)

/** Wholesale replacement of a user's disabled-feature set (PUT /flow-users/{id}/features). */
@Serializable
data class FlowUserFeaturesUpdateRequest(val disabledFeatures: List<Feature>)

typealias FlowUserPageResponse = ch.nokillswit.infra.paging.PageResponse<FlowUserResponse>

/** The single stored role from a wire roles set: ADMIN present wins, else the baseline. */
fun rolesToStored(roles: Collection<FlowUserRole>?): FlowUserRole =
    if (roles != null && FlowUserRole.ADMIN in roles) FlowUserRole.ADMIN else FlowUserRole.USER

@Serializable
data class PasswordUpdateRequest(
    val password: String,
    // Required when a caller changes their OWN password (even an admin); not required
    // for an admin resetting somebody else's.
    val currentPassword: String? = null,
) {
    override fun toString(): String =
        "PasswordUpdateRequest(password=${maskedSecret(password)}, currentPassword=${maskedSecret(currentPassword)})"
}
