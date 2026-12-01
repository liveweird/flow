### Authorization model

Layered RBAC. Implemented in the `server/src/main/kotlin/authz/` package.

- **Global roles are an additive set**: every user is implicitly a regular user (USER is the
  baseline — never transmitted), and additional roles — currently only `ADMIN` (`FlowUserRole` in
  `flowusers/FlowUser.kt`; a future role is just a new enum value) — only ever ADD privileges. The API
  carries them as a `roles` array (`[]` = regular user); `isAdmin()` (`authz/Guards.kt`) =
  `ADMIN ∈ roles`. Storage is a single `users.role` column with a CHECK (V1) — the **wire shape is
  already the set** (`roles` claim + `LoginResponse.roles`), so moving to a Lettuce-style
  `user_roles` join table when a second additional role arrives never breaks issued tokens or
  clients. **ADMIN is the management role**: it owns the whole user-management surface (the
  `/flow-users` CRUD below) and may reset any user's password (`requireSelfOrAdmin`'s admin branch);
  the management surfaces attach to it (users and, with flat teams, team CRUD and membership).
- **Login** issues a **pair** of JWTs, both carrying `email`, `userId`, a `roles` array claim, a
  `credentialRevision` and a `typ` claim (`"access"` / `"refresh"`), minted by `auth/Tokens.kt`
  (`JwtConfig.issueAccessToken` / `issueRefreshToken`). The short-lived **access** token
  (`jwt.accessExpiresInSeconds`, default 900) is the API bearer; the longer-lived **refresh**
  token (`jwt.refreshExpiresInSeconds`, default 3600) is exchanged at `POST /api/v1/refresh` for a
  fresh pair. `LoginResponse` (also the `/refresh` response) exposes `token`/`expiresAt`,
  `refreshToken`/`refreshExpiresAt`, `userId`, and `roles`. The `jwt {}` verifier in
  `plugins/Security.kt` additionally requires `typ == "access"` and runs the per-request account check
  (`TokenBlocklistService.accessVerdict`: one uncached statement - non-revoked `jti`, user exists and not deleted,
  `credentialRevision` and `roles` equal the stored ones; `security.md` "JWT model"), so a refresh token cannot
  authenticate an API call and a stale access token is a `401` on its very next request.
- **Session auto-extension (pure sliding).** `/api/v1/refresh` (rate-limited, no `authenticate` —
  the access token may be expired) verifies the refresh token's signature/issuer/audience/`typ`/
  non-revocation, then does **one** `userService.read(userId)` to confirm the user is still active
  (soft-delete-filtered) and pick up their current roles/email, **requires the signed
  refresh-token `credentialRevision` to equal `users.credential_revision`**. Every password
  change/reset/bootstrap rotation increments that revision atomically with the hash update, so
  even changes in the same millisecond invalidate earlier credentials. Missing or malformed
  revision claims are rejected. The refresh token is **rotated**: after those checks pass, its `jti` is claimed
  with one atomic insert into the blocklist (`TokenBlocklistService.claimRefresh`, until the token's own expiry) and a fresh
  pair is minted - only the claim is atomic, not the delivery of the response. So it works once; a replay inside the
  60-second grace (`security.refresh.replayGraceSeconds`; covers a lost response and the loser of two racing tabs) is
  answered with another pair (at most twice per token, and a logout that reaches the route ends the grace of that user's rotations) and audited
  `refresh.replay_grace`, a replay after it is the uniform `401` with
  `refresh.rejected reason=replayed` (`revoked` stays for logout-revoked tokens; the grace/records are in memory,
  per instance, and a restart falls back to strict - `security.md` "Token storage"). There is no family-wide revocation; the superseded access token lives until its own expiry; an idle session (no refresh
  within the refresh TTL) ends, as does one hit by a password change/reset or account delete (`security.md` "Token storage"
  states the consequence). Every rejection is audited (`refresh.rejected` with `reason`). Frontend:
  `web/src/api/http.ts` `authedFetch` silently refreshes (single-flighted within the current
  session, and serialised across tabs by a Web Lock where the browser has one) and retries once on a `401`; a refresh rejected because another tab already
  rotated the pair adopts the pair in storage instead of signing out; on a definitive refresh rejection it clears only the
  session that initiated the request. Responses from an obsolete session cannot publish
  credentials, clear a newer session, or retry an operation as the newer account. Logout clears
  local credentials immediately and revokes its captured token pair best-effort; when its access token has expired
  (`/logout` needs one) it renews the pair detached from the cleared session and revokes the NEW pair.
- **The public surface** declares `security: []` in the spec:
  `POST /login`, `/login/mfa`, `/refresh`, `/password-reset`, `/password-reset/confirm`, and the two probes
  `GET /api/v1/health` (liveness — the process answers) and `GET /api/v1/ready` (readiness — a
  database round trip within a short budget, else `503`; `plugins/Health.kt`). The login options
  and the opt-in Okta start, callback and exchange are public too. An exchange issues tokens only
  for an eligible account approved by an administrator. The approval is written through the
  ADMIN-only `PUT /api/v1/flow-users/{id}`. Probes disclose
  nothing but `{status: ok}`; everything else sits inside `authenticate {}` (`AnonymousAccessTest`
  sweeps it from the spec — the "401 sweep": every operation without a declared `security: []` is
  probed token-less, so a new route is covered the moment its spec entry lands).
- **A reset token authorizes exactly one thing**: replacing that one account's password through
  `POST /password-reset/confirm`, never a bearer-authenticated call. The confirm checks the grant before validating the
  password (a uniform `401` for an unknown, expired, used or stale grant, so `401` wins over `400`), then rechecks expiry,
  the credential revision and the email under a user-row lock while it consumes the grant and writes the password in one
  transaction. Confirmation invalidates every session of the account and any pending MFA challenge; normal sign-in,
  including enabled MFA, still follows. The authenticated ADMIN password `PUT` is unchanged. Details: `security.md`
  "Self-service password reset by confirm link".
- **Guards** in `authz/Guards.kt` are plain `suspend`-friendly function calls used at the top of
  each route handler — there is no Ktor plugin or DSL. Each route reads `call.caller()` (which
  parses the JWT claims into a `CallerPrincipal{userId, email, roles}` — missing/unknown claims
  throw `UnauthorizedException`) and then invokes the relevant guard: `isAdmin(caller)`,
  `requireAdmin(caller)`, `requireSelfOrAdmin(caller, targetUserId)`, `requireTeamManagerOrAdmin(caller, teamId,
  isManager)` (V23: ADMIN, or the team's ACTIVE manager via the injected `TeamService.isActiveManager` lookup, which
  answers false for a missing team so the 403 is uniform — consumed by the capacity writes, V24), plus
  `requireFeatureEnabled` (awaiting its first area-gating consumer); new guards join this file so the whole policy stays
  in one place.
- **Resource rules**:
  - `/api/v1/flow-users` (list/create) and `PUT`/`DELETE /api/v1/flow-users/{id}` → **ADMIN only** — the
    whole management surface is admin-gated (the list included; regular users keep only the self
    password change). `GET /flow-users/{id}` → target user or ADMIN, **guard-before-read** (an
    unauthorized caller 403s uniformly whether or not the id exists). Two protections with a
    deliberate 403/409 split: **self-delete is a `ForbiddenException` (403)** — a
    permissions-shaped rule about WHO acts — while **deleting or demoting the LAST active
    administrator is a `ConflictException` (409)** — a state-shaped rule about what the system
    can afford to lose. Initial passwords are client-generated (the SPA) and stored only as
    bcrypt hashes; no response carries plaintext.
  - `/api/v1/teams` (V6, flat teams) → `GET` list and `GET /{id}` **any authenticated user**
    (teams are the ownership unit later domain features will point at: the Teams page reads
    them); `POST` and `PUT`/`DELETE /{id}` **ADMIN only**, with `requireAdmin` BEFORE the body decodes and the
    id lookup (guard-before-read: a non-admin probe gets a uniform 403 whether or not the id exists, and a
    non-admin's malformed body stays 403). (The Flow-login roster pair `POST`/`DELETE /{id}/members/{userId}`, the
    create's `memberIds` and the `members`/`memberCount` fields were removed with V30 on 2026-10-17: nothing read the
    roster, a team's members are its dated Jira-account membership below.) A
    case-insensitive name clash with an active team `409` (the V6 partial index). The optional
    `managerUserId` (V23; create and the full-replace PUT — omitted = no manager) must be an ACTIVE user,
    else `400` ("Unknown or deleted manager ids"); `TeamResponse`/`TeamListItem` carry `managerUserId` +
    `managerName`, both null for a soft-deleted manager. Being a team's manager grants NO write on the team
    record itself (still ADMIN only) — only the capacity edits, via `requireTeamManagerOrAdmin`. `GET /api/v1/reports/filters` (any authenticated user, D12) also lists each team's RAW `managerUserId` — unlike `GET /teams` it is NOT blanked for a soft-deleted manager, and it carries no name or email: an id alone discloses nothing the teams list does not, a deleted user's id can never match a signed-in viewer, and the Home page needs it to default to "the teams I manage" without a server default that would depend on who asks (`ReportRoutesTest`).
    Mutations audit `team.created/updated/deleted` and `team.manager_changed` (only on an actual change). Tests: `TeamTest`, `GuardsTest`.
  - `/api/v1/service-tokens` (V48, `integration/ServiceTokenRoutes.kt`) → **ADMIN only, the whole surface, reads included** (the registry
    holds credentials): `requireAdmin` runs FIRST on every operation, before the id lookup and before the body decodes, so a non-admin
    gets a uniform `403` for a missing id and a malformed body alike. List/create/get and `POST /{id}/revoke` (terminal; `404` unknown,
    `409` already revoked); no `PUT`/`DELETE`. A live-name clash is `409`, an expired but unrevoked token included. Audits
    `service_token.created/revoked`, never the secret. Tests: `ServiceTokenRoutesTest`, `AuditTest`.
  - `/api/v1/integration/**` (`integration/IntegrationRoutes.kt`: `me`, `teams`) → **service token only, read-only, nothing caller-shaped**: the one
    `authenticate(SERVICE_TOKEN)` block, GET only; a user's JWT is a `401` there and a service token is a `401` everywhere else (`security.md` "Service
    tokens", `ServiceTokenSurfaceTest`). No guard runs because there is no caller: `call.caller()` throws for a token call, so no `requireAdmin`/manager check
    can be evaluated against it, and the documents carry no per-caller field (`canEdit`, coefficients, cells, emails, user ids). Tests: `ServiceTokenAuthTest`,
    `IntegrationTeamsReadTest`.
  - `/api/v1/teams/{id}/capacity` and `/api/v1/teams/{id}/sprint-calendars[/{sprintId}]` (V24, domain-model A32,
    `metrics/SprintCalendarRoutes.kt`) → **reads any authenticated** (a conscious D12 extension: the grid is a per-person
    per-day availability, effectively an absence calendar — visible to everyone; each person's productivity `coefficient` is
    shown only to editors, i.e. the team's active manager and ADMINs, and is `null` for every other reader; the team coefficient
    and the totals stay visible. The coefficient privacy is best-effort: non-editors still see `capacityMd`, the team coefficient, the
    enabled flags and the cells, from which a single counted person's coefficient can be derived — an accepted leak the user can
    tighten later by withholding `capacityMd` from non-editors. A safe default the user can loosen), **writes (the two `PUT`s) ADMIN or the team's own ACTIVE
    manager**. The write order is `requireTeamManagerOrAdmin` FIRST — before the team lookup, the sprint lookup, the body
    decode and any validation — so a plain user, a manager of ANOTHER team, a cleared grant and the
    manager of a soft-deleted team all get a uniform 403 (a malformed body or an unknown id included; a soft-deleted manager's own token is a `401` before any guard); then `404` (an ADMIN
    on a missing/soft-deleted team; a sprint that is not THIS team's — nothing is modified), `400` (shape: ranges, scales,
    duplicates; window: `days`/`cells` must be exactly the sprint's window; an unknown Jira account id — one that no ACTIVE connection's `norm.people` knows and that is neither on the stored document nor the
    current roster, so the page's own document is always saveable), `409` (the sprint
    has no start date). The path's `teamId` is bound once and handed to both the guard and the service; every write
    predicate carries `team_id = teamId`. The service re-checks a NON-admin caller's grant inside its write transaction after
    `TeamService.Teams.lockActiveForWrite(teamId)` (the `TeamMembershipService.create` precedent; `TeamService.update`'s
    manager change blocks on the same row lock), so a grant cleared a moment ago cannot ride a request that passed the route
    guard. Bodies carry no team identity and no manager field. **Reads of a soft-deleted team are `404`** (the
    `TeamService.read` posture — unlike `/jira-memberships`, whose history stays visible); a sprint of another team under
    this team's id is `404` too. `canEdit` on the GET responses is the same predicate the PUT guard evaluates. Every actual
    change bumps `config_revision` and audits `team.capacity_default_updated`/`team.sprint_calendar_updated` with
    `authorizedBy` ADMIN|MANAGER. Tests: `SprintCalendarAuthorizationTest` (the guard matrix), `SprintCalendarRoutesTest`.
  - `GET`/`PUT /api/v1/teams/{id}/work-category-targets` (V32, domain-model A43, `metrics/TeamWorkCategoryTargetRoutes.kt`) → **read any
    authenticated** (a missing or soft-deleted team is `404`); **write ADMIN only** (a team's manager does NOT get it, unlike the capacity edits —
    a target is a unit-level policy). The PUT order is `requireAdmin` FIRST — before the team lookup, the body decode and any validation — so a
    non-admin gets a uniform `403` whether or not the team exists and whatever the body; then `404` (missing/soft-deleted team), then `400`
    (percent outside 0..100, duplicate/blank/over-long key, control character, a non-empty set not summing to exactly 100, a category the team
    cannot choose — including a stored one that lost its mapping — or an omitted/null `targets`). A full replace under `lockActiveForWrite`; an
    identical re-PUT is a no-op `204`; a change audits `team.work_category_targets_updated`. Tests: `TeamWorkCategoryTargetsTest`.
  - `PUT /api/v1/flow-users/{id}/features` → ADMIN only; **self allowed** (an admin adjusting their own
    flags is a feature, and the users routes are never gated, so a fully self-disabled admin can
    always get back); unknown/soft-deleted target → 404; unknown feature name → 400 (enum
    decode); wholesale replace (idempotent — same-set re-PUT is 204, not 409); audited
    `user.features_changed` (featuresFrom/featuresTo) only on an actual change. **Per-user feature
    flags (V5, Lettuce's model)**: `Feature { MFA }` stored as the DISABLED set
    (`user_disabled_features`, no row = enabled). **`MFA` is inverted-default and login-scoped** —
    every user starts with the MFA row present (the V5 seed + the `FlowUserService.create`
    chokepoint), so email MFA is opt-in; it gates the LOGIN FLOW only, and no route names it in
    `requireFeatureEnabled` (which awaits Flow's first area-gating feature; run it as the FIRST
    guard when one arrives — before any read, so a disabled caller gets a uniform 403 even for a
    missing id). Mind the wholesale-replace PUT: a disabled set omitting MFA — including the
    empty "re-enable everything" array — ENABLES the second factor. The set rides both JWTs as
    the `disabledFeatures` claim (missing claim = empty — outstanding tokens survive the deploy;
    unknown value = 401) and `LoginResponse`/`FlowUserResponse.disabledFeatures`, so a change takes
    effect at the target's next refresh (≤15 min) or login. Flow users list:
    `feature=<F>&featureEnabled=true|false` filter pair (must come together, 400 otherwise). SPA:
    `hasFeature()` (`api/session.ts`, localStorage `flow.auth.disabledFeatures`), the per-user
    editor `/flow-users/:id/features` (the Flow users table's Features button) and the admin per-feature
    screen `/feature-flags` (state filter + bulk enable/disable over every row matching the
    current filters, behind a count-stating confirm — a client-side loop of the same per-user
    wholesale PUTs). Tests: `FeatureFlagsTest` + the GuardsTest/AuditTest cases.
  - `PUT /api/v1/flow-users/{id}/language` → **target user or ADMIN** (`requireSelfOrAdmin`, the V1
    `language` column — Lettuce's model): the ONE synced per-user language, set at create
    (`FlowUserCreateRequest.language`, default `"en"`), applied to the SPA at sign-in (rides
    `LoginResponse`, applied by `persistSession` on login/MFA/refresh) and used for every email
    sent to the user (read fresh at send time). The header language switcher is the self-service
    writer (fire-and-forget save on switch); the whole-user PUT deliberately never touches it.
    Unsupported code → 400 (after the guard — 403 wins); idempotent; audited
    `user.language_changed` on an actual change. Tests: `FlowUserLanguageTest`.
  - `PUT /api/v1/flow-users/{id}/password` → target user or ADMIN (`requireSelfOrAdmin`). New password
    must be ≥ 10 chars (`MIN_PASSWORD_LENGTH` in `flowusers/FlowUserRoutes.kt`) and ≤ 71 UTF-8 bytes
    (`MAX_PASSWORD_BYTES`, `auth/Passwords.kt` — the bcrypt ceiling), else `400`. A **self-change**
    (even by an admin) additionally requires a correct `currentPassword` in the body (else `403`,
    audited `password.change_denied`) — checked BEFORE the length validation, so 403 wins over
    400 (the convention everywhere); an admin resetting **another** user's password does not. A
    successful change stamps `users.password_changed_at` and atomically increments
    `users.credential_revision`, which invalidates all outstanding refresh tokens and pending MFA
    challenges (see "Session auto-extension") and, through the per-request revision check, every outstanding
    ACCESS token too - the token a self-change was made with is a `401` on the next request (the SPA signs out
    explicitly). Covered by `PasswordChangeTest` and `StaleAccessTokenTest`.
  - **A delete, a demotion/promotion or a password change takes effect on the account's very next request.** An
    access token's `jwt {}` validation (`plugins/Security.kt`) runs ONE uncached statement over the user row
    (`TokenBlocklistService.accessVerdict`): a soft-deleted user is `401` (`access.rejected reason=user_gone`), a token
    whose `roles` differ from the stored role is `401` `roles_changed` (the SPA's `401` -> `/refresh` then succeeds
    with the NEW roles and re-renders; a delete or password change makes the refresh fail too, which signs the user
    out), a changed `credentialRevision` is `401` `credential_changed`, a logged-out `jti` is `401` `revoked`. The
    `ADMIN` guards therefore never run on a stale role, `caller()` still reads `roles`/`disabledFeatures` off the (now
    verified) claims, and `disabledFeatures` alone still lags to the next refresh (`FeatureFlagsTest`). Over HTTP the
    caller of `DELETE /flow-users/{id}` is therefore always an active admin, so the last-admin `409` is reachable only
    as a race (the caller deleted between the access check and the locked admin count; pinned with a lock-wait test in
    `FlowUserRoutesTest`) - the self-delete `403` is the HTTP answer.
  - **The team-manager grant is checked in the database on every request too, by its own predicate.**
    `requireTeamManagerOrAdmin` asks `TeamService.isActiveManager` (an ACTIVE team whose `manager_user_id` is the caller
    AND an ACTIVE user) per request, so assigning or clearing a manager takes effect on the very next request (a
    soft-deleted manager's token is already a `401` at the access check; the ACTIVE-user predicate stays as the second
    line); its ADMIN short-circuit rides the (verified) JWT roles. Never cache the verdict in a claim. Compare people
    (`GET /reports/compare-people`) is a second consumer, read-shaping rather than a guard: the route asks `isActiveManager`
    (after the ADMIN short-circuit) to decide whether the per-person capacity block is computed and returned. (The Cost matrix's
    capacity column was the first; it was removed with the Costs revamp, A39 amended, so `GET /reports/costs` has no caller-shaped part -- its per-sprint `capacityMd` is the team's figure, shown to every viewer, A44.)
- **Existence disclosure (403 vs 404) — deliberate policy (API-ERR-006)**: two sanctioned idioms,
  and every new resource picks one consciously rather than mixing them. **Guard-before-read**
  (`GET /flow-users/{id}`): a forbidden caller gets a uniform 403 whether or not the id exists — use it
  where existence itself is sensitive. **Read-before-guard**: missing → 404, existing-but-
  forbidden → 403 — acceptable where ids are sequential and existence is no secret. The password
  PUT effectively guards first (`requireSelfOrAdmin` needs no read), then maps a zero-row update
  to 404 — safe because the only callers past the guard are the target and admins.
- **Audit on denial**: every 403 emits `authz.denied` (method/path/byUserId/detail) from the
  `ForbiddenException` handler in `plugins/ErrorHandling.kt` — denials are part of the security
  trail, and route code gets it for free by **throwing**, never hand-rolling a 403 response. See
  "Audit trail" in `.claude/docs/observability.md`.
  - `/api/v1/data-sources` (v0.2.0, V8) → **ADMIN only, the whole surface** — unlike teams, the
    list/get reads are gated too (there is no any-authenticated read here; the connection holds a
    credential). `requireAdmin` runs BEFORE `call.receive()` on every mutation (guard-before-read,
    like teams). `jira.siteUrl` is the connection's identity (mirrors Toadie's `baseUrl` rule): a
    PUT changing it is `409`; a case-insensitive name clash with an active data source is `409`
    (the V8 partial index); so are the two scope rules (`.claude/docs/ingestion.md` "Data sources"): a create on a
    Jira site other than the one every active source uses, and a create or update whose `projectKeys` repeat a key of
    another active source - both a `ConflictException` subtype carrying its own problem `type`
    (`urn:flow:problem:data-source-other-site` / `…-project-overlap`) and the conflicting source's path as `instance`,
    audited `data_source.scope_rejected`, answered after validation (400 wins) and after the 403 guard. `jira.apiToken` is write-only — required on create, optional on
    update (omitted keeps the current token, present rotates it, audited separately as
    `data_source.token_rotated`); no response or audit event ever carries it, only
    `jira.hasApiToken`. **The GitLab kind (1.34.0)** rides the same routes with a `gitlab` block instead of `jira` (exactly one, else `400`;
    the block sets the kind, which is fixed: the other block on a PUT, or a different canonical `gitlab.baseUrl`, is `409`; `gitlab.token`
    is write-only like the Jira token, only `gitlab.hasToken` is echoed; `gitlab.pathExclusions` is validated after the guard - more than 100 patterns, one outside 1-255 characters
    (after `sanitizeSingleLine`, whose control-character refusal is a `400` too) or one that is not a valid glob is a `400`; the audit events never carry the patterns). Its own scope `409`s are
    `urn:flow:problem:data-source-other-instance` / `…-group-overlap`; a base URL off the operator's `GITLAB_ALLOWED_HOSTS`, or any GitLab
    write while the kind is off, is a `400` carrying `gitlab-host-not-allowed` / `gitlab-disabled`; the stored Test connection of a GitLab row
    while the kind is off is `409 data-source-kind-unsupported`. **`GET /api/v1/data-sources/kinds`** (ADMIN, `requireAdmin` first; `{items}` of
    `{kind, enabled, allowedOrigins, defaultPathExclusions}`) tells the editor which kinds can be created: nothing in it is a secret (the operator's own host list), but
    like the rest of the surface it is not an any-authenticated read. Delete is soft (disables the connection; the raw/normalized rows purge
    later per the v0.2.0 plan's grace-period amendment). Mutations audit
    `data_source.created`/`.updated`/`.token_rotated`/`.deleted` (the first two and `.tested`/`.scope_rejected` carry `kind` and `host`).
    Tests: `DataSourceRoutesTest`, `GitLabDataSourceRoutesTest`, `GitLabScopeTest`.
  - `/api/v1/data-sources/{id}/sync-jobs` (`POST`/`GET`, `GET .../sync-jobs/{jobId}`,
    `POST .../sync-jobs/{jobId}/cancel`, `ingest/SyncJobRoutes.kt`) → **ADMIN only**, `requireAdmin`
    before `call.receive()` on the enqueue mutation (guard-before-read/-body, the data-sources
    idiom). A caller-requested `PURGE` kind is `400` — only the scheduler enqueues it. Mutations
    audit `sync_job.requested`/`.cancel_requested`. Tests: `SyncJobRoutesTest`.
  - `GET /api/v1/data-sources/{id}/status` (v0.2.0 plan §9/§12 item 7, `ingest/SyncStatusRoutes.kt`)
    → **ADMIN only, read-only** — a diagnostic view over state the data-sources/sync-jobs/cursors
    surfaces above already own (connection summary, stream cursors, raw-store counts, last job per
    kind, the running job), assembled here rather than duplicated. No mutation, so no audit event of
    its own — see `.claude/docs/ingestion.md` "Sync status endpoint" for the response shape. Tests:
    `SyncStatusRoutesTest`.
  - `GET /api/v1/data-sources/{id}/raw-issues/{issueKey}` (v0.2.0 plan §9/§12 item 8b,
    `ingest/RawIssueInspectorRoutes.kt`) → **ADMIN only, read-only** — one raw Jira issue's stored
    payload, changelog/worklog history and (once processed at least once) its `norm.*` shape.
    `requireAdmin` runs before the data-source existence check (guard-before-read, the data-sources
    idiom); `issueKey` is validated (`ISSUE_ID_PATTERN`/`ISSUE_KEY_PATTERN`, `400` otherwise) before
    the lookup itself, and a `404` precedes the size cap: an issue whose stored text is over
    `jira.processPageBytes` is `413` `problem+json` (constant detail, answered by the route itself, before any of its text is read). A
    tombstoned issue is still returned, never `404`. No mutation, so no audit
    event of its own — see `.claude/docs/ingestion.md` "Raw issue inspector". Tests:
    `RawIssueInspectorTest`.
  - `GET /api/v1/data-sources/{id}/profile` (v0.2.0 plan §8/§9/§12 item 9, `ingest/DataProfileRoutes.kt`)
    → **ADMIN only, read-only** — the connection's stored data profile
    (`source_connections.profile`/`profile_at`), computed by the PROFILE step after every successful
    SYNC/REPROCESS. `computedAt` is `null` before the connection's first PROCESS pass rather than a
    `404`. No mutation, so no audit event of its own — see `.claude/docs/ingestion.md` "Data profile".
    Tests: `DataProfileTest`.
  - `GET /api/v1/data-sources/{id}/code-identities`, `PUT`/`DELETE …/code-identities/{identityKey}` and `POST …/code-identities/confirm-proposals`
    (`identities/CodeIdentityRoutes.kt`, V45) → **ADMIN only, the whole surface.** `requireAdmin` is the FIRST statement of every handler,
    before the data-source lookup, the key, the query and the body, so a non-admin gets ONE uniform `403` for a missing id, a Jira id, a
    malformed key and a malformed body alike. Then the order is `404` data source (missing or soft-deleted) → `409`
    `data-source-kind-unsupported` (not a GitLab source: the mirror of the metrics-config `409` for GitLab, from the one `read`) → `400` (key
    pattern, query, body) → `404` (the identity: none in this connection's code layer and no decision stored for the key; or, on `DELETE`, no
    decision) → `400` unknown Jira account (the client-supplied-FK idiom of the team memberships; skipped when the stored decision already names
    that account). The host a decision is stored under comes from the path's data source, never from the body. **The list carries the GitLab
    addresses** (`emails`), to ADMIN only (every `/api/` answer is `no-store`; the server never places a stored address in a URL, a log line or an audit field; `q` is search text an admin typed, which may contain one, as flow-users' `q` already may). Audits:
    `code_identity.decided`, `code_identity.decision_removed` (`observability.md`). Tests: `CodeIdentityRoutesTest`.
  - `GET /api/v1/telemetry/current` and `GET /api/v1/telemetry/history?group=&range=` (`telemetry/TelemetryRoutes.kt`) → **ADMIN only, read-only**
    (operational data: process sizes, container limits, connection names and their sync health). `requireAdmin(call.caller())` is the first
    statement, before the query is read, so a non-admin gets the uniform `403` for a bad or missing `group`/`range` too (`403` outranks `400`);
    only then is an unknown, missing, blank or repeated `group` / `range` a `400`. No mutation, so no audit event of its own (a denial is the
    generic `authz.denied`); both ride the per-user `telemetry` rate bucket (30/min, mounted inside `authenticate`; `security.md` "Telemetry"). The `web`/`all` roles serve them; a
    `worker` answers `404` like every API route (`servesApi()`). Connections appear by id and name ONLY (`DataSourceService.connectionHealth`,
    never the settings, site URL, email or token). See `.claude/docs/observability.md` "Telemetry" for the shapes. Tests: `TelemetryRoutesTest`.
  - `GET/PUT /api/v1/metrics-settings` (v0.3.0 M1 commit 3, `metrics/Metrics.kt`) →
    **ADMIN only, the whole surface** — the ONE global `metrics.settings` singleton every DERIVE run
    reads (`.claude/docs/domain-model.md` "Configuration"); `requireAdmin` runs before `call.receive()`
    on the PUT (guard-before-body). A full-replace PUT bumps `config_revision` in the same
    transaction, audited `metrics_settings.updated`. Tests: `MetricsSettingsRoutesTest`.
  - `/api/v1/public-holidays` (V25, `metrics/PublicHolidayRoutes.kt`, Lettuce's dictionary without its feature flag) → **`GET` any
    authenticated, `POST`/`DELETE` ADMIN only**, guard before the body decode and before the id lookup (a non-admin probe of a missing id
    is `403`, not `404`). `POST` is `201` + `Location` (`400` shape, `409` duplicate date via the central unique-violation mapping),
    `DELETE` `204`/`404`; both audited (`public_holiday.created`/`.deleted`) and both bump `config_revision`. Tests: `PublicHolidayTest`.
  - `/api/v1/teams/{id}/jira-memberships` (D1, `metrics/TeamMembershipRoutes.kt`) → **reads any
    authenticated** (the team-reads posture above), **writes ADMIN only**, guard before the id
    lookup/body decode. **`GET` is read-before-guard, not guard-before-read**: the team need only
    EXIST — a soft-deleted team's history stays visible (`200`), the soft-delete
    convention ("a soft-deleted team keeps its history for the record"); only a team id that was
    NEVER created is `404`. `POST` requires the team to be ACTIVE, and locks the team row
    (`TeamService.Teams.lockActiveForWrite`) for the whole transaction so a concurrent
    `TeamService.delete` can never race an insert into a team mid-soft-delete — a missing,
    soft-deleted, or concurrently-deleted team is `404`. `PUT`/`DELETE` of an EXISTING membership
    row need no team-active check at all (the row's own `team_id` FK already proves the path's
    `teamId` was real) — an admin can still correct or remove a historical row after its team is
    gone. `accountId` (create only) must be known to `norm.people` for SOME connection — an unknown
    Jira account id is `400` (the client-supplied-FK idiom, `TeamService`'s own
    `requireActiveUsers` precedent). An overlapping `[validFrom, validTo)` interval for the same
    account is `409` (the exclusion constraint, invariant 1 — `.claude/docs/persistence.md` "The
    `metrics` schema — configuration (V15)"). **Soft-deleting a team closes/removes its own open
    memberships in the SAME transaction** (`TeamService.delete`, a cross-feature write — see
    persistence.md) — otherwise a deleted team could strand an account behind an open membership
    it can never end, permanently blocking that account's `EXCLUDE` constraint from ever admitting
    a new team. Every ACTUAL change (not a no-op PUT re-submitting the same dates) bumps the shared
    `config_revision` (the same singleton `/metrics-settings` reads) and audits
    `team.jira_membership_added`/`.updated`/`.removed`. The list read carries each row's `displayName` (`norm.people` of active
    connections, the person's own `active` flag ignored, so a departed member keeps a name) via `WorkItemStore.displayNames`.
    Tests: `TeamMembershipRoutesTest`,
    `TeamTest` (the team-delete membership-closing case).
  - `GET /api/v1/jira-teams`, `GET /api/v1/teams/{id}/jira-memberships/seed-candidates?atlassianTeamId=` and
    `POST /api/v1/teams/{id}/jira-memberships/seed` (D1 seeding from the Atlassian Team field,
    `metrics/TeamMembershipSeedRoutes.kt`) → **ADMIN only, all three, reads included**: the seed prepares and performs
    `/jira-memberships` writes (ADMIN only), and the preview pairs a person with per-team issue counts and first/last-seen
    days, which no any-authenticated surface shows. `requireAdmin` runs BEFORE the id lookup, the query and the body decode
    (a non-admin gets a uniform 403 for an unknown team, a missing/blank `atlassianTeamId` or a malformed body). Then, in the
    `POST /jira-memberships` order: `400` shape (blank/overlong team id, `accountIds` not 1..100 distinct non-blank ids,
    control characters — before the team lookup), `404` (the team must be ACTIVE for the preview AND the apply; the apply
    locks it like `create`). The apply recomputes the candidates in its own transaction and creates each requested account
    through `TeamMembershipService.insertMembership` or skips it (`CONFLICT` / `NOT_A_CANDIDATE`) — a skip is `200`, never
    an error; nothing created means no revision bump and no audit line. A concurrent write that slips an overlap between the
    recompute and the insert answers the central `409` (declared on the operation) and rolls the whole batch back — pinned
    deterministically by holding an overlapping raw insert open until the seed waits on it (`pg_stat_activity`), then committing.
    The rows are inserted in account-id order, so two concurrent seeds cannot deadlock (`40P01` would be a `500`). The candidates
    are TASK-level issues only (the A31 epic/task rule); a CLOSED membership reaching past the first issue moves the start
    forward instead of conflicting, an OPEN one is the `CONFLICT`. One `config_revision` bump per batch; audited
    `team.jira_memberships_seeded`. Tests: `TeamMembershipSeedRoutesTest`.
  - `GET /api/v1/jira-users` (v0.3.0 M1 commit 3, `metrics/JiraUsersRoutes.kt`) — **`scope=UNIT`
    (default), any authenticated**: restricted to accounts already relevant to this unit's own data
    (an assignee or worklog author on an ACTIVE connection's live work items, or one that ever held
    a `metrics.team_membership` row) — D12 exposes only names another any-authenticated surface can
    already produce; `/jira-memberships` itself only ever carries an `accountId`, never a display
    name, so this is the FIRST place that pairs one with the other. **`scope=SITE`, ADMIN only**
    (`requireAdmin` runs on the RAW `scope` before anything decodes or validates — a non-admin gets a
    uniform `403` for `SITE` and for any spelling that is not plainly `UNIT`, so 403 wins over the enum's
    400) — the whole site directory, for picking a brand-new team member. `q` substrings the display name OR the account id (case/accent-insensitive; a control character is a `400` via `sanitizeSingleLine`);
    `teamId` narrows to that team's CURRENT membership, combined with `scope` by set intersection
    (an unknown `teamId` is simply an empty page, not an error — no path id is involved). No
    mutation, so no audit event of its own. Tests: `JiraUsersRoutesTest`.
  - `GET/PUT /api/v1/data-sources/{id}/metrics-config` + `GET .../metrics-config/options` (v0.3.0
    M1 commit 4, `metrics/MetricsConfigRoutes.kt`) → **ADMIN only, the whole surface** —
    `requireAdmin` runs before the data-source existence check, which itself runs before the body
    decodes on the PUT (the data-sources idiom: `403` wins over `404` wins over `400`). `GET`
    returns the connection's stored per-connection config, or the computed DEFAULTS when nothing is
    stored (`configured: false`, `.claude/docs/metrics.md` "Configuration model"). `PUT` is a full
    replace over all eight per-connection tables in one transaction; every id is validated against
    this connection's own `norm` reference rows (and its stored data profile, for field ids) —
    `400`, the client-supplied-FK idiom, never `404` (there is no path id inside the body). A board
    mapped to a team already mapped elsewhere is `409` (D10, the `uq_metrics_board_team_map_team_id`
    unique violation). Bumps the shared `config_revision` unless the PUT is byte-for-byte identical
    to what is already stored (the features-PUT no-op precedent), audited
    `metrics_config.updated`. `options` is read-only, no audit event. Tests:
    `MetricsConfigRoutesTest`.
  - `/api/v1/reports/*` (v0.3.0 M4 commit 10a, `reports/ReportRoutes.kt`) → **any authenticated
    user, the WHOLE surface, read-only** — D12 ("every signed-in user sees every report at every
    level"), no `requireAdmin` guard anywhere in this package (unlike every other `metrics/`
    surface above, all of which are ADMIN-gated). No mutation exists or ever will in this package
    (reports only ever read `norm`/`metrics.*` rows another feature already wrote), so no audit
    event of its own — see `.claude/docs/observability.md`. The drill lists (`GET /reports/<report>/items`, `reports/ReportDrillRoutes.kt`)
    are reports like the rest: any authenticated user, read-only, `call.caller()` first (the same `reportGet` registrar), no audit.
    The Home overview adds two such operations, `GET /reports/home` (no parameters, so `call.caller()` is the whole guard) and `GET /reports/home/items`
    (`view` and `teamId` validated after the guard: `400` for a missing or unknown `view`, a missing, `0`, unknown or inactive `teamId`); both
    any authenticated user, read-only, no audit (`reports/HomeRoutes.kt`). The overview shows every signed-in user each active connection's last successful sync
    and DERIVE time -- a conscious D12 choice (connection names are already public through `/reports/filters`; the ADMIN-only `sync-status` stays the detailed view).
    Person trend (Report 20, A46) adds `GET /reports/person-trend`: any authenticated user, read-only, no audit, `call.caller()` first, then its own parser (`400` for a missing or repeated
    `accountId`, a `teamId`, `lastSprints` or `sprintId`, or a bad range); it has no capacity row, so unlike Compare people nothing in its response depends on the caller (`reports/PersonTrendRoutes.kt`). Its drill `GET /reports/person-trend/items` is the same: `call.caller()` first, then the parent's parser, then `view`, `pointEnd` and `bucketIndex` (all `400`); it carries no capacity and is open to every signed-in user.
    `GET /reports/filters` (this commit)
    takes no query parameters and declares no `400`; a later report's own filter parameters are
    validated by `reports/ReportFilter.kt`'s shared parser (`400`, the client-supplied-FK idiom:
    structural checks only — mutual exclusion, ranges, ISO date syntax, and the **scope guard**: a request naming no `teamId`/`domain`
    (Commitments and Sprint consistency: no `teamId`; Epic progress: no `epicId`/`domain`/`teamId`) is `400`, a validation refusal, not a denial — no
    `403`, no audit — checked right after `call.caller()` and the period / `accountId requires teamId` checks, before the cache validators; no ADMIN
    exemption, `reports.md` "Scope" — never a DB existence
    check, which is each report's own service's job once it reads the filter back). Tests:
    `ReportFilterTest` (the parser's own 400 matrix, no DB), `ReportRoutesTest` (`200` for a
    non-admin caller). **The one exception to "everyone sees the same response"** (A41): Compare people's per-person capacity
    (the four capacity rows and the `capacity` block of `GET /reports/compare-people`) is returned only to an ADMIN or the ACTIVE manager of EVERY team
    either of the two people belonged to during the period (all or nothing for the pair; a pair with no team, or one that belonged to a since-deleted team -- which has no active manager -- is ADMIN only),
    decided in the route before the report read and re-checked against the memberships the report itself reads (a team outside the checked set drops the
    capacity), no `403`, no audit. The drill `GET /reports/compare-people/items` carries no capacity and is open to every
    signed-in user. It is a conscious D12 exception of the same kind as the
    coefficient privacy on the capacity GET -- not a guard. The Cost matrix's per-person capacity column was the first such exception (A39); it was
    removed with the Costs revamp, so `GET /reports/costs` and `/costs/items` have no caller-shaped field and no role branch: every signed-in user gets the same response by construction
    (`ReportCostsTest` runs every request as a plain USER, proving that role reads every level and optional parameter, not a comparison across roles).
    Tests: `ReportComparePeopleTest`, `ReportCostsTest`.
- **Exceptions**: `UnauthorizedException` (→ 401), `ForbiddenException` (→ 403),
  `NotFoundException` (→ 404), `ConflictException` (→ 409), and `TooManyRequestsException` (→ 429) live
  in `authz/Exceptions.kt` and are mapped in `plugins/ErrorHandling.kt`. **All error bodies are
  RFC 7807 `application/problem+json` (API-ERR-001/002)**
  (`ProblemDetail{type,title,status,detail,instance}`; `instance` defaults to the request path
  without query parameters) — emit them via the `ApplicationCall.respondProblem(status, detail)`
  helper (it uses an explicit `TextContent` so ContentNegotiation does not relabel the media type
  as `application/json`). `StatusPages` routes `BadRequestException`→400 (**with fixed vocabulary
  for converter failures**: a `ContentConvertException` anywhere in the cause chain
  (ContentNegotiation's malformed-JSON wrap, whose raw message carries the target FQCN) answers
  "Request body is invalid or does not match the expected schema", and the Resources decode wrap
  "Can't transform call to resource" answers "Path or query parameter is malformed"; our
  validators' own messages, cause-less, pass through), `CannotTransformContentToTypeException`→400
  when Content-Type is absent, otherwise →415 for an unsupported request media type (the abstract
  ContentTransformationException parent is deliberately not caught), the typed exceptions as above
  (**the route 404 convention**: read preambles and zero-row mutation results
  `throw NotFoundException("<Resource> not found")` — never a hand-rolled
  `respondProblem(NotFound, …)` + return), unique-violation `23505`→409 and NUL-byte `22021`→400
  (via the R2DBC/Exposed cause-chain walkers), a query cancelled by its statement timeout `57014`→500 (under
  `/api/v1/reports/` only, with the "exceeded its time budget — narrow the selection" detail and a WARN without a stack,
  `reports.md` "Query budget"; anywhere else it is the logged catch-all), and a catch-all `Throwable`→500 (logged) through
  that helper. A `status(TooManyRequests)` handler additionally gives the `RateLimit`
  plugin's bodiless 429 (per-IP buckets, and the per-USER `reports` bucket) a generic problem body and emits the `rate_limit.exceeded` audit event
  (bucket/method/path, coalesced to one per bucket per minute with a `suppressed` count — per user, with `byUserId`, for the `reports` bucket —
  `observability.md`) — **that handler rewrites any non-StatusPages
  429**, which is why caller-specific 429s (the login lockout) must go through
  `TooManyRequestsException` (handled calls are marked and skipped) — and a sibling
  `status(MethodNotAllowed)` handler gives routing's bodiless wrong-method 405 a problem body too
  (no `Allow` header — Ktor doesn't surface the allowed-method set; test with the default client,
  the conformance plugin would rightly flag the out-of-spec operation). The SPA fallback
  (`plugins/Routing.kt`, only when `web.staticDir` is set) never answers under `/api` (or `/api`
  itself): an interceptor on its route node throws `NotFoundException`, so an unknown API path is
  the standard 404 problem body, never index.html (a wrong method on a declared `/api` path is then a 404 too, not
  405 — the 405 handler answers only when no `staticDir` is served) (`ServerTest` covers it WITH a `staticDir`,
  through the default client — the conformance plugin would flag the undeclared path). A pre-routing intercept in
  `configureErrorHandling` additionally 400s any `/api/` path with a negative-integer segment
  (kotlinx decodes `UInt` via `toInt().toUInt()`, so `/flow-users/-1` would WRAP to 4294967295 and flow
  into the normal lookup instead of failing as the spec's `minimum: 0` promises). The JWT
  `challenge` in `plugins/Security.kt` also calls `respondProblem` (it runs outside
  `StatusPages`). Test HTTP clients must register the `application/problem+json` content type
  (`json(contentType = ContentType.parse("application/problem+json"))`) to decode error bodies
  with `body<ProblemDetail>()` — the shared test-client defaults do.
- **Tests**: `GuardsTest` covers the guard matrix, `AnonymousAccessTest` sweeps the 401 surface
  FROM THE SPEC (plus the forged-secret and jti-less token cases), `FlowUserRoutesTest` the management
  CRUD + protections (with `TestUsers.withSoloAdmins` isolating the last-admin 409s in the shared
  container), `PasswordChangeTest` the self-vs-admin rules, `AuditTest` the denial and mutation
  events. The shared `TestUsers.seed` helper defaults to `role = FlowUserRole.ADMIN` so privileged
  fixtures are terse; pass `role = FlowUserRole.USER` when you need a non-privileged caller.

### Not yet ported from Lettuce

- **The HR read-only auditor role** (audited `hr.read`/`hr.list` cross-user reads) — with it,
  Lettuce's rule that every HR-privileged read is audit-logged.
- **The management-chain rule** (`teams/ManagementChain.kt` — transitive manager rights) —
  **deliberately NOT ported**: Flow's teams are flat (membership plus ONE optional direct manager since V23, no
  chain, no succession history). Port only if a hierarchy of teams ever becomes a requirement.
