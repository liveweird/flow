# E2E (Playwright, blackbox)

Browser end-to-end tests that treat the app as a **blackbox**: they drive a real Chromium against
the whole stack (SPA + server + Flyway + Postgres) served single-origin at `http://localhost:8084`
by `docker compose`. This package is fully isolated from `web/` — it imports none of the app source
and only speaks HTTP/DOM.

## Run

```bash
cd e2e
npm install
npm run install:browsers      # one-time: download Chromium
npm test                      # reuses or starts the stack, runs specs, leaves the stack intact
npm run test:sso              # disposable isolated stack + stub OIDC provider; tears itself down
```

- `global-setup.ts` starts `docker compose up -d --build` and waits for `:8084` — **unless a stack
  is already running there**, which it reuses (fast local iteration: keep `docker compose up` or a
  local `WEB_STATIC_DIR=… ./gradlew :server:run` going and just run `npm test`).
  The nightly `e2e.yml` builds the image and starts the stack in their own workflow steps first (so the
  time is attributable per step, `.claude/docs/build-times.md`), and setup then just reuses it.
  A stack the setup starts itself gets `INGEST_DERIVE_QUIET_SECONDS=1`, `INGEST_SCHEDULER_TICK_SECONDS=5` and `INGEST_SCOPE_RULES=off` (the nightly
  sets all three in `e2e.yml`; start a stack by hand the same way): every configuration edit's DERIVE otherwise waits out the 45 s debounce
  before the specs can see it, and every queued job waits up to 15 s for the worker's next claim tick. `INGEST_SCOPE_RULES=off` switches off the
  data-source scope rules (one Jira site across the active sources, no project key in two of them: a `409` otherwise — `.claude/docs/ingestion.md`
  "Data sources"), because the specs create sources on their own sites with overlapping keys; it is e2e-only, the server REFUSES `off` outside
  development mode, and a stack running with the default `enforced` makes those specs fail with that `409`.
  The compose file also points the app at the bundled `gitlab-stub` (`GITLAB_STUB_BASE_URL`, default `http://gitlab-stub:8080`, no workflow change
  needed: `docker compose up -d --wait` starts every service): with `GITLAB_ALLOWED_HOSTS` blank that enables the GitLab data-source kind and makes the stub's
  exact origin the only accepted base URL, which is what `data-sources.spec.ts` types. A stack started by hand must not blank the variable.
  Setup never tears down services or volumes, including after a failed start or test run. Tests
  clean up only the records they own; existing demo data stays intact. The one `global-teardown.ts`
  deletes only the shared read-only fixture's two API rows (below), tolerating a row that is already gone.
- `test:sso` is separate from the ordinary suite. It refuses occupied ports and an existing `flow-sso`
  project, starts `docker-compose.yaml` with `e2e/compose.sso.yaml` on dedicated host ports and a
  dedicated Compose volume, runs only `sso.spec.ts`, and removes that project and volume in `finally`.
  It never starts, reconfigures, or removes the normal `flow` project.
- Docker is needed only when starting the default stack. `E2E_BASE_URL` can target an already
  running stack; an unavailable custom URL fails without starting the default Compose project.
  (8084 — see `docker-compose.yaml`.)
- `E2E_MAILPIT_URL` (default `http://localhost:8028`, the compose stack's Mailpit) is the catcher the two email specs
  (`mfa.spec.ts`, `password-reset.spec.ts`) read; point it at the Mailpit of the same stack as `E2E_BASE_URL` when that one is
  not the default (an isolated compose project has its own Mailpit port). Reading another stack's catcher makes those two specs fail (or skip).

Docker-free gates ride every spec change — run them before merging, like the web
package's lint/knip:

```bash
npm run typecheck             # tsc --noEmit — Playwright only TRANSPILES TS, it never checks it
npm run check:scenarios       # spec ↔ scenario parity: files exist, test() titles == headings
npm run test:setup            # stack reuse/start/failure paths preserve services and data
```

`check:scenarios` enforces the same-commit rule below mechanically (both directions, orphan
files included); `accessibility.spec.ts` and `accessibility-data.spec.ts` are its registered skips — the parameterized-title
carve-out in [`scenarios/README.md`](scenarios/README.md).

## Parallel execution

The suite runs on **4 workers by default** (`E2E_WORKERS` overrides; the `e2e.yml` `workflow_dispatch` form has a `workers` input for A/B runs; `E2E_WORKERS=1` restores
fully-serial behavior). The serial unit is the **spec file** (`fullyParallel: false` — a file's
tests may be order-dependent); different files run concurrently. The one exception is `accessibility-data.spec.ts`, whose
describe is `parallel` (47 independent scans of the read-only fixture, dealt to the workers in four groups). That is only sound because
**every spec file owns its server-side state exclusively** — the standing rulebook, inherited
from Lettuce, that any new or edited spec must satisfy:

- Each spec's scenario file declares its **Owns** line (exclusive server-side state; "nothing —
  read-only" when applicable). Today: `auth`, `changelog` and `shell` (device-local
  localStorage only) are read-only; `accessibility` owns one API-seeded fixture team
  (`e2e-axe-team-*`); `accessibility-data` owns nothing — it reads the shared fixture (below); `flow-users` owns its
  throwaway accounts; `teams` owns its throwaway teams (unique `e2e-team-*` names) and users; `service-tokens` owns its unique `e2e-token-*` service-token rows (a token is revoked, never deleted: the registry has no DELETE; the test revokes its own, by id, in a `finally`); `i18n` owns its throwaway user (and ONLY that user's
  language — **seeded accounts must stay English**: every login applies the stored language to
  that session's UI, so a Polish seed admin would flip parallel specs mid-run); `password-reset`
  owns its throwaway account (its reset requests use unique per-run emails against the
  in-memory per-email throttle, and both tests together stay under the per-IP 5/min request
  bucket and the 10/min confirm bucket); `mfa` owns its throwaway accounts and toggles ONLY their MFA flags (the seed admin's
  MFA flag is never touched — enabling it would make every spec's login demand a code);
  `list-mutation-refresh` owns its own uniquely named users/teams, created and deleted through
  the real API — all deleted by their own spec; `data-sources` owns its own uniquely named
  connection (`e2e-jira-*`) and a throwaway user — the synced connection's `raw.*`/`norm.*` rows
  are left in place (purged only after the grace period, see its scenario file), a deliberate
  exception to "each spec cleans up its own state" that costs no cross-spec interference since no
  other spec reads Jira raw/normalized rows; `metrics-config` owns its own uniquely named
  connection in its second test (`e2e-metrics-ds-*`; its third and fourth tests read the shared fixture's synced connection),
  teams (`e2e-metrics-team-*`) and a throwaway user, PLUS the GLOBAL `metrics.settings` singleton
  — captured through the API before its edits and restored through the API afterwards, the one
  spec in the suite that touches shared non-append-only state, since no other spec reads or
  writes it; `reports` owns its own synced Jira-stub connection (`e2e-reports-ds-*`), team
  (`e2e-reports-team-*`, the stub's FLO board mapped to it, one stub Jira person on its roster) and
  throwaway regular user, all created and deleted through the API (the roster membership before the
  team: a person belongs to one team at a time, globally, and a deleted team keeps its rows) — and
  every report it reads is narrowed to ITS team or, unit-level, to ITS connection (`connectionId` in
  the URL), since an unnarrowed UNIT-level report would also count the other specs' synced
  connections; `reports-drill`, `reports-compare` and `reports-person-trend` read the shared fixture (below) and own only their throwaway regular user (created and deleted through the API; `reports-compare`'s and `reports-person-trend`'s team-picker tests also make and remove one `e2e-compare-team-*` / `e2e-trend-team-*` with a stub person on its roster, and `reports-person-trend`'s team-reference test one `e2e-trend-ref-team-*` with five stub people outside `STUB_MEMBER_CANDIDATES`);
  `reports-drill` narrows every report it opens to the fixture's team and connection;
  `public-holidays` owns its own synced Jira-stub connection (`e2e-holidays-ds-*`), team
  (`e2e-holidays-team-*`, one stub person on its roster) and throwaway user, plus ONE `E2E Holiday-*` row of the GLOBAL
  public-holiday dictionary at a time (added and deleted inside its one test, swept by name), on a non-golden sprint so the
  concurrent `capacity` spec's golden window is untouched; `code-identities` owns its own synced GitLab-stub connection (`e2e-identities-*`) and the identity decisions of the stub host `gitlab-stub:8080` (`public.code_identity_links`, keyed by host, so they outlive the connection) - written only by it and `reports-code-activity` (which holds the same lock, so never together), each clearing them at its start and its end - and reads the shared fixture's Jira people through `sharedFixtureReady` without mutating it. It holds the `data-sources` lock (`REPORTS_EXCLUSIVE_LOCKS.dataSources`): that spec's GitLab test creates a source on the same stub host with the same groups, which the server refuses with a 409 while the other is active, so the two never run together (and `reports`, which holds every lock, never runs beside it); a GitLab connection changes no derive input, so the lock is for the overlap, not for `reports`. It sweeps leftover `e2e-identities-*`, `e2e-gitlab-*` and `e2e-code-*` sources at its start (`sweepLeftoverGitLabSources`, shared with `reports-code-activity`), so a crashed run cannot break the next. `reports-code-activity` owns its own synced GitLab-stub source (`e2e-code-*`), confirms the proposals over the API, a throwaway team (`e2e-code-team-*`) with ONE linked stub person on its roster (the first of Sample User 9, 3, 5, 13, 4, 1 whose membership does not answer `409`) and a throwaway regular reader, and removes all of it (membership, team, reader, decisions, source) at its end.
- **The shared read-only fixture.** ONE synced Jira-stub connection (`e2e-shared-ds-*`) and the team its FLO board is mapped to
  (`e2e-shared-team-*`, no roster) serve `accessibility-data`, `reports-drill`, `reports-compare` and `reports-person-trend` (and `metrics-config`'s third and fourth
  tests, which need only its synced data), so the suite runs one stub SYNC less per consumer. `global-setup.ts` sweeps stale `e2e-shared-*`
  rows (older than an hour), creates the connection and team, enqueues the SYNC without waiting and exports `E2E_SHARED_*` to the workers
  (Playwright forks them after setup with the runner's `process.env`); the first consumer to reach `sharedFixtureReady` (`helpers.ts`)
  completes the preparation — wait for the SYNC by job id, map the FLO board only while unmapped, wait for the golden sprint's DERIVE,
  pause the connection — and the rest find it done, so it is idempotent and safe across the parallel workers (`reports` calls it too,
  reading nothing from the fixture: it must be paused before `reports`' team has a roster person, see "Dispatch order and locks"). `global-teardown.ts` deletes
  it. A consumer **never mutates** the connection, its configuration or the team (no membership, manager, board or settings edit) and
  reads it narrowed by `connectionId`/`teamId` in the URL; a spec that must change them keeps its own connection (`reports` puts a roster
  member on its team, so it stays on its own). Two runs against ONE stack at once are not supported (setup's sweep
  spares only the last hour; a run aborted before a consumer paused the connection leaves it ENABLED — an hourly stub re-sync that joins
  DERIVE fan-outs — until that sweep). Every run creates it, a single-spec run too, and a setup failure fails the run up front rather than
  three consumers later.
- **Dispatch order and locks** (`playwright.config.ts`, `.claude/docs/build-times.md` WHY 37). The runner queues test groups in
  project order and, inside a project, in file-name order, so the config lists three projects over the same browser: `first`
  (`accessibility`, the longest file that needs no data, `reports`, the longest chain: its own sync, then 32 tests, and `code-identities` and `reports-code-activity`, which each own a GitLab sync), `chromium`
  (everything else) and `last` (`accessibility-data`, which needs the shared fixture and is long ready by then). The projects are
  not isolation boundaries and no test depends on their names; a new long spec that owns a sync goes into `first` (`code-identities` and `reports-code-activity` do). Because the
  order is no longer alphabetical, **`reports` is kept apart from every other spec that has a LIVE synced connection or changes a
  global derive input** by Playwright locks (`test.describe.configure({ lock })`, `REPORTS_EXCLUSIVE_LOCKS` in `helpers.ts`) instead
  of by running at another time: `reports` reads team-level figures (a team's tasks are credited by its roster across every connection
  derived since) and drills them against the figure it just read, so another spec's DERIVE finishing mid-test, a holiday or a
  settings edit fails it ("the data changed since the chart was drawn" - it did, twice in nine runs, before the locks). `capacity`,
  `data-sources`, `public-holidays` and `metrics-config` each hold one lock, `reports` holds all four (the four stay free to overlap each
  other), and so does `reports-code-activity`: its Tasks and code test resolves a key across every active Jira source, so a second synced stub source beside it makes every key ambiguous. A new spec that keeps a live synced connection, or edits the holiday dictionary or `metrics.settings`, takes the same
  treatment. Beside it, `reports`' `beforeAll` runs the shared fixture's preparation (`sharedFixtureReady`, a no-op once done) before it
  puts its roster person on its team, so the shared connection is paused before that credit exists.
- **The Teams registry is shared, append-only state.** Several specs create teams concurrently
  (`teams`, `accessibility`, `list-mutation-refresh`), so a spec only ever appends and removes its
  OWN uniquely named `e2e-*` rows, never edits or deletes another's or a shared seed — and every
  list assertion is anchored on a name filter, never on an unfiltered total or row count
  (Toadie's dictionary and registry rulebook, applied verbatim).
- Seeded accounts are never mutated. The seed admin (`admin@flow.local`) is a shared
  read-mostly actor: specs sign in as it but must not change its password, roles, or state — a
  future spec that needs a mutated account creates a throwaway.
- E2e-created entities carry a sweepable marker — every e2e-created entity's name and
  every e2e-created user's email contains `e2e`, and nothing that must SURVIVE runs is ever
  named that way. Each spec deletes its own state, so the rule is currently satisfied by
  self-cleanup; port Lettuce's `sweep-residue` global-setup pass if aborted runs start leaving
  residue that self-cleanup misses.
- Artifacts must be unique-named and list asserts filter- or sort-anchored — never bare page-1
  assumptions. A future spec minting globally-visible state (banners, org-wide notifications)
  runs in its own dependent project phase, not in the parallel pool.

## What's covered

**Each spec's full design lives in its scenario file under [`scenarios/`](scenarios/README.md)** —
versioned natural-language test-design artifacts (actors, owned state, numbered steps, expected
outcomes). **A new or behaviorally changed test lands with its scenario file and its line below in
the same commit** — this list is the coverage map, the scenario file is the design.

- [`accessibility.spec.ts`](scenarios/accessibility.md) — axe WCAG A/AA smoke: login + the
  authenticated list/form pages (`/`, `/teams`, `/flow-users`, `/flow-users/new`, `/feature-flags`,
  `/data-sources`, `/metrics-settings`, `/service-tokens`, `/capacity` (the pickers' empty state), `/public-holidays`, all twenty-one `/reports/*` routes (the Deep dive without a selection, so its explainer) — each scanned once settled —
  `/change-password`, `/changelog`), the detail pages of an API-seeded fixture team (its team page,
  the admin's own edit-user and user-features pages), `/reset-password` and its confirm page (the form state, from a well-formed link), the not-found page, and a
  registry editor modal scoped to its dialog; the app shell at a mobile width (390x844, the burger present), light and dark; the login screen and the list/form/report pages again in
  the DARK scheme (`colorScheme: "dark"`, which the `auto` default follows); `color-contrast` included
  (the theme's tokens are AA-tested in `web/src/theme.test.ts`).
- [`accessibility-data.spec.ts`](scenarios/accessibility-data.md) — the same axe scan over the shared
  read-only fixture's synced-and-derived (then paused) Jira-stub connection: every report with derived data
  behind it plus the data-source details, data profile, raw issue inspector and metrics-configuration
  pages, in the light and the dark scheme, and the Deep dive with the golden sprint selected (its matrix drawn, and its Burn-up view); a `parallel` describe, dealt to the workers in four groups.
- [`auth.spec.ts`](scenarios/auth.md) — login / logout / invalid credentials / guarded deep link with query and hash;
  explicit sign-out from a non-home protected page returns the next sign-in to Home,
  including while server revocation is delayed.
- [`sso.spec.ts`](scenarios/sso.md) — opt-in Okta sign-in against an in-repository OIDC stub: an
  existing admin-approved account returns to its guarded deep link; unapproved and unknown identities
  receive the same refusal and no Flow session. It runs only through the disposable `test:sso` stack.
- [`shell.spec.ts`](scenarios/shell.md) — the app shell chrome: the icon rail collapses/expands
  the navbar and remembers the choice across reload; the account menu's theme control switches
  the color scheme and persists it.
- [`tutorials.spec.ts`](scenarios/tutorials.md) — read-only guided tutorials launched from the header: the
  two-step current-page guide and visual aids, the four-step shell tour, focus/keyboard exits, the
  permission-filtered library with every sidebar leaf in navigation order, lazy cross-page launch,
  grouped report-child routing with its query preserved, direct library access outside the sidebar,
  narrow-header placement, an English/Polish sample, and axe checks with visible step controls on
  a short dark viewport.
- [`telemetry.spec.ts`](scenarios/telemetry.md) — the ADMIN telemetry panel (Flow's own vital signs, 1.17.0): after the sampler's first sample (awaited through the
  API) the admin opens it from the account menu and reads Memory (the compose app's 768 MB container limit and the share of it), Storage (database and schema
  sizes, the per-data-source estimate) and Sync (a throwaway DISABLED stub data source: "Never", "Disabled"); the open panel and its expanded sections survive a
  reload and close with their own button; a regular user has no menu item and a hand-stored open flag shows nothing; an axe scan of the panel with every section open.
- [`changelog.spec.ts`](scenarios/changelog.md) — the what's-new dot on a fresh device
  leads to the changelog via the version stamp and clears once read (no language switching
  — it runs as the seed admin; see `i18n.spec.ts`).
- [`list-mutation-refresh.spec.ts`](scenarios/list-mutation-refresh.md) — held first
  filter-response for Flow users or Teams cannot restore a deleted row; a held Feature Flags
  response cannot undo a successful toggle.
- [`i18n.spec.ts`](scenarios/i18n.md) — the synced per-user language: a throwaway user
  switches to Polish, the choice survives a reload AND a wiped-device re-login (served from
  the stored value), and the admin's English flips it back; seeded accounts stay English.
- [`mfa.spec.ts`](scenarios/mfa.md) — email MFA + the flags surfaces: the /feature-flags
  row switch and per-user editor round-trip a throwaway user's MFA flag; an MFA-enabled
  account signs in using the fully revealed generated password and the emailed 6-digit code
  via Mailpit (skips itself without it).
- [`password-reset.spec.ts`](scenarios/password-reset.md) — the forgot-password flow:
  neutral confirmation + per-email throttle; the emailed single-use link opened through the
  compose stack's Mailpit keeps the old password until the new one is set, then ends the old
  session and works once (skips itself without Mailpit).
- [`data-sources.spec.ts`](scenarios/data-sources.md) — the v0.2.0 Jira ingestion admin surface:
  create a connection against the Jira stub → test connection → sync it end to end (polling until
  the job succeeds and the raw-store counts show the full 1,201-issue in-scope dataset) → read the
  data profile and the raw issue inspector (a known key, then a malformed one) → delete from the
  list; the same journey for the 1.34.0 GitLab kind against the compose `gitlab-stub` (pick GitLab, the Excluded paths defaults prefilled, base URL `http://gitlab-stub:8080`, two group paths → test connection → sync → the counts read 4 projects, 8 users, 300 commits of which 19 merges, 0 awaiting file details, 60 merge requests of which 34 merged, 698 MR events, 0 awaiting details, 1 without size statistics, 0 deleted, 0 with unreadable details → the data profile reads 4 live projects, 281 commits (19 merges), 34 merged merge requests, 76 review requests, 8 GitLab users and 1 unmatched commit email → Reconcile now succeeds and changes none of them; the inspector and metrics configuration are absent, the profile and Reprocess present); the editor refuses a backfill date before the history horizon (the floor, A48) with nothing sent; a regular user sees no Data sources nav link and is bounced from the URL.
- [`code-identities.spec.ts`](scenarios/code-identities.md) — the 1.38.0 identity mapping: a synced GitLab stub source's identities page proposes 6 Jira people and 1 bot → Confirm all links 6 and marks 1 → the service account is ignored, the unmatched commit author is linked by hand to a Jira person and that decision is removed; every decision is cleared again (the spec owns the stub host's links).
- [`metrics-config.spec.ts`](scenarios/metrics-config.md) — the v0.3.0 metrics CONFIGURATION
  surfaces (the reports are `reports.spec.ts`): the global Metrics settings form (a save of the aging window and the epic estimate gap tolerance
  persists, an all-weekend-days value is refused inline) restored to its pre-test values through
  the API; a six-month history horizon set in that form (Throughput says since when, its longest preset starts on the cutoff and the custom range picker offers no earlier day); a synced Jira-stub connection's per-connection Metrics configuration (preselected
  stages, a per-domain stage override saved with the rest and still there after a reload, a board → team mapping, a second board mapped to the same team marked `409`); D1's
  dated Jira-user team membership on a throwaway team, its person picker reading the shared fixture's synced connection (an overlapping second membership refused
  inline) and a regular user's read-only view of it, with no Metrics settings nav access; and seeding a throwaway team's Jira
  roster from the stub's Atlassian Team field, also over the shared fixture's synced data (pick the Payments team in the "Seed from Jira Team field" dialog, tick one assignee,
  apply — the roster shows them as a current member from their earliest issue's day; the seeded row is removed before the team).
- [`reports.spec.ts`](scenarios/reports.md) — the v0.3.0 reports, read by a NON-ADMIN user (D12)
  over an API-seeded, synced-and-derived Jira-stub connection with the FLO board mapped to a
  throwaway team (`helpers.ts`'s `syncStubDataSourceViaApi`/`configureMetricsViaApi`/
  `awaitDerivedSprint`/`awaitDerivedTeamCost`, plus one API-seeded stub person on the team's roster,
  removed before the team): the golden FLO sprint's figures in Commitments (a team is always selected; its table has the Capacity and Load columns; the old `/reports/velocity` address redirects to it with its filters; its by-epic section's table — one row per epic segment of the sprint — adds up to the sprint's own initial and final figures, and the biggest segment's **Initial (items)** figure opens a drawer whose summary is exactly that row's items and man-days, Escape closing it with focus back on the figure), Throughput (a team is always selected; its by-epic section, sprint view only, adds up to the sprint's delivered figures and drills its biggest segment the same way; its **Actual cost (MD)** beside Delivered -- the sprint's figure and the costliest week's open a drawer "Actual cost · …" whose summary is exactly that figure and whose listed tasks add up to it; regrouped by
  month — URL and table follow; switched to the cumulative view — URL param, running-total columns incl. the cumulative cost, dropped on the next tab) and Sprint consistency (a team is always selected and there is no Member control; sliced by Activity type = Bug the figures change, the live-figures note shows and there is no drift badge, and clearing it brings the golden figures back); Cycle time (a required team with no "All teams", plus its Epics card over a
  year-long window, kept without an owner table at team level, and a one-person pick: the URL account and the one-row Totals per person; its histograms' long-tail control — 5% default, 25%, 0, and back, with the URL param and the open "≥ X" row) and Task estimation accuracy
  (a required team with no "All teams", a one-person pick with the one-row Totals per person; each view shows its median/mean/items strip with no p90/p95 and an Accuracy measures table, or the minimum-sample notice, with its accounting) and Task estimates (the Estimation group's last tab: the "Estimate at done" and "Estimate at start" histograms in fixed 0.5-MD bars, each with its full percentile strip or the minimum-sample notice and its own accounting, the long-tail control with its "> X" open row, a required team with no "All teams", a one-person pick with the one-row Totals per person); Epic estimation
  accuracy (a required team with no "All teams" and no Member control; the empty window, both views — each a median/mean/items strip with no p90/p95 and an Accuracy measures table, or the minimum-sample notice — the golden epic's ratio against its OWN estimate, then
  the domain), Estimate adjustments (a required team with no "All teams", tasks and epics blocks with their "Not charted: N unchanged" line, the activity-type filter,
  a one-person pick: the URL account and the one-row Totals per person), Reported time beside flow efficiency (reached through the Estimation tab with the spec's own team; domain and
  domain-view controls, no "All teams" on the required team, a one-person pick: the URL account, the "1. <name>" histogram column — or the min-sample note when the stub sample is too small — and the one-row Totals per person) and the Estimated backlog (a team's tiles and trend, a Team control that cannot be cleared — never the whole unit —,
  a domain's empty pace, a team replacing the domain; no Member control and a pasted member dropped from the URL; the staleness slider — No limit, then 7 days, items plus hidden equal the unlimited count). Batch 2 (M5): the
  last three sprints and the team → member drill on Commitments; WIP by stage/status (URL and table
  follow; a required team with no "All teams" — WIP is read for one team or one domain) and one person's WIP inside the team (the URL account, a USER-level answer with a non-empty series and a one-entry `byUser`, no per-person view for one person), Aging WIP (its thresholds and open-work table) with its aging chart (the card, the "Workflow position" and "Age (working days)" axes, the
  seeded team's board columns on the x axis and one dot per task, a link with no team is given one and the Team control cannot be cleared; the page-level Tasks | Epics switch narrows the table to the chosen kind and puts `kind=epics` in the URL) and Blocked time; Epic progress drilled FLO domain → the golden epic
  (`golden.epic`'s budget and dates, the daily table) and the FLO domain's period view (opens on "This period" with no `basis` in the URL, the weekly SPI/CPI trend chart and its
  table, then "Since start" in the URL); Data quality (read for the seeded team: each tile equals its card, "Authors without a team" lists none for a team, a
  regular user gets no admin config link); Costs (read for the seeded team: the tiles, the activity-type and work-category breakdowns' tables add up to the total and a figure opens the tasks behind its slice, and the old `/reports/cost-matrix` address lands on `/reports/costs` with its query; and, for the golden sprint, its **sprint widgets** -- the by-epic table's segments add up to the sprint's actual cost, the capacity table (with its Capacity columns) is visible to the regular user, and the sprint's figure and the first segment's figure each open a drawer whose summary is exactly that figure, Escape returning focus; and the **work-category widgets** -- with no targets the card says so and links to the team's targets page, the weekly cumulative-share table ends on 100% of the period's man-days, and once an administrator targets 100 % on the uncategorized time the targets table reads target 100, the grand total, 100% and a difference of 0.0); the Home
  overview of the picked teams (the flows pin Home to the seeded team through its remembered pick; the seven sections of one request, the seeded team in each chart's visually hidden table and in the visible quality table, section and team
  links landing on their reports with the window in the URL; the tables' `:focus-within` reveal, one Tab stop per table and the trend
  arrows inside their charts in a real browser; and the team picker: a pick of only the seeded team replaces the default, survives a reload, and "Back to my default teams" restores the default); and an axe
  scan of the populated WIP, Epic progress, Costs, Home (also with a table revealed) and Data quality pages; and the Deep dive (report 17): pick the golden
  sprint's domain and sprint (the options carry their dates, the connection follows from the pick; Show folds the Selection to a one-line summary and an **Edit selection** toggle), read the matrix's plan, approximate EV and cost layers, drill an epic into its tasks and a month into weeks (focus on the first
  week), open a cell's tooltip by keyboard focus, switch a layer off, the Burn-up tab (URL, chart legend, the daily table's figures) and back, then, after Edit selection, an epic's planned window in Epics mode — with the computed
  styles the unit tests cannot see (scroll margins, halos, the tooltip's height cap). Period-bound reads use a fixed window around the
  stub's reference date and narrow to the spec's own connection through the URL. Every report's filter bar is collapsible
  (folded by default; scenarios unfold it with `openFilters`), and one scenario folds and unfolds it: the toggle's
  `aria-expanded` and active-filter badge (on Commitments the period counts, the always-present team does not), the choice remembered per report across a reload. Another scenario covers the per-screen filter memory (client-side): a period and a person set on Commitments come back, with the very same URL, when the user returns through the nav (Home, then Delivery); a link that carries filters is taken as written and does not replace the memory. Another prints Cycle time and jumps back to the top: the print button calls the (stubbed) browser print, print media hides the chrome and the filter controls and shows the report's own header (name, filter, generation time), and the floating **Back to top** button appears once the page is scrolled, returns to the top and focuses the heading.
- [`reports-compare.spec.ts`](scenarios/reports-compare.md) — Compare people (report 18), read by a NON-ADMIN user over the shared read-only
  fixture's synced Jira-stub connection (`e2e-shared-ds-*`, team `e2e-shared-team-*`): the two stub people with the most finished tasks are compared by deep link —
  both in the URL, a column each, the better figure's cell tinted teal (never red) with a check and its words, the Difference column a plain absolute gap, the cycle-time histogram drawing both with a legend; a figure
  opens the drawer whose line equals the cell, Escape closes it with focus back on the figure. The bare page is the pickers' empty state (also swept by `accessibility.spec.ts`). Another test picks person A through a team: it makes its own throwaway team with one stub person on the roster (the shared team has none and is never mutated), chooses it as Team (A), sees exactly that member listed, picks them (the URL gets the `accountId`, never a team) and finds the team still chosen after a reload.
- [`reports-code-activity.spec.ts`](scenarios/reports-code-activity.md) — Code activity (report 21, 1.40.0 page, 1.41.0 drill) and, in a second test, Tasks and code (report 22, 1.48.0 page, 1.49.0 drill), read by a NON-ADMIN user over a GitLab-stub source the spec syncs itself (`e2e-code-*`, proposals confirmed over the API, the stub host's decisions cleared at its start and its end) and a throwaway team (`e2e-code-team-*`) with one linked stub person on its roster: by deep link on a window that covers the stub's commits the page shows the heading and its four level-3 cards (Merge request flow, Merged per week, Open merge requests now, Activity by member) plus the five distributions; the Merged tile equals the API's merged count, the weekly bars' table equals the API's weeks, the member's row equals the API's commits and merged count in a table with no sort button in it (no ranking), its Commits figure opens the drill drawer listing as many items as the API's drill reports, each key a GitLab link to the stub host (new tab, `noopener noreferrer`) and focus returns to the figure on Escape, the "Still to attribute" note carries the API's unlinked-identity count and no admin link (a regular user), an axe scan is clean, and the Team control's last choice, **Unassigned**, reads `teamId=0` (the stub's unmatched author is an undecided identity: a row named as GitLab names it, commits equal to the API's `teamId=0` answer, its name not a link; the "Merged" tile equals that answer's merged count; no Member control) and survives a reload (the address keeps `teamId=0`) with a clean axe scan, then Home with only the spec's team picked (1.44.0) shows the "Code" card whose row equals the overview API's counts (merged, open now, merged without review; oracle-based only, the moving 90-day window never meets the stub's fixed dates), its title links Code activity for the team and the window, and, when the API's merged count is above zero, the Merged figure opens the merge requests with GitLab links. Everything it made is removed. The second test syncs its own GitLab-stub source (no identity decisions, no team) and reads Tasks and code (`/reports/task-code`) by deep link for the Jira fixture's domain with the most done tasks that have a merged merge request (picked from `GET /reports/task-code` per domain over the stub's whole history, a tie going to the one with more done tasks), after reaching it by pressing the Tasks and code tab on Code activity (the team and period kept): the heading, the three level-3 cards and the Code group's two tabs (Tasks and code selected) are there, the Done, With a merged merge request, Without a merged merge request, Named by a commit only (1.56.0, a part of the without count) and Merged after done tiles equal the API's counts (the direction of the two time figures said in words), each distribution's histogram table adds up to the API's `n` or is withheld with its note, the source's "last synced" line and the gray note of the tasks the link cannot use (only the API's non-zero counts) are told, and an axe scan is clean; then (1.56.0) the Named by a commit only count, a button only when the API's count is above zero, opens the drill drawer "Tasks named by a commit only" listing as many tasks as the API's `TASKS_COMMITS_ONLY` total, each task's commits GitLab links to the source's `/-/commit/` pages, and focus returns to it on Escape; then (1.49.0) the With a merged merge request count, a button only when the API's count is above zero, opens the drill drawer "Tasks with a merged merge request" listing as many tasks as the API's `GET /reports/task-code/items` total (at most 500), each task's merge requests GitLab links to the source's base URL (`/-/merge_requests/`, new tab, `noopener noreferrer`), and focus returns to the count on Escape; the reader and the source are removed.
- [`reports-person-trend.spec.ts`](scenarios/reports-person-trend.md) — Person trend (report 20), read by a NON-ADMIN user over the shared read-only fixture's synced Jira-stub
  connection (`e2e-shared-ds-*`, team `e2e-shared-team-*`): the stub person with the most finished tasks is followed by deep link — the bare page is the picker's empty state on a year written into the URL
  (also swept by `accessibility.spec.ts`); the person page has a card per figure (seventeen with the work mix) each with its cue line, "Delivered (items)" is drawn and its table ("Show the numbers") equals the
  API's answer window by window (the figure, the sample and the coverage in words), and an axe scan is clean. Another test opens the items behind a point: the latest window's "Delivered (items)" figure in that table is a button, Enter opens the drawer "Delivered (items) · <window start> – <window end>" headed by the row and the 90-day window, whose line equals the figure, Escape closes it with focus back on the figure, and a click on the chart's own dot of that window opens the same drawer. A third test picks the person through a team: it makes its own throwaway team with one stub person on the roster,
  chooses it, sees exactly that member listed, picks them (the URL gets the `accountId`, never a team), finds the team, the person and the year after a reload and clears the person back to the empty state. A fourth test reads a person on a throwaway team (the followed person and four peers, stub accounts outside `STUB_MEMBER_CANDIDATES` so no other spec's roster is starved, `e2e-trend-ref-team-*`, removed afterwards) against the team median: the page explains the dotted gray line (when the API has a median), the "Delivered (items)" legend names "Team median" exactly when the API has a median value, and the table's Team and team-median columns equal the API window by window ("— (n)" for too few peers).
- [`reports-drill.spec.ts`](scenarios/reports-drill.md) — the drill from a bar to the items behind it, read by a NON-ADMIN user over the shared
  read-only fixture's synced Jira-stub connection (`e2e-shared-ds-*`) with the FLO board mapped to its team (`e2e-shared-team-*`): on Throughput a week's
  **Delivered** figure, a link-styled button (the keyboard route), opens a drawer whose server-recomputed summary line equals the table row, whose listed tasks and figures add up to it
  (a clean axe scan with the dialog open); the X, the browser's Back and Escape close it with focus back on the figure, the URL losing `drill`;
  a double-click on the same week's bar opens it again and closing returns focus to the chart's card. On Commitments the golden sprint's Initial and Final
  figures (buttons) list exactly `golden.sprint`'s committed (the very issue keys, each a `target="_blank"` link to `https://flow-e2e.atlassian.net/browse/<KEY>`, asserted and never followed) and final items, a double-click on its first bar opens the committed list, and
  Home (its own scenario) drives the focus-revealed tables' figures with `focus()` + Enter: the **Final** figure lists the team's last sprint with a summary equal to the row's Final MD, the median **cycle time**'s Items figure opens a Home-only list (`TASK_CYCLE`) whose count equals the table, and a week's figure opens the Throughput list for it (the two window-bound drills are reported as skipped when the stub's work has slid out of the trailing 90 days; a PRED point's double-click is not driven — the stub has no item within a share). On Sprint consistency a double-click on the stacked
  partition's carried-over segment lists exactly `golden.sprint`'s carried-over issue keys, the sprint row's figure buttons (the keyboard route, one per bucket that has items: the golden sprint removed nothing, so Removed is plain text) include
  Final, which lists the Final scope (committed + added, the one bucket no chart draws), and the Activity type = Bug slice's biggest bucket lists as many items as its live table cell
  with the page's live-figures note as the drawer caption. On Cycle time a working-days range's count, a button (keyboard),
  or a double-click on its bar opens a drawer whose summary line equals the histogram row's item count and whose listed tasks lie inside the range. On Task accuracy (at start), Task estimates (the estimate at done, in fixed 0.5-MD bars named by their upper bound; the figure is the estimate in MD) and Blocked time (blocked working days) the busiest range's count button does the same reconciliation (a bar over 500 items lists the 500 largest and says so), with a clean axe scan and focus back on the count. On Estimate adjustments the stub team's change histogram is withheld (too few adjusted tasks), and the scenario pins that no drill is offered there.
- [`capacity.spec.ts`](scenarios/capacity.md) — the Administration > Capacity page (A32), over its own API-seeded, synced Jira-stub
  connection (`e2e-capacity-ds-*`, not paused: a calendar save must re-derive it) with the FLO board mapped to a throwaway team (`e2e-capacity-team-*`)
  and one stub person on its roster: the admin picks the team and the golden sprint, saves a team default, reads the computed day/person
  defaults (the window's first day locked off and named by the earlier sprint that holds it, A42), turns a day off, sets a half cell and a 0.8 coefficient, sees the live total equal the hand-computed figure, saves, reloads
  (every edit kept, a clean axe scan of the grid), and Commitments then shows exactly that figure as the sprint's capacity with no "default"
  badge once the connection re-derives; a regular user only reads (every control disabled, no coefficient column), the admin assigns a
  throwaway user as the team's manager through the Teams editor, and the manager edits the team default and a cell, kept across a reload.
- [`public-holidays.spec.ts`](scenarios/public-holidays.md) — the Administration > Public holidays dictionary (Polish statutory holidays 2017-2030 are seeded),
  over its own API-seeded, synced Jira-stub connection (`e2e-holidays-ds-*`) with the FLO board mapped to a throwaway team (`e2e-holidays-team-*`) and one
  stub person on its roster: the admin adds an `E2E Holiday-*` on a weekday of a non-golden sprint's calendar window (a duplicate date is refused inline),
  the Capacity grid then shows that day's column locked off, named and one working day lower, deleting the holiday behind its confirmation frees the day
  again (the dictionary is global: stranded `E2E Holiday*` rows are swept by name); a regular user finds the page in the sidebar, reads the seeded year
  and has no add strip and no delete (a clean axe scan).
- [`service-tokens.spec.ts`](scenarios/service-tokens.md) — the Administration > Service tokens registry: the admin creates a token (a unique `e2e-token-*` name, no expiry), the
  one-time reveal panel shows a `flow_int_` value (asserted as a boolean, never by value), another application reads `GET /api/v1/integration/me` and `/integration/teams` with it
  (`200`), the admin revokes it behind its confirmation (the row reads Revoked with no action) and the same call answers `401` `application/problem+json`; tokens are never deleted,
  so the test revokes its own token by id in a `finally`, never a sweep of `e2e-token-*` rows.
- [`teams.spec.ts`](scenarios/teams.md) — the flat-teams registry: create through the modal →
  rename → assign a throwaway user as the team's manager (the Manager picker; the
  details page reads "Manager: …") → delete from the list;
  a regular user's read-only list and team page (no New team, no row menu but the Work-category targets link, no Edit button); an admin opens a throwaway team's
  work-category targets from its row menu, sees an under-100 % total block Save, saves the "No category" row at 100 and finds it after a reload.
- [`flow-users.spec.ts`](scenarios/flow-users.md) — the account lifecycle: create via the one-time
  password reveal → the new user's limited view + self password change (which signs the device out with its
  notice) → promotion → deletion → the dead login; own-row protections on the admin's row; a second scenario
  where an admin's demotion (roles refresh, still signed in) and deletion (signed out with the notice) reach a
  signed-in user on their next request.

Specs log in with the seeded admin (`admin@flow.local`, password `changeme`), and use unique
content where they create any — so they don't depend on a clean database or absolute counts.

### Logging in

`createUserViaUi()` waits for the one-time password reveal to render before reading the
password. A click on Show password alone is not evidence that the mask has been replaced.
Every journey that creates a user through this shared helper inherits that synchronization.

`helpers.login()` signs in **without the form** (build-times.md WHY 37): the real `POST /api/v1/login` through the page's request context, the
session written to `localStorage` under the `flow.auth.*` keys the SPA itself persists (`storeSession` in `web/src/api/session.ts`), then one
load of `/` — the tokens, the revocation blocklist and any per-request credential check are the server's own, nothing is forged or reused
across tests (`signOut` revokes the pair, so a session is minted per call). It takes the seed admin by default or any account's credentials
(a throwaway regular user reads the app as one), and falls back to the real form when the login is refused, answers a challenge (MFA) or the
shell does not accept the session. `helpers.loginViaForm()` is the real form (clearing any leftover `flow.auth.*` localStorage session
first — while one exists, `RedirectIfAuthed` bounces `/login` away and the form never renders): use it where the credential, the form or
the language riding the login response IS the subject — `flow-users` (the first sign-in with the revealed password), `password-reset` (the
new password), `i18n` (the Polish throwaway and the English admin after it), `auth` and `mfa` (which drive the form inline). Development
stacks lift the per-IP login bucket (`security.rateLimit.loginPerMinute`, 1000/min in development vs 10/min in production), so neither
path is throttled.

## Deliberately not covered

- **Login lockout (429)** — five failed logins would lock the seed admin for 15 minutes in the
  shared database and poison the rest of the run. Covered by `LoginThrottleTest` /
  `LoginLockoutTest` (server).
- **Token refresh / expiry (clock-driven)** — real expiry needs clock control; covered by server
  tests (`RefreshTest`) and the `web/src/api/api.test.ts` unit tests. (Lettuce additionally
  covers the browser-side refresh behavior via `page.route` fault injection — port
  `error-handling.spec.ts` when the SPA grows surfaces worth failing.)
- **The authz matrix** — covered by the server tests (`GuardsTest`, `AnonymousAccessTest`); E2E
  asserts only user-visible consequences.
- **Dark-mode rendering** — the palette is theme-owned (`web/src/theme.ts`); `shell.spec.ts`
  asserts the color-scheme attribute switches and persists, and the two accessibility specs scan the
  page sets in the dark scheme (contrast), but no e2e asserts rendered colors, and there is no
  visual-regression suite.
- **Responsive / cross-browser / visual automation** — the suite deliberately runs a single
  **Desktop Chrome (chromium) project** only, with no mobile project or screenshot comparison;
  layout relies on Mantine semantics plus the role/label-based locators every spec uses.
  Accessibility gets the `accessibility.spec.ts` axe smoke.

Reports/artifacts land in `playwright-report/` and `test-results/` (git-ignored).
