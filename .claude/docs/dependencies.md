# Dependency maintenance

Dependency declarations, lockfiles and `gradle/verification-metadata.xml` are the source of truth.
Keep Gradle and the two npm workspaces (`web/`, `e2e/`) independent; do not upgrade to the newest
major merely because it is available. `.claude/docs/dependency-reproducibility.md` describes the
Gradle lock/checksum mechanism itself (what is covered, the hard empty-`GRADLE_USER_HOME` rule for
regenerating verification metadata, and how to review a regenerated file) — this doc stays focused
on the maintenance workflow: grouping, compatibility pins, and acceptance checks.

## Update automation

`.github/dependabot.yml` checks Gradle, each npm workspace, GitHub Actions, Dockerfiles,
Kubernetes image references, and Compose weekly. Ordinary minor/patch updates are grouped by
workspace. Vitest and its coverage plugins form a separate group so their exact-version peers move
together. The Gradle bulk group excludes Exposed and the Netty/Reactor/OpenTelemetry families:
their pins need individual compatibility review before integration. Exclusion from a group does
not ignore an update or exempt it from review.

Dependabot vulnerability alerts and security update PRs are separate GitHub repository settings
from the version-update configuration, and both are currently **disabled** (checked 2026-10-06:
`gh api repos/liveweird/flow --jq .security_and_analysis` reports `dependabot_security_updates:
disabled`, and the `vulnerability-alerts` endpoint answers 404); enabling them is the owner's call.
Once on, security updates still need the normal checks; never auto-merge a breaking migration to
clear an alert.

Dependabot does not cover every declaration here. At each monthly maintenance pass, inspect the
exact JDK pin in `mise.toml`, Ktor's imported catalog in `settings.gradle.kts`, and the runtime
versions actually used by cached images and local tools. Compare official release metadata, not
just open PRs. The CI toolchain pins (`.nvmrc`, the `java-version` in `ci.yml`, the wrapper checksum,
the kubeconform version/sha) are in that same manual list — see "CI toolchain pins and scans".

**The PostgreSQL image is pinned in THREE places that must move together:** `docker-compose.yaml`,
`k8s/postgres-deployment.yaml` and `PostgresTestSupport.IMAGE`
(`server/src/test/kotlin/PostgresTestSupport.kt`). Dependabot only sees the first two, and as
separate PRs (the `docker-compose` and `docker` ecosystems cannot share a group; the `postgres`
group in `dependabot.yml` merges the `/` and `/k8s` `docker` directories at most). So a Postgres
tag/digest bump lands in ONE hand-assembled PR touching all three literals — close or redo
Dependabot's split PRs into it, re-deriving the digest per the provenance rule below. The
Testcontainers literal is no longer a monthly manual inspection item: `PostgresImagePinTest`
asserts it equals the compose and k8s `image:` values, so a partial bump fails the build. A major
upgrade also follows the backup, restore and recovery checks in
[the PostgreSQL 19 upgrade guide](../../POSTGRES-UPGRADE.md) before the new image starts on a
volume or claim containing the old cluster.

## Compatibility boundaries

- Keep TypeScript on the supported shared major across web and E2E. TypeScript 7 needs a
  coordinated migration: the current ESLint tooling requires TypeScript below 6.1, and
  `openapi-typescript` uses the compiler API and declares TypeScript 5. The existing web
  `--legacy-peer-deps` exception permits TypeScript 6; it is not permission to bypass arbitrary
  peer conflicts. In particular, all Mantine packages must use the same release.
- Match `@types/node` to the Node runtime major. Keep production on an LTS line; newer types can
  expose APIs missing at runtime even if the build passes.
- Upgrade React/React DOM and their type packages together. Upgrade Vitest and
  `@vitest/coverage-v8` together and validate coverage without lowering floors.
- Read the current rationale in `gradle/libs.versions.toml` before moving Exposed,
  Netty/Reactor Netty, or OpenTelemetry. Inspect published BOMs/POMs as well as release notes.
  `:server:checkDependencyAlignment` must pass, but alignment alone does not prove compatibility.

## Runtime and image verification

Keep PostgreSQL on the same tested major/minor across Compose, Kubernetes and Testcontainers.
External images use exact release tags and reviewed multi-platform digests where available;
refresh both together. The tag describes the intended version, while the digest selects bytes. A
local rebuild without an updated base digest does not pick up security fixes. Verify
`java -version`, `node --version`, and `postgres --version` inside the selected images when
changing runtime pins. A `mise` version identifier may differ from the Java version it installs;
record the actual binary version when verifying a JDK patch.

Use the build-specific local Kubernetes image workflow in `.claude/skills/run-stack/SKILL.md`. Do
not redeploy a mutable `latest` tag and assume every node has the same image. Never remove
development database volumes as part of an update.

## Acceptance checks

Refresh each changed workspace from its committed lockfile. For Gradle changes, regenerate the
project and buildscript locks with the command below and review their diff. Run each changed
workspace's documented lint, dead-code, type, test/coverage and build gates; regenerate frontend
API types and confirm there is no unexplained schema drift. Run `npm audit` in both workspaces and
distinguish runtime advisories from development-only exposure. For Gradle changes, run the
complete build and alignment gate on the pinned JDK; database changes need a fresh Testcontainers
database and the complete server suite, including concurrency cases.

Build the application image, verify health, and run the full Playwright journeys after
cross-stack updates. Existing Dependabot PR checks are evidence for their recorded commit only;
refresh against current master before merging. A version check or npm audit is not a comprehensive
JVM/container vulnerability scan.

Regenerate the Gradle project/buildscript/plugin lockfiles with:

```
./gradlew :verifySettingsPluginAudit :buildEnvironment :core:buildEnvironment :server:buildEnvironment \
  :dependencies :core:dependencies :server:dependencies --write-locks
```

then review the diff; do not hand-edit generated locks. `.github/workflows/ci.yml`'s
`gradle-vulnerability-scan` job scans all seven Gradle lockfiles (root/settings/core/server,
project + buildscript) with Trivy and fails on a HIGH or CRITICAL advisory; the Docker build
copies the locks before resolving server dependencies.

A dependency or plugin change also needs `gradle/verification-metadata.xml` regenerated in the
same commit — Gradle's separate SHA-256 checksum gate on every resolved artifact. This step has a
hard rule: it **must** run from an empty `GRADLE_USER_HOME` (a warm one silently omits checksums
for anything already cached), so it is a separate command from the plain `--write-locks` one above,
not an extra flag tacked onto it:

```
export JAVA_HOME=$(mise where java)
export DOCKER_HOST=unix://$HOME/.orbstack/run/docker.sock
GRADLE_USER_HOME=$(mktemp -d) ./gradlew --write-verification-metadata sha256 \
  :verifySettingsPluginAudit :buildEnvironment :core:buildEnvironment :server:buildEnvironment \
  :dependencies :core:dependencies :server:dependencies \
  build :server:installDist
```

Then validate from a second, also-empty `GRADLE_USER_HOME` with
`./gradlew --dependency-verification strict build` before committing. See
`.claude/docs/dependency-reproducibility.md` for what this covers, why the task list must resolve
every configuration CI and the Docker build resolve, and how to review the generated checksums.
`.github/workflows/ci.yml`'s `server` job checks `gradle/verification-metadata.xml` is present,
runs `--dependency-verification strict`, and diffs it (with the lockfiles) after the build; the
Docker build's `server` stage copies the whole `gradle/` directory, so it picks up the file
automatically once it exists.

## CI toolchain pins and scans (checkup A11, 2026-09-30)

`.github/workflows/ci.yml` and `e2e.yml` run on the toolchain the repo was verified on, and scan what
ships. Dependabot covers none of the pins in the first three rows — bump them by hand, together.

| Pin / gate | Where | Bump rule |
|---|---|---|
| JDK `21.0.13.1+2` (`actions/setup-java` `java-version`, both Gradle jobs) | `ci.yml` | mise uses `temurin-21.0.13.1+2.0.LTS`, Docker uses `eclipse-temurin:21.0.13.1_2`, and setup-java v6.3 uses `21.0.13+1.2` to request the exact respin and build. A bare three-part version can resolve to a different build from the runner's tool cache. Move all three pins together. `node scripts/check-toolchain-pins.mjs` (an `e2e-static` step) checks the Node pin and the Temurin release and build |
| Node `24.24.0` (`node-version-file: .nvmrc`, web/e2e-static/e2e jobs) | `.nvmrc` | mirrors `mise.toml`'s `node` and the Dockerfile's `node:24.24.0-alpine` (guarded by the same script); `.nvmrc` holds the bare version, no `v` |
| Gradle `distributionSha256Sum` | `gradle/wrapper/gradle-wrapper.properties` | the wrapper validates the downloaded distribution against it (CI, local, and the Docker build's `./gradlew --version`). On a Gradle bump take the value from `https://services.gradle.org/distributions/gradle-<version>-bin.zip.sha256` (the `bin` type the URL uses), confirm it against a `shasum -a 256` of the downloaded zip, and change URL and checksum in the same commit |
| `npm audit --omit=dev --audit-level=high` | `ci.yml` `web` | runtime dependencies only (a dev-tool advisory never reaches the bundle). The LAST step of the job, so an overnight advisory cannot hide the real gate results |
| `npm audit --audit-level=high` | `ci.yml` `e2e-static` | every e2e dependency is a dev tool, so the whole tree. Also the last step |
| `trivy image` (HIGH/CRITICAL, `--ignore-unfixed`, exit 1) | `ci.yml` `images` (master pushes) and `e2e.yml` (nightly, the last step) | the same digest-pinned `trivy:0.74.0` as the Gradle lockfile scan — three copies of the pin, bump them together; run against the compose-built `flow-app`. The nightly copy catches an advisory published between merges. A red step is a fixable OS-package or JAR advisory: refresh the base-image digests (see "Runtime and image verification") or the dependency. It cannot be waived per-CVE without a `.trivyignore` with a dated justification — there is none |
| `kubeconform v0.8.0` (`-strict`, Kubernetes 1.33.0) | `ci.yml` `k8s-static` | the tarball is pinned by sha256 in the workflow (`CHECKSUMS` file of the release); bump version and sha together. Kubernetes version follows the local OrbStack cluster |
| `actions/cache` | `ci.yml` `web` (the ESLint cache), `e2e.yml` (the Playwright browsers) — the BuildKit layer cache and `docker/setup-buildx-action` are gone from both image builds (WHY 9, WHY 22) | SHA-pinned like every action; Dependabot's `github-actions` ecosystem updates it |
| `kubeconform -schema-location` (`yannh/kubernetes-json-schema@8df8a883…`) | `ci.yml` `k8s-static` (`KUBECONFORM_SCHEMAS`) | the schema repo is pinned to a commit so an upstream schema change cannot redden the job; move it with the kubeconform version |

The npm audits are a moving gate: a newly published advisory can turn an unrelated PR red. That is the
point — fix the dependency, or (if it is a false positive for how the package is used) record a
justified, dated exception here and adapt the audit step in the same PR (`npm audit` has no built-in
allow-list); never lower `--audit-level` to get green. Measured state on 2026-09-30: `npm audit` reports 0 vulnerabilities in
`web` (full and `--omit=dev`) and in `e2e`; the locally built image scans clean (no fixable
HIGH/CRITICAL) — those are the baselines the gates started from.

**Image build cache: none.** Both image builds (`ci.yml` `images` on master pushes, the nightly `e2e`) are a plain
`docker compose build`. A BuildKit `type=local` layer cache persisted with `actions/cache` was tried on both and removed: on
`images` it cost ~60 s against ~10 s saved (2026-10-01, `.claude/docs/build-times.md` WHY 9); on the nightly every run since
2026-10-06 rebuilt the Gradle `installDist` layer (dependency download and compile share one layer, and a source file changes
between nights), so even a key hit built in ~160 s against the plain build's ~150 s, while each ~1 GB cache entry pushed the
repository over GitHub's 10 GB cache quota and evicted the Playwright browser cache (2026-10-20, WHY 22).

## Buildscript advisory follow-up (2026-09-26)

CI scans reported CVE-2026-84939 in the root plugin classpath's transitive
`org.freemarker:freemarker` 2.3.32 (caught in Covenant first). A root buildscript constraint selects
Apache FreeMarker 2.3.35, and the regenerated root buildscript lockfile records that version. This is a
build-time dependency; it is not packaged in the application runtime.

## Lessons ported from Toadie's Dependabot rounds (2026-09-26)

Sibling project Toadie hit these in its own weekly Dependabot rounds; they generalize to any
workspace here running the same tools:

- **A `knip` bump can add or drop findings with no change to this repo's code.** Toadie's 6.36
  started counting an export used only inside its own declaring file as unused, and separately
  raised a "Configuration hint … Remove from ignore" finding for an `ignore` entry that no longer
  suppressed anything. Read the whole `npm run knip` output on a Dependabot `knip` bump, not just
  a `grep knip` on the CI log — the failure can hide behind an unrelated-looking hint line. Fix by
  dropping the now-needless `export` keyword or `knip.json` ignore entry; do not silence the new
  rule. Flow's own `knip.json` carried exactly this stale entry (`ignore: ["src/api/schema.ts"]`)
  by the time this section was written — `schema.ts` is now fully consumed, so the entry was
  removed rather than kept as a no-op.
- **A required "Quality gate" style status check makes Dependabot PR merges serial, not
  parallel.** If branch protection requires every PR to contain the target branch's current HEAD,
  update-branch a Dependabot PR, wait for its checks, merge, then update-branch the next one —
  merging cheapest/most-likely-green first keeps a later red PR attributable to its own diff
  rather than a stale base. A config-only PR (`.github/**`) that doesn't change a Docker image can
  have its downstream image rebuild run in parallel with its own CI, since nothing about the image
  input changed.

## New dependencies (v0.2.0 plan commit 4 — the Jira HTTP client)

- `io.ktor:ktor-client-core` / `io.ktor:ktor-client-okhttp` (`ktorLibs.client.core`/`.okhttp`,
  main): the Jira Cloud client (`fetch/SourceHttp.kt`, `jira/JiraClient.kt`) runs Ktor's `HttpClient`
  over the OkHttp engine specifically so `infra/outbound/OutboundGuard.kt`'s guarded
  `okhttp3.OkHttpClient` (the `Dns` pin, no redirects/proxy/connection-failure-retry) can
  preconfigure the transport (`engine { preconfigured = ... }`) — OkHttp's `Dns` hook is the clean
  way to port Toadie's resolve-check-connect pinning into a long-lived client (plan §3).
- `io.ktor:ktor-client-mock` (`ktorLibs.client.mock`, test-only): `JiraClientTest` scripts
  `SourceHttp`/`HttpJiraClient` against a `MockEngine` — no network, no WireMock needed for
  unit-level status/retry/paging/auth-header coverage.
- `org.wiremock:wiremock-standalone` (`libs.wiremock.standalone`, test-only, pinned to the SAME
  version as the compose `jira-stub` image tag): `JiraStubServer.kt` runs the real
  `sample-data/jira-stub` mappings in-JVM for `DataSourceTestConnectionTest`. The `-standalone`
  shaded artifact was chosen specifically because it bundles its own relocated Jackson/Jetty
  rather than exposing them as ordinary `com.fasterxml.jackson`/`org.eclipse.jetty` coordinates —
  confirmed empirically after adding it: `:server:checkDependencyAlignment` still reports the
  Jackson family aligned at 2.22 with no new members, and the lockfile gained only one small
  `org.eclipse.jetty.alpn:alpn-api` artifact (OkHttp's optional ALPN support, harmless). No Jackson
  constraint was needed.

## Dependency batch 2026-09-26

Weekly Dependabot round, applied on `chore/deps-2026-09-26` from `origin/master` (1eb7de7).

**Moved:**

- Gradle (`gradle-minor-patch` group, PR #11): `r2dbc-postgresql` 1.1.2.RELEASE → 1.1.3.RELEASE,
  `scram` (client/common) 3.3 → 3.4, `jackson` 2.22.2 → 2.22.3 (catalog pin, plus the mirrored
  `server/build.gradle.kts` buildscript constraints for `jackson-core`/`jackson-databind`/
  `jackson-datatype-jsr310`), and the same PR's buildscript-only bumps `log4j-api`/`log4j-core`
  2.25.5 → 2.26.1 and `plexus-utils` 4.0.3 → 4.1.0 (Ktor plugin's Shadow/Jib build-time classpath,
  not the application runtime).
- Gradle (PR #13): `netty` 4.2.17.Final → 4.2.18.Final. `reactor-bom` stayed at 2025.0.7 (its
  pinned release train already carries `reactor-netty-core` 1.3.7, built on Netty 4.2.18 — no
  reactor-side bump needed); `:server:checkDependencyAlignment` confirms `io.netty aligned at
  4.2.18.Final (31 modules)` and `io.projectreactor aligned with reactor-bom 2025.0.7`.
  Lockfiles/verification metadata regenerated from an empty `GRADLE_USER_HOME`; a clean-home
  `--dependency-verification strict build` passed.
- Docker (PR #10, #1): `postgres:18.6-alpine` digest `sha256:6c538e72...` →
  `sha256:77f58511...` in both `k8s/postgres-deployment.yaml` and `docker-compose.yaml` (same tag,
  refreshed multi-platform index digest — independently re-derived via
  `docker buildx imagetools inspect postgres:18.6-alpine --raw | sha256sum` before pinning, per
  this doc's provenance rule).
- npm `/web` (PR #5) and `/e2e` (PR #3): `knip` 6.37.0 → 6.38.0 in both workspaces. Read the full
  `npm run knip` output per this doc's own lesson above — no new or dropped findings in either
  workspace this round.

**Held back:**

- **OpenTelemetry SDK (PR #12, 1.65.0 → 1.66.0) — held.** The SDK/instrumentation pair rule in
  `gradle/libs.versions.toml` requires reading the paired SDK version off the instrumentation
  alpha BOM's POM before bumping either. The instrumentation BOM's latest published release is
  still `2.31.1-alpha` (Maven Central `maven-metadata.xml`, last updated 2026-08-23), and its POM
  still declares SDK `1.65.0` — there is no instrumentation release yet that pairs with SDK
  1.66.0. Bumping the SDK alone would break the pair `:server:checkDependencyAlignment` guards.
  Re-attempt once a `2.32.x-alpha` (or later) instrumentation BOM ships pairing with 1.66.0.
  **Resolved 2026-10-17** — see "Dependency batch 2026-10-17" below.
- **eclipse-temurin major (PR #2, 21 → 24)** — ignored going forward (JDK 21 LTS policy; matches
  `jvmToolchain(21)` and `mise.toml`'s pinned JDK).
- **node major (PR #8, 24.21.0 → 26.10.0)** — ignored going forward (Node 24 LTS line, pinned in
  `mise.toml`).
- **`@types/node` major, `/web` (PR #7) and `/e2e` (PR #6), 24.13.6 → 26.6.2** — ignored going
  forward in both workspaces (tracks the Node major actually running in production).
- **`typescript` major, `/e2e` (PR #4), 6.0.3 → 7.0.2** — ignored going forward in `/e2e`, matching
  the existing `/web` ignore (same `openapi-typescript`/`typescript-eslint` compatibility reason —
  `openapi-typescript` still declares TypeScript `^5` and drives compiler-factory APIs TypeScript 7
  removed).

`.github/dependabot.yml` gained one `ignore` entry per held-back major above (docker
`eclipse-temurin`/`node` semver-major; npm `@types/node` semver-major in `/web` and `/e2e`; npm
`typescript` semver-major in `/e2e`), each with a one-line rationale comment, so these stop
recurring until deliberately revisited.

## Dependency batch 2026-10-17

Four red Dependabot Gradle PRs (#12, #129, #130, #67) failed only because Dependabot does not regenerate the
lockfiles or `gradle/verification-metadata.xml`; applied by hand on `chore/deps-2026-10-17` from `origin/master`
(4479128), one regeneration for all four.

- **OpenTelemetry (PRs #12 + #129):** SDK 1.65.0 → 1.66.0 and instrumentation (`opentelemetry-ktor-3.0`, the
  `-bom-alpha`, the logback appender) 2.31.1-alpha → 2.32.0-alpha, together. The 2.32.0-alpha BOM imports
  `opentelemetry-bom` 1.66.0 / `-alpha` 1.66.0-alpha / `opentelemetry-instrumentation-bom` 2.32.0 — the pair the
  2026-09-26 hold was waiting for. `opentelemetry-semconv` stays **1.44.0**: `opentelemetry-instrumentation-api`
  2.32.0 declares exactly `requires 1.44.0`, and 1.44.0 is still the newest semconv on Maven Central. Side effect in
  the lockfiles: 1.66's `exporter-sender-okhttp` requires okhttp 5.5.0 (was 5.4.0), so `core` now resolves okhttp
  5.5.0 / okio 3.18.1 (the server already did), and `opentelemetry-extension-kotlin` 1.66 requires Kotlin 2.4.10,
  lifting `kotlin-bom` and `kotlin-stdlib-jdk7/8` 2.3.21 → 2.4.10 on the runtime classpath (the compiler stays 2.4.20).
- **Netty (PR #130):** `netty-bom` 4.2.18.Final → 4.2.19.Final. `reactor-bom` stays 2025.0.7: it is the newest GA
  train (only 2026.0.0-M* milestones are newer) and its `reactor-netty-core` 1.3.7 is built on Netty 4.2.17 (read
  off its published pom; the previous batch's "built on 4.2.18" above was a misreading). The Netty BOM therefore pins
  every `io.netty` module two patches above reactor-netty's build, inside the one 4.2 line;
  `:server:checkDependencyAlignment` passes. Revisit when a reactor-netty release built on a newer Netty ships.
- **PR #67 (grouped):** Gradle wrapper 9.7.1 → 9.8.0 (`distributionSha256Sum` from
  `services.gradle.org/distributions/gradle-9.8.0-bin.zip.sha256`; the wrapper validated the download against it),
  Flyway `flyway-core` + `flyway-database-postgresql` 13.7.0 → 13.9.0, Logback 1.6.3 → 1.6.5, Kover plugin
  0.9.9 → 0.9.11. The wrapper task cannot run once the Kover pin moves ahead of the verification metadata (plugin
  resolution fails the checksum gate), so the wrapper was bumped first with the old catalog, then the catalog.
  Bootstrap order for a round that moves a plugin: one empty-home `--write-verification-metadata sha256
  --write-locks` pass over the report tasks (no `build`), then the full prescribed command above, then the strict
  validation from a second empty home.
- **Unrequested lock movement, all buildscript-only:** `kotlin-stdlib` 2.4.0 → 2.4.10 in the root and `server`
  buildscript locks (a strict 2.4.10 constraint on the script classpath, most likely Gradle 9.8's embedded Kotlin) and `commons-lang3` 3.20.0 → 3.21.0 in the `server` buildscript
  lock (Shadow/Jib pull it as the open range `[3.18.0,)`, so any regeneration picks up the newest release).
  Gradle 9.8 also stopped writing the "To regenerate this file" header line in the buildscript/settings lockfiles.

## Dependency batch 2026-10-17 (second round)

Two more red Dependabot PRs (#198 `gradle-minor-patch`, #196 Exposed) applied by hand on `chore/deps-2026-10-17b`
from `origin/master` (9121166), same bootstrap as the first round (wrapper first with the old catalog, then the
catalog, one empty-home `--write-verification-metadata sha256 --write-locks` pass over the report tasks, the full
prescribed lock command, then the `build :server:installDist` metadata pass and a strict validation from a second
empty home).

- **PR #198:** Gradle wrapper 9.8.0 → 9.8.1 (`distributionSha256Sum` from
  `services.gradle.org/distributions/gradle-9.8.1-bin.zip.sha256`, confirmed against a `shasum -a 256` of the
  downloaded zip; the docs.gradle.org links in `dependency-reproducibility.md` follow), Flyway 13.9.0 → 13.10.0,
  Kotlin plugins (`jvm`, `multiplatform`, `plugin.serialization`) 2.4.20 → 2.4.21, `org.postgresql:postgresql`
  42.7.13 → 42.7.14. Kotlin's version lives only in the catalog's `kotlin` ref; the stdlib/reflect alignment family
  follows it (`kotlin stdlib/reflect aligned at 2.4.21`) and detekt 1.23.8 (its own embedded compiler, no type
  resolution) is unaffected — `:core:detekt`/`:server:detekt` stay at zero findings.
- **PR #196:** Exposed 1.5.0 → 1.5.1 (`exposed-core`, `exposed-r2dbc` via the catalog ref). 1.5.1 is a security
  release (CVE-2026-108474, EXPOSED-1093): the string arguments of `locate()`, `concat()`, `groupConcat()`, `match()`
  and the JSON `extract()`/`exists()`/`contains()` are now bound as parameters instead of concatenated into SQL (plus
  EXPOSED-909, single quotes escaped in `locate()`). Flow uses none of those functions: its `CustomFunction`s
  (`public.unaccent`, `GREATEST`, `jsonb_extract_path_text`) and `containsNormalized` are untouched by the change, and
  `Jsonb.kt` renders its own literal. No R2DBC behaviour change in the notes.
- **Lock movement:** exactly the requested modules (Kotlin plugin/compiler/stdlib/reflect/test family 2.4.20 →
  2.4.21 in the root buildscript, `core` and `server` locks; Flyway incl. `flyway-database-cockroachdb`; Exposed;
  PostgreSQL JDBC). The settings lock, root project lock and `server` buildscript lock did not move.
  `gradle/verification-metadata.xml` only gained entries (343 added lines, 0 removed; the new `*-2.4.21`,
  `*-13.10.0`, `*-1.5.1` and `postgresql-42.7.14` components); no trusted-artifact patterns.
- **Held: OpenTelemetry PR #195 (1.66.0 → 1.67.0)** — the SDK/instrumentation pair rule in `libs.versions.toml`
  applies again: OTel stays at SDK 1.66.0 / instrumentation 2.32.0-alpha until an instrumentation BOM that pairs
  with SDK 1.67.0 is published (read the SDK version off the BOM's pom before bumping either).
  **Resolved 2026-10-24** — see "Dependency batch 2026-10-24" below.

## Dependency batch 2026-10-24

Two red Dependabot PRs (#332 `gradle-minor-patch`, #333 Exposed) plus the held #195 (OpenTelemetry), applied by hand on
`deps/gradle-minor-2026-10-24` from `origin/master` (7c1add0). Dependabot's #332 commit carried the wrapper and catalog;
the locks were written with `--dependency-verification lenient` (the old metadata cannot verify the new artifacts the
lock tasks resolve), then the prescribed empty-home `--write-verification-metadata sha256 … build :server:installDist`
pass and a strict validation from a second empty home with `--rerun-tasks`.

- **PR #332:** Gradle wrapper 9.8.1 → 9.8.2 (`distributionSha256Sum` and the wrapper jar both equal
  `services.gradle.org`'s published `.sha256`), Jackson 2.22.3 → 2.22.4 (the catalog ref and the
  `server/build.gradle.kts` buildscript constraints), Flyway 13.10.0 → 13.10.3.
- **PR #333:** Exposed 1.5.1 → 1.6.0. 1.6.0 adds the R2DBC DAO and bug fixes (among them EXPOSED-1088, column
  defaults bound in batch-insert rows, and EXPOSED-1071, closing executed statements); Exposed's Breaking-Changes
  page lists nothing for it and its POMs move no transitive dependency (`r2dbc-postgresql` was already 1.1.3).
  The pin's full-suite gate ran twice: the metadata pass and the strict `--rerun-tasks` pass, 1,796 tests, 0 failures each.
- **PR #195:** OpenTelemetry SDK 1.66.0 → 1.67.0 with instrumentation 2.32.0-alpha → 2.33.0-alpha: the
  2.33.0-alpha BOM imports `opentelemetry-bom` 1.67.0, and its semconv stays 1.44.0. `checkDependencyAlignment`:
  `io.opentelemetry aligned at 1.67.0 (17 modules)`.
- **Lock movement:** exactly those families, plus `kotlin-bom`/`kotlin-stdlib-jdk7`/`-jdk8` 2.4.10 → 2.4.21 (the
  newer OpenTelemetry asks for a newer Kotlin BOM; 2.4.21 is the project's own Kotlin). The settings and root locks
  did not move. `gradle/verification-metadata.xml` only gained entries (339 added lines, 0 removed); no
  trusted-artifact patterns.

## Dependency batch 2026-11-04

Weekly Dependabot round. #412 (Mailpit), #413 (e2e group) and #414 (web group) were green once refreshed and merged as they were. The other four failed for
the known reasons and were redone by hand: #415 and #416 here (Dependabot does not regenerate locks and checksums), #411 as one PR moving Node 24.22.1 in the
`Dockerfile`, `.nvmrc` and `mise.toml`, and #410 as one PR moving the Postgres digest in all three places. Both image digests were re-derived with
`docker buildx imagetools inspect` and matched Dependabot's.

- **PR #415:** Flyway 13.10.3 → 13.11.1, Logback 1.6.5 → 1.6.6, `reactor-bom` 2025.0.7 → 2025.0.8 (reactor-core 3.8.8, reactor-pool 1.2.8, reactor-netty-core 1.3.8).
  reactor-netty 1.3.8's published pom asks for Netty 4.2.19, exactly the `netty` pin, so the pin stays.
- **PR #416:** OpenTelemetry instrumentation 2.33.0-alpha → 2.33.1-alpha. Its BOM still imports `opentelemetry-bom` 1.67.0, so the SDK stays; `checkDependencyAlignment`:
  `io.opentelemetry aligned at 1.67.0 (17 modules)`.
- **Lock movement:** exactly those families, in the `core` and `server` project locks; the settings, root and buildscript locks did not move.
  `gradle/verification-metadata.xml` only gained entries (132 added lines, 0 removed); no trusted-artifact patterns. As in earlier rounds, the new checksums come from
  the empty-home run against the configured repositories, which is not independent provenance (signature verification is not enabled).

## Dependency batch 2026-11-08

Eight Dependabot PRs applied by hand as one round on `chore/deps-2026-11-08` from `master` (b236a924). #460-#465 were
green on their own; #462 (JDK) is red because the pin moves in three places, #466 and #467 because Dependabot does not
regenerate locks and checksums.

- **#460:** `actions/setup-java` 6.1.0 → 6.2.0 (`77dd5b2c…`, both uses in `ci.yml`; `e2e.yml` has none).
- **#461:** Mailpit v1.32.0 → v1.33.0 (`docker-compose.yaml` only; no k8s manifest or test pins it). The digest was
  re-derived with `docker buildx imagetools inspect --raw | sha256sum` and matched Dependabot's; the container reports
  `mailpit v1.33.0`.
- **#462:** Temurin 21.0.12.1 → 21.0.13+9 in the three places: Dockerfile jdk + jre tags (digests re-derived, both
  matched), `mise.toml` `temurin-21.0.13+9.0.LTS` (this release has no respin, so the mise build number is the plain
  build `9`) and `ci.yml` `java-version: 21.0.13`; `scripts/check-toolchain-pins.mjs` passes. Inside the built image:
  `openjdk version "21.0.13" 2026-10-20 LTS`, `Temurin-21.0.13+9`. The local toolchain reports the same binary.
- **#463 / #464 / #465:** the PRs' `package.json` and lock hunks, taken as they are (#465's lock moves `vitest` 5.0.5 →
  5.1.0 and `@vitest/coverage-v8` with its two `istanbul-lib-*` helpers 1.0.2 → 2.1.0; `web/package.json` keeps
  `vitest: ^5.0.1`, so the lock alone moves it). Web: `@tanstack/react-query` 5.105.3, `i18next` 26.7.1,
  `i18next-browser-languagedetector` 8.3.0, `react-i18next` 17.1.12, `@vitejs/plugin-react` 6.2.1, `eslint` 10.14.0,
  `globals` 17.14.0, `knip` 6.44.1; e2e: `eslint`, `globals`, `knip` to the same versions. One Mantine release
  (9.7.4) across every `@mantine/*`, TypeScript and React untouched. Read the whole `npm run knip` output in both
  workspaces: nothing reported. Coverage floors untouched, still met.
- **#466:** Flyway 13.11.1 → 13.12.0, `opentelemetry-semconv` 1.44.0 → 1.45.0, Guava 33.7.2-jre → 33.8.0-jre (catalog
  and the `server/build.gradle.kts` buildscript line), `ktor-version-catalog` 3.6.0 → 3.6.1 (`settings.gradle.kts`).
  Semconv now sits one release above what the
  paired instrumentation was built against: `opentelemetry-instrumentation-api` 2.33.1 (the newest instrumentation
  BOM, 2.33.1-alpha) declares `requires 1.44.0`, a Gradle minimum, so 1.45.0 satisfies it and the constants-only
  artifact resolves to the catalog pin (2026-10-17 kept 1.44.0 only because it was then the newest release). SDK and
  instrumentation are unchanged. `checkDependencyAlignment`: `io.opentelemetry aligned at 1.67.0 (17 modules)`.
- **#467:** `netty-bom` 4.2.19.Final → 4.2.20.Final. `reactor-bom` stays 2025.0.8, still the newest GA train, and its
  `reactor-netty-core` 1.3.8 pom asks for Netty 4.2.19, so the BOM pin sits one patch above reactor-netty's build
  inside the 4.2 line (as in 2026-10-17); `checkDependencyAlignment`: `io.netty aligned at 4.2.20.Final (31 modules)`,
  `io.projectreactor aligned with reactor-bom 2025.0.8`. The rationale comment in `libs.versions.toml` now says so.
- **Lock movement:** the requested families plus the whole Ktor 3.6.1 family (every `io.ktor` module in the `server`
  lock follows the catalog) and two transitive lifts: `okhttp` 5.5.0 → 5.5.1 (`server`) and
  `error_prone_annotations` 2.50.0 → 2.52.0 (Guava's, `server` project and buildscript locks). `core` moved only
  `opentelemetry-semconv`; the root project, root buildscript and `core` buildscript locks did not move.
  `gradle/verification-metadata.xml` only gained entries (1,024 added lines, 0 removed: Ktor 108 + 2 plugin components,
  Netty 28, Flyway 4, one each of the OkHttp/Guava/error-prone/semconv pairs); no trusted-artifact patterns. As in
  earlier rounds the checksums come from the empty-home run against the configured repositories, which is not
  independent provenance.
- **Lock bootstrap:** the project and buildscript locks were written with `--dependency-verification lenient` (the old
  metadata cannot verify the new artifacts the lock tasks resolve), then the prescribed empty-home
  `--write-verification-metadata sha256 … build :server:installDist` pass, then `--dependency-verification strict
  build --rerun-tasks` from a second empty home.
- **Gates:** server 3,044 tests, 0 failures; web 3,123 tests, coverage 98.62 / 94.72 / 98.68 / 99.26; `check:api` no
  drift. `npm audit`: 0 vulnerabilities in `web --omit=dev`; the full web and e2e trees carry only moderate
  development-only advisories (eslint's `minimatch` GHSA-g3hv-75wg-m249, no fixed release, `fast-uri`), all present
  before this round and below the CI gates' `--audit-level=high`. Full Playwright suite on the isolated `flow-e2e`
  compose project.
- **Test-suite note:** the first two empty-home metadata runs (1 and 3 forks) each failed one timing-sensitive server test
  (`ReportRoutesTest` "a non-admin caller gets 200 with the derived reference data": a sprint with a start and no end
  in the shared database; `MetricsWipEpicDomainAsOfTest`: the 60 s `testApplication` limit) while other compose stacks
  and agents loaded the machine; both pass alone and in every other full run (three green full runs after). Not caused by
  the dependency moves; the first one reads shared `dim_sprint` rows and is order-sensitive under one fork.

## Dependency batch 2026-12-11

- **Actions and images (#480, #495, #496, #486, #489):** setup-java 6.3.0, setup-node 7.2.0, Mailpit 1.34.1,
  Node 24.22.3 and Temurin 21.0.13.1+2. The Temurin manifests had changed since Dependabot opened #489, so both
  digests were read again from the registry. The runtime upgrades `libc-bin`, `libc6` and `locales` to at least
  Ubuntu Noble's fixed revision for [CVE-2026-136270](https://ubuntu.com/security/CVE-2026-136270).
- **npm (#497, #498, #481):** apply the grouped web and E2E updates and move Vitest and its coverage plugin together
  to 5.1.2. Pin all Mantine packages to 9.8.3 so a lock refresh cannot select different peer versions.
  Resolve `cross-spawn` to 7.1.2 in both lockfiles and web's `ws` to 8.23.2 to clear the high/critical audits.
- **Gradle (#499, #492, #483, #477, #472):** move the wrapper to 9.9.3, the Ktor catalog to 3.6.2, Jackson to 2.23.0,
  Flyway to 13.13.0, Logback to 1.6.8, PostgreSQL JDBC to 42.7.15, Swagger Parser to 2.1.49 and Plexus Utils to 4.2.0.
  Move the OpenTelemetry SDK to 1.68.0 with instrumentation 2.34.0-alpha, Netty to 4.2.21.Final and Exposed to 1.6.1.
  The locks also capture transitives such as Ktor's Auth0 libraries and Exposed's datetime compatibility artifact.
  The checksum delta is additive. The new dependency hashes come from an empty Gradle home resolving against Maven
  Central and the Gradle Plugin Portal, with the same publisher provenance limitation as the initial baseline. The
  wrapper JAR and distribution match Gradle's published SHA-256 checksums.
- **PostgreSQL (#485, #490):** this batch retained 18.6 because a managed volume holds the existing cluster in the
  versioned PostgreSQL 18 directory. The subsequent coordinated PostgreSQL 19 change moves all three pins only with
  the backup, data migration and recovery procedure in
  [the PostgreSQL 19 upgrade guide](../../POSTGRES-UPGRADE.md). See
  [PostgreSQL's upgrade guide](https://www.postgresql.org/docs/19/upgrading.html).

## Dependency batch 2026-12-15

- **Node (#503).** Use 24.24.0 for mise, GitHub Actions and the Docker build. The
  December 9 security release supersedes Dependabot's 24.23.0 target. The Docker Hub
  index covers Linux amd64 and arm64. [Node.js 24.24.0 release notes](https://nodejs.org/en/blog/release/v24.24.0)
- **Web (#504–#507).** Pin the Mantine family to 9.9.1 for the CVE-2026-150260 fix. Update Inter
  to 5.3.2 and move i18next to 27.2.13 with react-i18next 18.0.3. The Data Quality card
  always supplies an options object to the stricter i18next interpolation overload.
  Update jest-dom to 8.0.0. [Mantine advisory](https://github.com/advisories/GHSA-4q7f-crxf-x8q7)
- **Gradle (#508–#510).** Update the Kotlin JVM, multiplatform and serialization plugins to
  2.5.0 and Plexus Utils to 4.3.0. Reactor BOM 2026.0.0 selects Reactor Core 3.9.0,
  Reactor Netty 1.4.0 and Reactor Pool 1.3.0. Reactor Netty builds against Netty 4.2.20.
  Flow applies the Netty 4.2.22.Final security update across the classpath through its BOM.
  Regenerated the locks and added the new artifact checksums from a fresh Gradle home
  using Maven Central and the Gradle Plugin Portal, with the baseline's publisher
  provenance limitation.
  [Kotlin 2.5.0 release notes](https://kotlinlang.org/docs/whatsnew25.html)
  [Reactor release train](https://projectreactor.io/docs)
  [Netty 4.2.22.Final release notes](https://netty.io/news/2026/12/07/4-2-22-Final.html)

## Dependency batch 2026-12-26

- **Images (#513, #514, #518, #519):** WireMock 3.13.3-1, Mailpit 1.35.1, and new digests for `node:24.24.0-alpine` and
  `postgres:19.0-alpine` (all three PostgreSQL pins together). Every digest was read again from the registry and matched
  Dependabot's.
- **Image CVE:** `images` went red on every pull request over CVE-2026-150246 (HIGH, shadow-utils). The runtime stage now
  upgrades `login` and `passwd` to at least 1:4.13+dfsg1-4ubuntu3.4. The refreshed `21.0.13.1_2-jre-noble` manifest still
  ships 3.2, so a new base digest would not have fixed it; the Temurin digests did not move.
- **npm (#520, #521):** both groups as Dependabot resolved them; `npm audit` reports 0 vulnerabilities in e2e and in web's
  runtime dependencies.
- **Gradle (#523, #524):** wrapper 9.9.4 (distribution and wrapper JAR match Gradle's published checksums), Ktor catalog 3.6.3,
  Flyway 13.15.0, Logback 1.6.10, Jackson 2.23.1, WireMock 3.13.3, Exposed 1.6.2, r2dbc-postgresql 1.1.4, r2dbc-pool 1.0.3 and
  Reactor BOM 2026.0.1 (reactor-netty 1.4.1, built on Netty 4.2.22, the version already pinned). Apache HttpClient 5.6.6 follows
  transitively.
- **r2dbc-postgresql 1.1.4** fixes both driver bugs of `build-times.md` WHY 24 (its issues 759 and 761). `LeakedSocketGuardTest`
  now pins the fixed behaviour; removing the guard is a `BACKLOG.md` item.
- **Held back: OpenTelemetry SDK 1.69.1 (#522).** The newest instrumentation BOM, 2.34.0-alpha, pairs with SDK 1.68.0, and the two
  lines must move together. Take it with the instrumentation release that declares SDK 1.69.x.

## New dependencies (v0.3.0 M4 commit 11 — the reports SPA)

All four are `/web` runtime dependencies, installed with `npm install --legacy-peer-deps` (the
existing web exception: recharts' React peers are tolerated the same way `openapi-typescript`'s
TypeScript peer is).

- `@mantine/charts` (**`9.6.2`, exact**) — the reports' `BarChart` (later `LineChart`/`AreaChart`).
  Pinned to `@mantine/core`'s release, exactly like `@mantine/spotlight`: **every `@mantine/*` package
  must sit on one version** — a chart/date package a minor behind core renders unstyled or throws on a
  changed prop contract. The `web-minor-patch` Dependabot group already batches every `@mantine/*`
  bump into one PR, so they move together; check the resulting lockfile diff shows one Mantine version.
- `recharts` (`^3.10.1`) — `@mantine/charts`' rendering engine (a peer it does not bundle). ~400 kB:
  it must only ever enter **lazy chunks** (`components/CommitmentsChart.tsx` is dynamically imported by
  its page; `npm run build` shows it as its own `CommitmentsChart-*.js` chunk, and the main `index-*.js`
  stays free of it). Each chart component imports `@mantine/charts/styles.css` itself — without it
  the tooltip renders unstyled.
- `@mantine/dates` (**`9.6.2`, exact**) — the reports' custom-range `DatePickerInput` (phase-3 plan
  §2.4). Its `styles.css` is imported by `components/ReportFilterBar.tsx` (a lazy-page chunk), and it
  follows the same one-version rule as above.
- `dayjs` (`^1.11.23`) — `@mantine/dates`' peer, and the source of the Polish calendar locale
  (`dayjs/locale/pl`, loaded by the filter bar; a third UI language would need its dayjs locale added
  there too).
- **`react-is` override** (`web/package.json` `"overrides": { "react-is": "^19" }`, resolves to
  19.3.0): under React 19 the tree otherwise kept `react-is@17.0.2` (pulled by
  `@testing-library/dom`'s `pretty-format` and `prop-types`), and recharts imports `isFragment` from
  `react-is` — which must match React's major. `npm ls react-is` must show one version; keep the
  override matched to React's major when React moves.
