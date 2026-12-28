---
title: "The Pkl app-config boundary: what Pkl owns, what it does not, and the order of the migration"
date: 2026-12-16
status: accepted
tags: ["config", "pkl", "build", "architecture"]
issue: 3664
updated: 2026-12-21
---

# The Pkl app-config boundary: what Pkl owns, what it does not, and the order of the migration

> **Row 21 updated on 2026-12-17 (#3637).** The Android version code is not a
> file any more: it is derived from the main commit count by
> `scripts/release/release-versions.sh`, and `config/release/version-code.txt`
> and `scripts/release_version.py` are gone. See
> `docs/decisions/2026-12-16-the-android-version-code-comes-from-the-commit-count.md`.

## Context

The repository has more than one configuration authority, and each of them is there
for a reason. `gradle/libs.versions.toml` pins the toolchain. `hk.pkl` declares the
local verification loop and is itself a Pkl file, evaluated by the Pkl CLI that
`mise.toml` pins. Compose stability, Detekt, Maestro, the test profiles and the
checkout invariants are tool-native files with tool-native readers; the release
version code is not a file at all — it is derived from the main history by a script
that reads it. And the application has its own runtime configuration: the default
model of the language-model client, the Supabase URL and anon key, the Google Calendar
OAuth client id. Beside all of them sits a fourth kind, the *remote* configuration
(`core/config/RemoteConfig*`): feature flags, kill switches, the minimum supported
version and the maintenance banner, fetched from the backend and cached in Room. It
is configuration too, and it is the one kind that Pkl cannot be the source of truth
for — the server is.

The epic (#3663) wants Pkl to become the source of truth for the *static application
configuration*, with generated Kotlin APIs that `commonMain` compiles. It is equally
clear about what must not move: no Pkl runtime in a shipped artifact, environment
values stay outside the tree, user settings stay in DataStore/Room/secure storage, and
the version catalog and `hk.pkl` keep their ownership.

Two things had to be settled before any value moves. The first is an inventory: what
is declared where, who reads it, and which of those declarations are candidates for
Pkl at all. The second is the shape of the Pkl integration itself, because Pkl's
official Gradle plugin assumes a JVM `SourceSet` and this build has none — the spike
in #3665 is the evidence for that, and the outcome is recorded in the same decision.

## Idea

- Give every configuration declaration ONE category from a closed list, and ONE
  declared owner. A declaration with two owners is a duplication; a declaration with
  no owner is an accident waiting to happen.
- Migrate only the *static application default* — the values the application itself
  ships with, and only when a value can be read from a generated Kotlin API without a
  Pkl runtime.
- Keep the environment inputs (Supabase, Google client id) OUT of the static
  defaults: they are per-checkout and per-install values, and a static default
  would replace their precedence with a number. What they get is the SHAPE and
  the validation — Pkl declares what a build-time configuration is, and the build
  passes the reviewed names to it explicitly (#3668).
- Keep the compatibility contracts (Room schema version, backup payload version, sync
  protocol version) where they are. They are not configuration; they are promises to
  data that already exists in the field.
- Put the codegen behind the narrowest adapter that works: the official Pkl *code
  generator*, driven by a small task, registered as a source directory of `commonMain`.

## Decision

### The taxonomy

Every configuration declaration in the tree is in exactly one of these categories.
The category decides the owner, and the owner decides whether Pkl is allowed to touch
it.

| Category | Owner | Pkl? |
| --- | --- | --- |
| **Static application default / policy** | the application code, generated from Pkl | yes — this is the target |
| **Build / toolchain** | `gradle/libs.versions.toml`, `mise.toml` | no — Pkl cannot pin the tool that runs it |
| **Environment input** | the checkout (`local.properties`), the environment and the platform | the SHAPE and the validation, for the reviewed names only (#3668) |
| **User setting** | DataStore / Room (`core/settings`) | no — it belongs to the user |
| **Secret** | the platform keystore (`core/security`) | no — it must never be generated into source |
| **Protocol / persistence contract** | the data itself (Room, backup, sync) | no — it is a promise to data in the field |
| **Tool-native config** | the tool that reads it | no — the tool owns its own format |

### The inventory

**The scope rule.** A declaration is in this inventory when somebody OTHER than the
author of the code that reads it can change it: a user, an operator, a packager, a
checkout, or a server. A constant that only the code itself consumes — a timeout, a
retry count, a page size — is not configuration, and it is not here. The rule is what
keeps the inventory a list of authorities rather than a list of every `const val` in
the tree.

Every row is a declaration, its readers, and its category. The rows are ordered by
the category, not by the directory, because the category is the decision.

| # | Declaration | Category | Current default | Override precedence | Optional? | Security | Consumers | Tests |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1 | `core/llm/OpenAiConfig.kt` — `DEFAULT_MODEL` | static app default | `gpt-4o-mini` | user setting `aiModel` → blank → this | yes (falls back) | public | `OpenAiConfig.resolve`, `feature/ai/KoogAgentService` | `feature/ai/OpenAiConfigTest` |
| 2 | `core/settings/SettingsDefaults.kt` — `Ai.MODEL` | static app default | `gpt-4o-mini` | — (the DataStore default) | yes | public | `core/settings/SettingsRepository` | `core/settings` tests |
| 3 | `core/settings/SettingsDefaults.kt` — `Ai.BASE_URL` | static app default | `https://api.openai.com/v1` | user setting `aiBaseUrl` | yes | public | `core/settings/SettingsRepository` | `core/settings` tests |
| 4 | `core/llm/LlmProvider.kt` — `defaultBaseUrl` per provider | static app default | `https://api.openai.com/v1`, `https://api.anthropic.com/v1`, `http://localhost:11434/v1`, empty for `CUSTOM` | a stored URL that matches *any* provider default is replaced by the current provider's default | yes | public | `OpenAiConfig.resolveBaseUrl` | `feature/ai/OpenAiConfigTest` |
| 4a | `core/settings/SettingsSnapshot.kt` — `AiSnapshot.baseUrl`, `AiSnapshot.model` | static app default (a copy of rows 1–3) | `https://api.openai.com/v1`, `gpt-4o-mini` | the stored snapshot | no | public | the settings export/import | `core/settings` tests |
| 4b | `feature/settings/screens/AiProviderSettingsScreen.kt` — the preview seeds | static app default (a copy of rows 1–4) | the OpenAI and the Anthropic endpoint, two model ids | — (a preview) | no | public | the previews only | — |
| 4c | `test/fakes/FakeRepositories.kt` — `_aiModel`, `_aiBaseUrl` | static app default (a copy of rows 1–3) | `gpt-4o-mini`, `https://api.openai.com/v1` | the fake's own setter | no | public | the tests that use the fake | the tests that use the fake |
| 5 | `core/config/RemoteConfigSnapshot.kt` — `defaults()` | static app default | no banner, no flags, no version gate | the remote payload, when a fetch succeeds | yes | public | `core/config`, the remote-config cache | `core/config/RemoteConfigCacheRepositoryImplTest` |
| 6 | `core/config/RemoteConfigSnapshot.kt` — `updateStoreType` | static app default / policy | `GOOGLE_PLAY` | the remote payload | yes | public | the in-app update flow | the update tests |
| 7 | `core/llm/OpenAiConfig.kt` — `KEY_OPENAI` | secret location (the *value* is a secret) | none | secure storage | yes | **secret** | `core/llm`, `feature/ai` | `core/security` tests, `PlaintextTokenIsolationTest` |
| 8 | `core/auth/SupabaseConfig.kt` — `KEY_URL`, `KEY_ANON_KEY` | secret location (the anon key is publishable) | none | see the Supabase section | yes | anon key is publishable, the *service-role* key never appears | `core/auth`, `core/sync` | `core/auth/SupabaseConfigResolverTest` |
| 9 | `core/auth/SupabaseConfig.kt` — `buildTimeSupabaseConfig(profile)` | environment input | none | see the Supabase section | yes | public | `SupabaseConfigResolver` | `core/auth/SupabaseConfigResolverTest`, `core/auth/BuildTimeSupabaseConfigTest` |
| 10 | `config/app-config/parts/Supabase.pkl` — the development and the production Supabase pair (was: `androidApp/build.gradle.kts` — `SUPABASE_URL`, `SUPABASE_ANON_KEY`) | environment input | none | `SUPABASE_URL` / `SUPABASE_ANON_KEY` / `SUPABASE_PRODUCTION_URL` / `SUPABASE_PRODUCTION_ANON_KEY`, then `local.properties` | yes | public | `core/auth/SupabaseConfig.android.kt` (the generated contract) | `core/auth/BuildTimeSupabaseConfigTest` |
| 11 | `config/app-config/parts/Google.pkl` — the development and the production OAuth client id (was: `androidApp/build.gradle.kts` — `GOOGLE_CLIENT_ID`) | environment input | none | `GOOGLE_CLIENT_ID` / `GOOGLE_PRODUCTION_CLIENT_ID`, then `local.properties` | yes | public | `feature/calendarSync/auth/GoogleClientIdConfig.android.kt` (the generated contract) | `feature/calendarSync/auth/BuildTimeGoogleClientIdTest` |
| 12 | `feature/calendarSync/auth/GoogleClientIdConfig.kt` — `KEY_CLIENT_ID` | user setting (namespaced, not secret) | none | see the Google section | yes | public | `feature/calendarSync/auth` | `GoogleClientIdResolverTest` |
| 13 | `androidApp/build.gradle.kts` — `TEST_AUTH_BYPASS` | build flag | `true` in debug, `false` in release | `-PtestAuthBypass` | yes | public | `androidApp` only | E2E smoke flows |
| 14 | `gradle/libs.versions.toml` | build / toolchain | — | — | no | public | every module | the catalog gates |
| 15 | `mise.toml` — `[tools]` | build / toolchain | — | — | no | public | `just setup`, `hk` | `scripts/generate-hk-pkl.py` |
| 16 | `hk.pkl` | tool-native (it IS a Pkl file, for `hk`) | — | — | no | public | `hk`, `check.sh`, `scripts/check-gate-wiring.py` | `scripts/tests/test_check_sh_format_step.py` |
| 17 | `config/detekt/detekt.yml` (+ baselines) | tool-native | — | — | no | public | every `detekt` task | `detekt-rules` wiring test |
| 18 | `config/compose/stability_config.conf` | tool-native (a Compose-compiler contract) | — | — | no | public | `composeCompiler` in `:shared` | the Compose stability gates |
| 19 | `config/test-profiles.properties`, `config/test-populations.properties` | tool-native | — | — | no | public | `scripts/check-gradle-test-population.py`, `scripts/src/workflow_gradle.py` | `scripts/tests/test_check_test_profiles.py` |
| 20 | `Maestro/flows/*.yaml`, `config/maestro/bridge-policy.yaml` | tool-native | — | — | no | public | Maestro, `scripts/src/emulator/maestro` | `MaestroFlowTagsTest` |
| 21 | the Android version code — derived by `scripts/release/release-versions.sh` from the main commit count | release metadata | `10000000` + the commit count | the main commit the release is cut from | no | public | `release.yml` (`-PVERSION_CODE`), `androidApp`, `desktopApp` | `scripts/tests/test_release_versions.py` |
| 22 | `config/checkout-invariants.json`, `config/dependency-decisions.tsv`, `config/legal/provenance-registry.tsv`, `config/resource-bundles/untranslated-keys.txt` | tool-native | — | — | no | public | the gates that own them | the gates' own tests |
| 23 | `core/database/AppDatabase.kt` — `SCHEMA_VERSION`, `OLDEST_SUPPORTED_SCHEMA_VERSION` | protocol / persistence contract | `59` / `5` | — | no | public | Room, the migrations | `MigrationRoundTripSupport` |
| 24 | `core/backup/BackupFormat.kt` — `FORMAT_VERSION`, `json_schema_version`, `protobuf_schema_version` | protocol / persistence contract | — | — | no | public | backup export/import | backup tests |
| 25 | `core/sync/SyncContract.kt` — `CURRENT_PROTOCOL_VERSION` | protocol / persistence contract | `1` | — | no | public | sync transport | `core/sync` tests |
| 26 | `core/config/RemoteConfigSnapshot.kt` — `CURRENT_SCHEMA_VERSION` | protocol / persistence contract | `1` | — | no | public | the remote-config payload | `core/config` tests |
| 27 | `core/settings/SettingsDefaults.kt` — `SCHEMA_VERSION` | protocol / persistence contract | `1` | — | no | public | the settings store and its migration | `core/settings` tests |
| 28 | `core/settings/SettingsDefaults.kt` — the per-section defaults (Appearance, Ai, Notifications, WorkSchedule, Greeting, Tasks) | user setting | the shipped default of each key | the user, through DataStore | no | mixed (none of the keys are secrets) | the whole app | `core/settings` tests |
| 29 | `core/security/*` (secure storage port) | secret | none | the user / the OS | no | **secret** | AI key, Google refresh token, archive keys | `core/security` tests |

Rows 1–6 are the only migration candidates, and rows 5–6 are weak ones: the remote
configuration's local defaults are empty on purpose, and the values that matter
arrive from the server at runtime. Rows 7, 8, 12, 28 and 29 are values that live in
storage, not in the tree. Rows 9–13 are inputs that do not exist in a clean checkout.
Rows 14–22 are the build's and the tools' own business. Rows 23–27 are promises to
data that already exists — in the field, in an exported backup, or in a server's
payload — and a regenerated configuration is the wrong owner for a promise a previous
build made.

Rows 4a–4c were found by reading the tree for the migration itself, and they are the
duplication this migration is about: a second and a third copy of the same values, in
the settings snapshot, in the preview seeds and in the test fake. They are declared
here because the inventory was incomplete when it was written, and the copies are
GONE: those three places read the generated constants now. The guard that says so is
`AppConfigMirrorTest` (below).

### Supabase: precedence and absence

Recorded separately, because which value wins and what happens when there is none are
two different questions, and the second one is the one that decides whether the app
can start.

- **Sources.** (a) the secure store, under `supabase.url` / `supabase.anon_key`;
  (b) the build-time value, which is the GENERATED contract of
  `config/app-config/parts/Supabase.pkl` on every platform — the build evaluates
  the module with the two approved names and the generated Kotlin carries the
  pair; and on the JVM the runtime override, the system properties
  `singularity.supabase.url` / `singularity.supabase.anonKey`, comes before it.
- **Precedence.** The stored value wins. A value in the secure store is the user's own
  project — a self-hosted or a private one — and a developer's leftover
  `local.properties` must not hijack it. The build-time value is a *fallback*, which
  is the only honest description of it: it exists so that a fresh clone runs.
- **Absence.** Null is a real state, not an error. The stored half is only accepted
  when BOTH the URL and a non-blank anon key are present: a stored URL with no key is
  indistinguishable from not-configured until the first request fails, and the
  failure arrives as a network error that looks like a server problem. The build-time
  half is only accepted when both fields are non-blank. When neither source produces a
  pair, the resolver returns null and the app asks for a server.
- **Absence is a build-time property, not a flag.** A build that supplies no complete
  pair produces no build-time configuration at all: the schema declares the pair as
  ONE nullable value, so a half-pair is not a configuration and not a
  half-configuration either. There is no is-this-a-development-build flag that
  could disagree with that.
- **The VARIANT names its pair, and the pair is one of two (#3850).** The schema
  declares a development pair and a production pair, and the manifest of the Android
  variant declares which of the two the build is: the debug manifest names the
  development one, the release manifest names the production one. The selection is
  at runtime and never falls back: a release build whose production pair is absent
  has NO build-time configuration, and never the development pair. The release build
  stops at build time when it names a development project and no production one —
  see `docs/decisions/2026-12-21-the-variant-declares-its-profile.md`.
- **The anon key is not a secret.** It is a publishable identifier, shipped in every
  copy of the app and meant to be readable. The service-role key never appears in the
  config object, in the transport or in any build configuration. This is why the
  config object exists at all, and why a reader looking for something to protect here
  should look at the token store instead.

### Google Calendar client id: precedence and absence

The opposite order from Supabase, on purpose, and the reason is a security decision
rather than a convenience one.

- **Sources.** (a) the secure store, under `google.calendar_client_id`; (b) the
  build-time value: the GENERATED contract of `config/app-config/parts/Google.pkl`
  on every platform — the build evaluates the module with the one approved name
  and the generated Kotlin carries the id; and on the JVM the runtime override,
  the system property `singularity.google.clientId`, comes before it.
- **Precedence.** The stored value wins — the user's paste beats the build-time id.
  A user who pastes a client id is standing in front of a *specific Google Cloud
  project*, usually their own, with its own calendars. The id baked into the build
  belongs to the packager's project. Their paste is about the data, and it should win:
  sending a user's events to a project the packager controls is a disclosure.
- **Absence.** Null is the honest this-build-cannot-sign-in state, and the sign-in
  screen renders it as a prompt to configure rather than as an error. A stored blank
  is rejected at write time and ignored at read time.
- **The client id is not a secret.** It identifies the application, ships inside every
  copy of every app that uses Google sign-in, and is designed to be read by anyone who
  unzips the APK. Google's own guidance for installed/native clients is that the
  accompanying client secret is not confidential either — a native app cannot keep
  one. What IS secret, and what this project keeps in the platform keystore, is the
  refresh token handed back at the end of consent.
- **The profile names the client id.** The module declares two of them — the
  development project and the production one — and the profile of the running build
  names the one it reads, the way it names the Supabase pair. The split is not a
  matter of taste: an OAuth client id of an installed application is bound to the
  SIGNING CERTIFICATE of that application, and a debug build and a release build are
  signed with different certificates. ADR
  `2026-12-21-the-variant-declares-its-profile.md` decides it.

### Duplicated values, and which duplication is which

Two duplications were found while reading the call sites.

**Accidental — the LLM default model and base URL are declared twice.**
`gpt-4o-mini` appears in `core/llm/OpenAiConfig.kt` (`DEFAULT_MODEL`) and in
`core/settings/SettingsDefaults.kt` (`Ai.MODEL`); `https://api.openai.com/v1`
appears in `core/settings/SettingsDefaults.kt` (`Ai.BASE_URL`) and twice in
`core/llm/LlmProvider.kt` (`OPENAI`, `OPENAI_COMPATIBLE`). The two copies of the
model are not even the same rule: the settings copy answers the user-has-no-
preference case, and the `OpenAiConfig` copy answers the stored-value-is-blank case.
A change to one does not change the other, and a reader cannot tell which one is the
default. This is the duplication that Pkl is for: one declaration, one owner, one
generated API.

**Intentional — the environment inputs are projected onto two platforms.** Supabase
and the Google client id each exist as a common resolver plus a platform actual
(the generated contract on Android, a system property on the JVM). That is a
projection of ONE environment input onto two platforms, not two declarations of a
value: there is no value in the tree to duplicate, and the projection is the point —
a developer who types `-Dsingularity.supabase.url=…` and a developer who puts
`supabase.url=…` in `local.properties` are supplying the same thing by different
means.

**Also intentional — the two Pkl versions.** `mise.toml` pins the Pkl CLI `0.28.2`
that evaluates `hk.pkl`, and `gradle/libs.versions.toml` pins the Pkl `0.33.1` whose
Kotlin code generator writes the application configuration. The two are different
tools: one runs the hook orchestrator, the other generates application code. Neither
version is allowed to imply the other, and neither is migrated.

### The codegen integration (the outcome of the #3665 spike)

Pkl's official Gradle plugin does not fit this build, and the reason is structural,
not a matter of effort:

- The plugin registers the generated Kotlin into a JVM `SourceSet` and throws at
  **configuration** time when there is none: `Could not find a source set for code
  generator 'appConfig'`.
- `:shared` is a Kotlin Multiplatform module and has no `SourceSetContainer`. Adding
  the `java` plugin to it is refused by the Kotlin Multiplatform plugin: `'java'
  Plugin Incompatible with 'org.jetbrains.kotlin.multiplatform' Plugin`.
- A plain JVM module that hosts the plugin is refused by this build's own source
  roots inventory: `:app-config is a Java module, and the source roots inventory
  reads the source models of Kotlin Multiplatform, Kotlin/JVM and AGP modules only`.

So the official **plugin** does not fit, but the official **code generator** does.
`org.pkl.codegen.kotlin.Main` (from `org.pkl-lang:pkl-tools`) turns a Pkl module into
plain Kotlin, and plain Kotlin is exactly what `commonMain` compiles — for the
Android target and for the JVM Desktop one, out of one generated directory.

The adapter is a task and a registration — and since #3798 the adapter is a
PLUGIN of this repository (`singularity.pkl`, `build-logic/pkl`), applied by
`:shared`. The behaviour below is the behaviour it has; where it lives is
another decision (ADR
`docs/decisions/2026-12-20-the-pkl-codegen-is-a-gradle-plugin.md`):

1. a build-time configuration that holds `org.pkl-lang:pkl-tools`, pinned in
   `gradle/libs.versions.toml` — a build-time dependency of the TASK, never of a
   compilation;
2. `generateAppConfig`, a `JavaExec` that runs the official generator over
   `config/app-config/*.pkl`, with the configuration modules and the tool jar
   declared as its inputs and the generated directory as its output, running from the
   root of the checkout with relative paths;
3. the registration of the generated directory as a source directory of the COMMON
   source set of `:shared`, so both targets compile the same configuration.

The task is `@CacheableTask`, so a build cache entry can restore the generated Kotlin
instead of running the generator again.

**What the generator emits, and what it does not.** The Kotlin code generator emits
TYPES, not values: the generated `Defaults` has a constructor with the right
parameters, and the Pkl module's default values (`System`, `4096`, `15`) are not
materialized anywhere in the Kotlin. The value channel is therefore an open question,
recorded below. The generator also maps some Pkl types to JVM-only types (`Uri` to
`java.net.URI`, `Duration` to `java.time.Duration`, `DataSize`, `BigInt`); a
configuration schema that stays inside `commonMain` must not use them.

### The official Gradle plugin, re-checked against `androidMain` and `jvmMain`

The question "can the official plugin (`id("org.pkl-lang")`) generate for the
Android half and the JVM Desktop half, and can Pkl configure the build itself?" was
asked again after the first spike, so it was measured again on a throwaway project
(a KMP module, an AGP library module and a plain `kotlin("jvm")` module, plugin
`0.33.1`, one `genKotlin` generator over one module):

- The plugin binds the generated Kotlin to a JVM source set. `CodeGenSpec.getSourceSet()`
  is a `Property<org.gradle.api.tasks.SourceSet>`, and the default is resolved through
  `extensions.findByType(SourceSetContainer)` → `"main"`. A Kotlin Multiplatform
  `KotlinSourceSet` (`androidMain`, `jvmMain`) is not that type: it cannot be
  assigned to the property at all.
- In the KMP module the plugin fails at **configuration** time:
  `Could not find a source set for code generator 'genKotlin'. Either apply a JVM
  plugin (e.g. 'java') or set the sourceSet property explicitly.`
- In the AGP library module it fails the same way: AGP exposes no JVM
  `SourceSetContainer` the plugin can bind to, so the `sourceSets["androidMain"]` of
  the recipe does not name a JVM source set.
- In the plain `kotlin("jvm")` module it WORKS: the generator runs and writes the
  generated Kotlin. Two prices are attached to that success:
  1. the classes of a JVM module are not on the classpath of `commonMain`, so the
     Android half and the Desktop half would consume two different artifacts — the
     invariant "one generated directory, both targets compile the same
     configuration" is what dies;
  2. the plugin also writes
     `build/generated/pkl/genKotlin/resources/META-INF/org/pkl/config/java/mapper/classes/*.properties`
     — the `pkl-config-java` object-mapping resource — so the Pkl mapper runtime
     lands on the runtime classpath of the shipped Android and Desktop artifacts.
     That is what the runtime-dependency gate (`check-app-config-runtime-deps.py`)
     forbids, and what the non-goal "a Pkl runtime in any shipped artifact"
     forbids.

So the official **tools** stay — the official generator and the official evaluator,
driven by a thin adapter of ours — and the official **plugin** is rejected: it
requires a JVM source set this build does not have, and it buys a runtime dependency
that must not be shipped.

**The build-configuration scenario.** The plugin's `evaluators` block can evaluate a
Pkl module to JSON, so "Pkl configures the build" is technically possible. It is not
adopted, for three reasons: the value would have to be read at configuration time,
which forces an eager CLI call inside the configuration phase; the plugin's spec
exposes `allowedModules`, `allowedResources` and `environmentVariables` as plain
inputs and enforces none of this decision's environment contract (the allowlist
file, the classification refusal, the redaction of diagnostics), which stays in
the Pkl codegen plugin (`build-logic/pkl`); and the taxonomy above leaves the toolchain to its
tool-native owners (`gradle/libs.versions.toml`, `mise.toml`, `hk.pkl`) — a
build-configuration channel is a different owner question and is not part of this
decision.

### The value channel

The official generator emits TYPES. The values a module declares are materialized
nowhere, and the spike left that open. Three ways were compared, and the trade-off
they differ on is the same one: **where does a malformed or missing value fail — at
build time or at runtime.**

| Option | What it costs | Verdict |
| --- | --- | --- |
| **A. Evaluate to JSON at build time, read it with kotlinx.serialization at runtime** | The JSON becomes a packaged resource on both targets; `commonMain` needs an expect/actual port to read it; a value that is wrong fails when the app starts, not when the build runs; and the resource is a second copy of the value that can drift from the code that reads it. | **Rejected.** It moves a build-time failure to a runtime failure and packages a resource for values that are known when the artifact is built. |
| **B. Evaluate to JSON at build time, turn it into Kotlin value declarations** | One more program in the pipeline, and that program is code somebody maintains. | **Chosen.** The failure stays at build time, the output is plain Kotlin that `commonMain` compiles for both targets, and the values are `const` — nothing is packaged and nothing is parsed at runtime. |
| **C. The values stay in Kotlin, only the SHAPE moves to Pkl** | The duplicated declaration stays: `gpt-4o-mini` in two files, `https://api.openai.com/v1` in three. | **Rejected.** It is the spike's state, and the inventory above calls that duplication the defect Pkl is here to remove. |

The chosen channel is three tasks and one small adapter:

1. `generateAppConfig` runs the official Kotlin generator and writes the TYPES.
2. `evaluateAppConfig` runs the official evaluator and writes the evaluated module as
   JSON — the VALUES.
3. `generateAppConfigValues` runs the value channel of the Pkl codegen plugin, which reads the JSON
   and the generated types and writes ONE Kotlin file: a constant per scalar property,
   and one instance of the generated root type.

The adapter reads the GENERATED TYPES and not the Pkl source: the shape comes from the
official generator and the values come from the official evaluation, so the adapter
holds no Pkl semantics of its own. It refuses what it cannot represent faithfully — a
collection, a mapping, an enum, a required property the evaluation does not carry —
and it names the property it refused. An absent optional value is `null`, not `""`:
Pkl's JSON output omits an absent property, and a channel that turned that into an
empty string would coerce "no value" into a fake one. The constant name is derived
from the property path (`llm.defaultModelId` → `LLM_DEFAULT_MODEL_ID`), so a rename in
the schema renames the constant and the two cannot drift apart silently.

An absent optional NESTED object is `null` too, and the reason is the same: the
absence of a value is not an empty object, and a channel that materialized one would
carry a value the module never declared. A nested property whose value has another
shape — a string where an object belongs — is refused by its FULL property path
(`llm.custom`), because the reader of the failure has to know which value of which
property is wrong. A required nested property that the evaluation does not carry stays
a refusal, exactly like a required scalar.

The values are consumed by production `commonMain` code: `OpenAiConfig.DEFAULT_MODEL`,
`SettingsDefaults.Ai.MODEL`, `SettingsDefaults.Ai.BASE_URL` and the per-provider default
base URLs of `LlmProvider` read the generated constants. There is no hand-written
mirror, and `AppConfigSourceTest` reads the Pkl module and asserts that the values the
application consumes are the ones the schema declares — a Kotlin literal that drifts
from the schema fails a test rather than shipping. `AppConfigMirrorTest` is the other
half of that guard: it scans the production sources for a literal of a configured
value, so a copy that is ADDED fails a test rather than shipping.

### The environment contract

The evaluation is the one place where the build touches the outside world, and the
rules about WHAT it may touch live in ONE program: the Pkl codegen plugin.
Both Gradle tasks run it, the policy fixtures run it, and a rule that lives in one
place and is executed by one program cannot drift from the program that applies it.

- The evaluation starts with a **sanitized environment**: the approved variables and
  nothing else — no `PATH`, no `HOME`, no variable of the shell that started the
  build. Pkl's `env:` reader can only read what is there, so an ambient value is
  unreachable even by accident.
- The approved names are **declared in the repository**, in
  `config/app-config/approved-environment.tsv` — not in a build property. A name
  nobody reviewed is a name nobody read.
- Every approved name carries a **classification**: `public-identifier` or
  `publishable-client-config`. A name classified `secret` is refused outright, and a
  name with an unknown classification is refused too: an unknown classification is not
  a public value until somebody says it is.
- The allowlist names **three reviewed variables** (#3668): `SUPABASE_URL`,
  `SUPABASE_ANON_KEY` and `GOOGLE_CLIENT_ID`. They are the build-time
  configuration of the application, and they are here because the Pkl modules
  declare the SHAPE of that configuration — a shape that is not read cannot be
  validated. A name that is not in the file is still not readable, and a name that
  is classified `secret` is still refused outright.
- **An approved variable that is NOT set is passed as an EMPTY value.** Pkl's
  `read("env:NAME")` is a FAILING read when the variable is not there, and a
  module cannot catch a failure — so the empty value is what lets a module declare
  an OPTIONAL value, and the module is what says what an empty value means.
- **A PUBLISHABLE key is the one value the shape scan lets through.** The anon
  key and the service-role key of a Supabase project are both JSON web tokens, so
  the shape alone cannot tell them apart — the payload can. A token that claims the
  `anon` role is the publishable key and it ships in every copy of the app; a token
  that claims any other role — or none — is refused, whatever the classification
  says.
- **The NEW format of the Supabase keys says the same thing in the shape of the key.**
  `sb_publishable_…` is the publishable key of a project and ships; `sb_secret_…` is
  the secret key of the same project and never ships. The shape scan knows both, and
  the secret one is refused wherever the other secrets are refused: in the value of an
  approved variable, in a declaration of a module, and in the evaluated configuration.
  The classification does not excuse it — a variable that is classified as the
  publishable key and carries the secret one is exactly the case where the
  classification lies.
- The **resource schemes** are restricted to `env:` and to the one property Pkl's own
  renderer reads (`prop:pkl.outputFormat`); the **module schemes** are restricted to
  `file:`, and the root directory is the configuration directory. A package module, a
  network module, an arbitrary system property and a file outside the root are all
  refused — and the refusal happens before any network is touched.
- `--no-project` is always passed: a `PklProject` file above the checkout cannot change
  what the module means.
- **The root directory is a boundary Pkl 0.33.1 enforces, and the enforcement is
  measured rather than assumed.** An import of a Pkl module outside the root
  directory is refused ("Refusing to load module ... because it is not within the
  root directory"), and so is an import that names a symlink INSIDE the root and
  points at a module outside it: Pkl resolves the real path, and the refusal is the
  same one. The positive control is there too — an import that stays inside the root
  resolves and evaluates. The three are fixtures of the policy check, run against
  the evaluation AND against the generation, and the import in every one of them
  USES the type of the imported module: Pkl resolves an import when the module is
  needed, and a fixture that imported a module and never used it would prove
  nothing.
- **Diagnostics never print an environment value**: the values of the approved
  variables are redacted from everything the evaluator writes.
- **The VALUE of an approved variable is checked like a declaration.** The
  classification says what a variable is FOR; it does not make a key-shaped value a
  public identifier. A variable whose value has the shape of a secret (`sk-…`,
  `ghp_…`, `AKIA…`, a PEM private key, a JWT, an `sb_secret_…` key, a long
  hexadecimal blob) is refused
  BEFORE the evaluator starts — the moment the evaluator reads it, the value is in the
  output, in the diagnostics and in the build cache. The refusal names the variable
  and the shape it found, and never the value: a diagnostic that quotes a secret
  would put it into a log, a build scan and a test report. The check is a heuristic on
  the shape of a value, and it is a backstop, not the policy itself.

The allowlist is an **input of the task**, not of the build script: the values are a
`MapProperty` of the task, so a changed value invalidates UP-TO-DATE and the build
cache key. The values are read lazily — at task-graph time, not at configuration time
— so a reused configuration cache entry cannot carry the value of an earlier build.
The allowlist FILE is read through a provider for the same reason: a name that was
read while the build script was evaluated is captured by the configuration cache, and
the variable that the change approved stays invisible.

That claim is PROVEN, not argued: `scripts/check-app-config-env-fingerprint.py` runs
the real task against a TEMPORARY configuration and a TEMPORARY allowlist — the
production allowlist is empty on purpose, and a contract that can only be checked
against an empty list is not a contract — and says what the builds did. A build with
a value runs the evaluation; the next build with the same value does not; a build
with another value runs it again, and the evaluated module carries the new value and
not the old one; a variable that is NOT approved changes nothing; and no build says
the value of an approved variable in its diagnostics.

The policy is not a claim, it is a check: the `checkAppConfigPolicy` task of the Pkl
codegen plugin runs the policy against fixtures that must succeed (a valid module, an approved
variable, the one allowed property, an import that stays inside the configuration
root) and fixtures that must fail (an unapproved variable, a system property, a
package module, a file outside the root, a Pkl module outside the root, a Pkl module
behind a symlink out of the root, an empty endpoint, a missing required value, a
malformed module, a value of the wrong type), and each refusal has to name the thing
it refused. The positive fixtures are what make the negative ones mean something: a
policy that refuses everything would pass every refusal.

### The build-time configuration in Pkl (#3668)

The decision that was reopened is the one this section records: Pkl owns the SHAPE
and the VALIDATION of the build-time configuration, and the build owns the
ACQUISITION of its values. The values themselves stay out of the static defaults,
so nothing about the precedence below changed.

**Why the shape is worth moving.** The Supabase configuration is a pair and the
Google client id is an identifier, and neither of them had a declaration anywhere:
they were two strings in a Gradle file, a reflection lookup, and a system
property. A pair that is half-present was a pair the application had to notice at
runtime. In Pkl the pair is ONE nullable value, and the schema says what a
complete pair is — so a build that supplies half a pair produces no configuration
at all, and a malformed value fails the build with the name of the property
instead of failing at the first request.

**The matrix.** One table, because the whole decision is about which value wins.

| Source | Android | JVM / Desktop | Precedence |
| --- | --- | --- | --- |
| the secure store (the user's own project) | yes | yes | **highest** — the user's choice wins |
| the runtime override (`-Dsingularity.supabase.url=…`, `-Dsingularity.google.clientId=…`) | no | yes | above the build-time value, and only on the JVM: it is what lets a developer point the packaged desktop app at a project without rebuilding it |
| the build-time value (the generated contract) | yes | yes | the fallback of the fallback — it exists so a fresh clone runs |
| nothing | the application asks the user | the application asks the user | — |

**The channels of the build-time value, and their order.** Two channels, one order:

1. the ENVIRONMENT (`SUPABASE_URL`, `SUPABASE_ANON_KEY`, `GOOGLE_CLIENT_ID`) — the
   channel CI and a packager use;
2. the checkout's own `local.properties` (`supabase.url`, `supabase.anonKey`,
   `google.client.id`) — the channel a developer uses.

The environment wins, because a build that says what it wants says it louder than
a file that says what it usually wants. The keys of the second channel are declared
in the fourth column of the allowlist file, so the two channels cannot drift apart.

**The format of the checkout's own file.** `local.properties` is read as a Java
PROPERTIES file — with `java.util.Properties`, the parser the Android plugin and
every other tool of the ecosystem reads it with. The format has more than one
spelling of a pair (`key=value`, `key: value`, `key value`), it has escaped
characters, and it has continued lines. A parser that knows `=` and nothing else
reads a SUBSET of the format, and the entries it does not read are values the
build silently does not have — a build that runs against a configuration its author
did not write, with nothing in the log to say so. A file the standard parser
refuses is a FAILED build and not an empty configuration: an empty configuration
is a build that runs against something nobody wrote.

The channel can be pointed at another file with the `appConfig.localProperties`
property — the same way the allowlist and the configuration directory are pointed
elsewhere. A check that proves what the channel reads cannot use the checkout's own
file: it would have to write to it, and a check that writes to the file of the
developer who runs it breaks that developer's checkout.

**The values of the checkout's file are trimmed.** The parser of the format keeps
the spaces at the end of a value, and a value with a space at the end of it is not
the value it looks like: a `supabase.url` with a space at the end of the line is a URL
with a space at the end of it. The build script that read the file before this one
removed those spaces, and the channel removes them too — the trim belongs to the
channel, and not to the parser of the format, because the parser of the format is the
JDK's.

**An EMPTY environment variable is not an answer.** The environment wins over the
file, but a variable that is set to nothing says nothing: a channel that took it as
the answer would drop a value the checkout does carry. The rule is the same for
every variable — the environment when it says something, the file when it says
something, and nothing at all when neither does. A variable that is set to
something WRONG is the answer, even so: a wrong value fails the validation loudly,
and a fallback would hide it.

**What the evaluation may read.** Exactly the approved names, and nothing else: the
evaluator runs with a sanitized environment that holds the approved names and no
PATH, no HOME and no variable of the shell that started the build. The values are
a `MapProperty` of the task, so a changed value invalidates UP-TO-DATE and the
build cache key — and the fingerprint gate proves it.

**What was removed, and what was kept.** The `BuildConfig` fields (`SUPABASE_URL`,
`SUPABASE_ANON_KEY`, `GOOGLE_CLIENT_ID`) and the reflective reads of them are GONE:
the generated contract replaced their responsibility, and the reflection existed only
because `:shared` compiles before `:androidApp` has generated its `BuildConfig`. The
platform adapters are KEPT, because they still own something the generated contract
cannot: the runtime override of the JVM.

**The rollback boundary.** Everything this decision adds is build-time: the two
Pkl modules, the allowlist entries, the channel that reads `local.properties`, and
the generated contract. Rolling it back is removing those and restoring the
`BuildConfig` fields — one commit, and no runtime artifact, no persisted value and
no protocol is involved, because nothing the channel produces is ever stored. The
user's own project keeps winning either way, and the desktop application keeps
asking the user for a project when no build supplied one.

### The shape of a secret, and the shape of the generated tree

Two refusals and one cleanup were added to the policy after the migration, because
the migration is what made them reachable.

- **A declaration that LOOKS like a secret is refused before the evaluation.** The
  allowlist refuses a variable that is *classified* as a secret, but a secret can
  also arrive as a literal inside a Pkl module: a property named `apiKey`, or a
  property that holds a value shaped like a key (`sk-…`, `ghp_…`, `AKIA…`, a PEM
  private key, a JWT, a long hexadecimal blob). Such a declaration is refused BEFORE
  the evaluation runs, because an evaluation that read it has already put it into the
  output, into the build cache and into the diagnostics. The shape is the evidence,
  and a PUBLIC identifier — a client id, a project id — is neither a secret name nor
  a secret shape, and stays. The check reads the module source; it is a heuristic on
  names and values, and it is a backstop, not the policy itself.
- **The generated tree is emptied before the generator writes into it.** The
  official generator does not clean its output directory: a declaration that was
  removed from the schema leaves its generated Kotlin behind, and stale Kotlin that
  still compiles is a value the application can still use. The tree is emptied first,
  so the output is exactly what the modules declare — and a cleanup that fails is a
  FAILURE, not a warning, because a half-cleaned tree is a silent second source of
  truth.
- **A failed generation leaves no Kotlin behind.** The cleanup happens before the
  generator runs, so a generator that fails leaves an empty tree rather than the
  output of the previous build.
- **The cleanup of the generated resources is CHECKED, and a cleanup that fails is a
  FAILURE.** The official generator writes a Java-mapper properties file next to the
  Kotlin, and its content carries the time of the run: a task that reports success
  while its output holds that file publishes a result it did not produce, and the
  next build compares a different tree and rebuilds for ever. The removal is
  verified — the directory has to be GONE — and the task fails when it is not. The
  failure of the GENERATION is not masked by this one: the cleanup runs only when
  the generation succeeded.
- **The value channel cleans its output too.** The channel writes one Kotlin file
  into the values directory, and it empties the directory first: the Kotlin of a
  class that was removed still compiles, and the Kotlin of a package that was
  renamed still says what the configuration said before. The content is rendered
  BEFORE the tree is emptied, so a rendering that fails leaves the previous output
  alone, and the file that was written is checked to exist afterwards.
- **Two properties that want the same constant name are REFUSED.** The name of a
  constant is derived from the path of the property that holds the value, and two
  different paths can want one name: `foo.barBaz` and `fooBar.baz` both say
  `FOO_BAR_BAZ`. One of the two values would then be lost without a word about it —
  the second write of the name overwrites the first. The channel stops instead, and
  the diagnostic names both paths and the name they want. The name is not fixed
  with a suffix: a suffix hides the ambiguity behind a name nobody asked for.
- **A generation that wrote SOME of the Kotlin is not a generation.** After the
  generator ran, the policy script checks that every module of the configuration
  produced its class; a missing class is a value the application can no longer
  read, and a build that accepted it would compile a configuration that is not the
  one the schema declares.
- **The stale output is proven, not asserted.** The policy check runs TWO
  generations against the same tree: the second one after the module was removed
  and replaced by another one, in another package. The Kotlin of the removed module
  and the directory of its package have to be gone — the Kotlin of a declaration
  that was removed still compiles, and a renamed package leaves a directory behind
  that a compiler reads.

### The mirror guard

"Pkl is the only editable source" is a claim, and a claim needs a gate. The
generated constants are in `commonMain`, and the application reads them — but a
hand-written literal of the same value, anywhere in production code, is a second
source of truth that wins the moment the Pkl value changes.

`AppConfigMirrorTest` reads the Pkl module, takes the string values it declares and
scans the production sources for them, with the comments stripped: a value that a
comment mentions is documentation, not a copy. The finding names the file and the
line.

The comments are stripped by the repository's own Kotlin lexer
(`shared/src/jvmTest/.../arch/KotlinText.kt`) and not by a regular expression. The
distinction is the whole point of the guard: a value that a comment mentions is
documentation, but a value that a STRING holds is a copy of the configuration — and
`//` inside a URL is not a comment. A stripper that reads `//` as the start of a
comment loses the very line it has to find, so the gate passes on a tree that
duplicates the endpoint. The lexer keeps the contents of the string literals, of the
raw strings and of the character literals, removes the line comments and the nested
block comments, and keeps the line numbers, so the finding still names the line the
reader has to look at.

The scan reaches EVERY production source root, and the test says so: `commonMain`,
`androidMain`, `jvmMain`, `jvmAndroidMain`, the Android application and the desktop
application. A root that does not exist, or that holds no Kotlin, fails the test — a
scan that reaches nothing is a scan that passes by accident.

One file is exempt, and the exemption is a decision rather than an accident:
`core/llm/KnownModels.kt` is a CATALOG of the model identifiers the providers offer
— the ids Koog needs in order to talk to a provider — and not a copy of the
configured default. The catalog is a different thing that happens to share a string
with the configuration; `resolveModel` maps a user-facing id onto it. The exemption
is NARROW on purpose: it covers the model identifiers and nothing else. An endpoint
in the catalog is a copy of the configuration like any other, and the catalog is not a
place for one.

### The production schema

The production schema is a TREE of modules, and the tree carries one module per
section:

- `config/app-config/AppConfig.pkl` — the ROOT module. It composes the sections and
  declares nothing else;
- `config/app-config/parts/Llm.pkl` — the language-model defaults: the default model
  id and the three provider endpoints.

A section is a module of its own because the generator writes ONE Kotlin file per
module. A section that lives inside the root module becomes a nested class of the
root class; a section that is a module of its own becomes a class of its own, in the
same package. The second shape is the one that grows: a configuration with a second
section grows a second module under `parts/`, and the root module imports it.

The root module imports the section module, and the import is resolved INSIDE the
configuration root — see the filesystem policy below.

The schema carries the approved inventory only: the default model id and the
provider endpoints of the LLM defaults. The provider ids and the persisted
identifiers stay in their Kotlin compatibility contract.

**Every endpoint is constrained to a non-empty value.** The default model id and
the three endpoints are declared as `String(length > 0)`, so an empty endpoint
fails the evaluation with the name of the property instead of reaching the
application as a default that cannot be called. The constraint is in the schema, and
the schema is the only place that can refuse it.

**The custom endpoint is NOT in the schema.** The endpoint of a custom provider is
the USER's own value: it belongs to the user settings, next to the model and the key,
and a static default for it would be a value nobody wrote. `LlmProvider.CUSTOM`
therefore keeps the empty string this contract has always meant by "the user's own
endpoint" — an explicit representation of the absence of a static endpoint, not a
value the configuration carries. The channel still carries optional values, and the
value-channel suite proves it with a schema of its own, without putting a fictitious
field into the production configuration.

The schema is in its own directory, apart from `hk.pkl` and the tool-native
configuration, and the directory is a **production input** of `:shared`: the build
evaluates it, generates Kotlin from it, and `commonMain` compiles the result. Both
the local selector (`scripts/changed-modules.py`, `scripts/test-impact-map.py`) and
CI's path filter route a change under it to the consumers of it — the tree checks
still run for it, and the module coverage is not bought with the gate coverage.

The OWNER of a path is declared in the same place, and it is one fact read in two
places: `config/app-config/**` is owned by `:shared`. The directory lives outside
every module directory, so without that mapping a change of the configuration owns
NO module — and the auto-fix run, which follows the owners, corrects nothing and reads
as a tree nobody touched. The mapping is not a build configuration change either: a
configuration edit is an input of ONE consumer, not of every module, and the auto-fix
run stays on that module.

### Versions and compatibility evidence

Every version involved in the spike, with the place it is pinned and what it is
for:

| Tool | Version | Pinned in | Role |
|---|---|---|---|
| Pkl CLI | `0.28.2` | `mise.toml` | Evaluates `hk.pkl` — the hook orchestrator. Unrelated to the application configuration. |
| Pkl Gradle plugin (`org.pkl-lang` / `pkl-gradle`) | `0.33.1` | evaluated, **not adopted** | The official plugin. Rejected for the structural reasons above. |
| Pkl code generator (`org.pkl-lang:pkl-tools`) | `0.33.1` | `gradle/libs.versions.toml` | The generator that writes the application configuration. |
| Gradle | `9.9.1` | `gradle/wrapper/gradle-wrapper.properties` | The build that runs the generator task. |
| Kotlin | `2.4.10` | `gradle/libs.versions.toml` | Compiles the generated Kotlin. |
| AGP | `9.5.1` | `gradle/libs.versions.toml` | The Android target. |

The toolchain is Gradle `9.9.1` on Kotlin `2.4.10` and AGP `9.5.1`, with
`jvmTarget = JvmTarget.JVM_11` for the JVM targets. The generated Kotlin is plain
Kotlin with no language-feature above the project's own level, so it compiles on
both targets — Android and JVM Desktop — under that toolchain; the proof module
compiles for `commonMain` in both.

**The generator runs on the build's JVM, and it needs Java 17 or newer.** The
class file of `org.pkl.codegen.kotlin.Main` in `pkl-tools` `0.33.1` has major
version `61`, i.e. Java 17 bytecode. The Gradle daemon that runs the task is on
the Azul JDK `21`, so the requirement is met with three major versions to spare.
The generator is a **build-time tool**: it is on the classpath of one task and on
the classpath of no compilation and no runtime — `pkl-lang` does not appear in
the Android, JVM or Desktop dependency graphs at all.

**Why `pkl-tools` and not `pkl-codegen-kotlin`.** Both artifacts exist for
`0.33.1` and both ship `org.pkl.codegen.kotlin.Main`; the choice is a trade-off
and it is recorded here so that it can be revisited with the numbers in hand:

- `org.pkl-lang:pkl-codegen-kotlin` `0.33.1` is 45 KB and pulls the evaluator
  `org.pkl-lang:pkl-core` `0.33.1` (3.8 MB) plus `pkl-commons-cli`,
  `pkl-commons`, KotlinPoet and `kotlin-stdlib`/`kotlin-reflect` `2.2.21`
  transitively — about 6 MB in total, but with a dependency graph that has to be
  resolved against the project's own Kotlin `2.4.10`, and with the evaluator's
  runtime resources split across several jars.
- `org.pkl-lang:pkl-tools` `0.33.1` is the officially published fat jar: the
  POM declares **no dependencies at all**, and the jar contains `pkl-cli`,
  `pkl-codegen-kotlin`, `pkl-core` and their shaded third-party code in one
  file. 31 MB instead of 6 MB, downloaded once and cached.

The fat jar is chosen because a single artifact is a single version: the
evaluator and the generator cannot drift apart, there is no dependency graph to
resolve against the project's Kotlin, and the task's classpath cannot be broken
by a transitive version conflict. The cost is a larger one-time download, paid
once and then served from the Gradle cache. The smaller artifact remains a
reasonable alternative if the download ever matters more than the single
version.

### Migration order

Each step is one commit, and each step builds on its own. A step that is not finished
does not start the next one.

1. **The integration, with a proof module.** The adapter, the generator, the
   `commonMain` registration and one Pkl module that exercises the shapes a
   configuration needs — nested objects, enums, collections, optional values,
   validation constraints — plus a consumer in `commonMain` and a test in
   `commonTest`. Nothing is migrated yet; the schema is a proof, not a product
   schema. (This is #3665, and this change.)
2. **The value channel.** Decide how a default VALUE reaches the application, given
   that the official generator emits types only. Until this is decided, step 3 cannot
   start.
3. **The first real migration: the LLM defaults.** `DEFAULT_MODEL`,
   `SettingsDefaults.Ai.MODEL`, `SettingsDefaults.Ai.BASE_URL` and the
   `LlmProvider.defaultBaseUrl` values become ONE declaration. The change is
   behaviour-preserving: the same strings, the same fallbacks, the same tests.
4. **The second real migration: the remaining static defaults**, if any remain after
   the inventory is re-read against the code.
5. **Nothing else.** The excluded rows stay excluded.

### Rollback

- Steps 1 and 2 are additive. Rolling them back is deleting the adapter and the
  proof module: no application behaviour depends on them, because the proof module
  is not read by any production code path.
- Steps 3 and 4 change where a value is DECLARED, never what it is. The rollback of
  step 3 is the commit that introduced it: the generated API goes away and the two
  Kotlin constants come back with the strings they had. The tests that pin the
  values are the guard — they fail on the rollback commit if a value moved.
- **The rollback boundary of the value channel.** The channel is a BUILD-TIME
  program: the evaluator, the generator and the adapter. Reverting it removes a
  build step and nothing else — no runtime artifact, no persisted data, no protocol
  and no user setting is involved, because nothing the channel produces is ever
  stored. The boundary is therefore the same as the boundary of the values
  themselves: as long as the constants in the generated file hold the same strings,
  a rollback is invisible to the user. The one boundary that is NOT crossed is the
  schema: a value that a Pkl module declares and a Kotlin literal does not has to be
  moved back by hand, and the source test is what says so.
- The migration is deliberately one value per commit, so that a rollback is one
  `git revert` and not an archaeology.

### Non-goals

- Migrating the toolchain: `gradle/libs.versions.toml`, `mise.toml`, `hk.pkl` and
  the tool-native configuration files keep their owners.
- Migrating environment inputs into the STATIC defaults. The Supabase and Google
  values are read at build time from a checkout, an environment or an installation;
  there is nothing static to migrate, and their precedence is a decision, not a
  default. What moved is their SHAPE (#3668), and not their values.
- Migrating user settings, secrets, the Room schema version, the backup payload
  version or the sync protocol version.
- Migrating the remote configuration: the server owns it, and the local copy is a
  cache of what the server said.
- Runtime Pkl evaluation, and a Pkl runtime in any shipped artifact.
- A general code generator, a fork of Pkl, or a replacement Gradle plugin.

### Unresolved questions

- **The value channel — RESOLVED.** The official Kotlin code generator emits types
  only, and the channel that carries the values is decided above: build-time
  evaluation to JSON, turned into Kotlin value declarations by a small adapter. The
  rejected alternatives are recorded there with their reasons.
- **Whether the schema is worth its own module.** RESOLVED for the first real
  migration: the schema is a TREE, and one module per section. The root module
  declares `module com.singularity.todo.core.config.AppConfig` and composes the
  sections; a section is a module of its own under `parts/`, and the package naming
  follows the module name, which the generator derives. The policy check proves that
  a nested import inside the configuration root is resolved and materialized.
- **Whether the environment inputs should ever be Pkl modules with defaults.**
  RESOLVED for the shape, and not for the values (#3668): the Supabase and the
  Google modules declare what a build-time configuration IS, and the values arrive
  through the reviewed names of the allowlist. What is still open is whether a
  DEFAULT for those values ever makes sense — and it does not, because a default
  for a per-checkout value is a value the tree would own and the tree does not
  own it.
- **Whether `hk.pkl` and the application configuration should share a Pkl version.**
  Today they do not (`0.28.2` for the CLI, `0.33.1` for the generator), and the
  decision is that they do not have to. If the two ever converge, the CLI version in
  `mise.toml` moves with the CLI, not with the application schema.

## Rationale

**A category per declaration is what makes the question answerable.** Should this be
in Pkl is unanswerable on its own — the answer depends on what kind of thing it is.
The category says what owns it, and the owner says what happens to it. The inventory
is then not a list of opinions but a list of classifications.

**The exclusions are the point of the exercise.** A blanket migration would have
moved the Room schema version and the sync protocol version into a generated
configuration — and both are promises to data that already exists in the field. A
configuration that a build regenerates is the wrong owner for a promise that a
previous build made to a user.

**The user settings and the secrets are not configuration at all.** They are values
the user owns, in storage the user controls. Generating a *default* for them is
reasonable; generating the *value* is impossible (and for the secrets, wrong).

**The environment inputs keep their precedence because their precedence is a security
decision.** Supabase prefers the user's project over the developer's leftover;
Google prefers the user's project over the packager's. Both were decided with a
reason attached, and a static default would have replaced those reasons with a
number. Moving their SHAPE into Pkl did not move that decision: the schema says
what a complete configuration is, and the precedence stays where it was.

**The official generator without the official plugin is the narrowest thing that
works.** The plugin's only incompatible requirement is a JVM `SourceSet`, and every
way of giving it one is refused by this build: the Kotlin Multiplatform plugin
refuses the `java` plugin, and the source roots inventory refuses a Java module.
Driving the official generator directly costs one task and one registration, and it
keeps the generated code official — no fork, no general generator, no second
implementation of Pkl's semantics.

**The proof module is a proof, not a schema.** It exists to answer can the official
generator produce commonMain-compatible Kotlin, and it exercises exactly the shapes a
configuration needs. The production schema is a separate change (#3666), and the
proof module is replaced by it rather than grown into it.

**Every acceptance claim of the spike was measured, not argued.** Two clean builds
produce byte-identical generated files; the second invocation is UP-TO-DATE; a build
cache entry restores the output (FROM-CACHE); the configuration cache entry is
reused; a checkout copied to a different path generates the same files; and
`:shared`'s runtime dependency graphs contain no Pkl artifact.

## Consequences

- The repository has ONE written answer to who owns this value, and the answer is
  per category rather than per file.
- The version catalog and `hk.pkl` keep their ownership. `hk.pkl` remains a Pkl
  file, evaluated by the CLI that `mise.toml` pins; the application configuration is
  a different Pkl corpus, with its own pinned version, generated by the official
  Kotlin code generator.
- A migration step is small, is one commit, and is reversible by one revert. The
  first real migration is one value group (the LLM defaults) rather than a sweep.
- The generated configuration lives under `build/` and is never committed. A clean
  checkout builds it from the Pkl modules, and two checkouts produce the same
  Kotlin.
- The Pkl tools are a build-time dependency of one task. They do not enter the
  Android or the Desktop runtime dependency graph.
- The generated tree is emptied before every generation, so a declaration that was
  removed leaves no Kotlin behind, and a generation that fails leaves an empty tree.
- A copy of a configured value in production code fails `AppConfigMirrorTest`. The
  Pkl module is the only editable source, and the gate says so in both directions:
  a value that drifts fails `AppConfigSourceTest`, and a copy that is added fails
  `AppConfigMirrorTest`.
- The mirror guard reads the sources with the repository's own Kotlin lexer, so a
  value inside a string literal is FOUND and a value inside a comment is not — and
  the `//` of a URL is not a comment. The scan reaches every production source root,
  and the guard fails when one of them does not exist or holds no Kotlin.
- An approved environment variable whose VALUE has the shape of a secret is refused
  before the evaluator starts, and the refusal names the variable and the shape
  without ever printing the value. The publishable Supabase key is the one value
  the scan lets through, and only when the payload of the token claims the `anon`
  role — the service-role key of the same project is refused.
- The build-time configuration of the application is ONE generated contract that
  both platforms read, and the pair rule of the Supabase configuration lives in
  the schema: a build that supplies half a pair supplies nothing. The `BuildConfig`
  fields and the reflection that read them are gone, and the JVM runtime override
  is kept — it is the one thing the platform still owns.
- The production schema (`config/app-config/AppConfig.pkl` plus its sections)
  replaced the proof module. It is a real module in the tree, and it compiles on both
  targets, so a change to the integration breaks a build rather than a document.
- The endpoints of the LLM defaults are constrained in the schema, so an empty one
  fails the evaluation instead of reaching the application. The custom endpoint stays
  out of the schema: it is the user's own value, and it lives with the other user
  settings.
- The application configuration is an input of ONE module, and the tooling says
  so: the auto-fix run corrects the module that consumes the configuration, not
  every module of the repository. The same holds for the build file of a module.
  A change of the DETEKT configuration still reaches every module — that is the
  one that changes the findings of all of them.
- The value channel is unresolved, and it is the one thing that decides whether the
  Pkl route is worth its cost. It is stated as an open question rather than hidden
  behind a default.

## Links

- #3663 (epic), #3664 (this inventory), #3665 (the spike whose outcome this decision records)
- `config/app-config/AppConfig.pkl` — the ROOT module of the production schema
- `config/app-config/parts/Llm.pkl` — the language-model section of the production schema
- `config/app-config/parts/Supabase.pkl`, `config/app-config/parts/Google.pkl` — the build-time sections of the production schema (#3668)
- `config/test-fixtures/app-config/` — the fixtures of the policy check: the nested import, the out-of-root module, the symlink escape, the empty endpoint, the two-generation sequence
- `scripts/check-app-config-env-fingerprint.py` — the gate that proves the fingerprint of the approved environment
- `build-logic/pkl/` — the adapter as a plugin (`singularity.pkl`): the `pklCodegen` DSL, the `generateAppConfig` task, the `commonMain` registration, the policy and its scenarios — and `shared/build.gradle.kts`, which applies it
- `gradle/libs.versions.toml` — the pinned Pkl version and the `pkl-tools` alias
- `shared/src/commonMain/kotlin/com/singularity/todo/core/llm/OpenAiConfig.kt`, `core/settings/SettingsDefaults.kt`, `core/llm/LlmProvider.kt` — the duplicated LLM defaults
- `shared/src/commonMain/kotlin/com/singularity/todo/core/auth/SupabaseConfig.kt`, `shared/src/androidMain/.../SupabaseConfig.android.kt`, `shared/src/jvmMain/.../SupabaseConfig.jvm.kt` — the Supabase precedence
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendarSync/auth/GoogleClientIdConfig.kt`, `shared/src/androidMain/.../GoogleClientIdConfig.android.kt`, `shared/src/jvmMain/.../GoogleClientIdConfig.jvm.kt` — the Google precedence
- `core-database/src/commonMain/kotlin/com/singularity/todo/core/database/AppDatabase.kt`, `core/backup/BackupFormat.kt`, `core/sync/SyncContract.kt` — the excluded compatibility contracts
- `hk.pkl`, `mise.toml`, `config/detekt/detekt.yml` — the configuration that keeps its owner

## Supplement (2026-12-28) — the allowlist is gone, the declaration is in the build script

The allowlist of the approved environment (`config/app-config/approved-environment.tsv`)
is deleted, together with its parser, its classification of the variables and the
fingerprint gate that proved it. The environment inputs of the generation are a literal
map in `shared/build.gradle.kts` (`appConfigEnvironmentInputs`), handed to the external
plugin through the `environment` property of the registration — the contract of the
plugin, unchanged.

The boundary this decision drew stands: the evaluation starts with a **sanitized
environment** — the declared variables and nothing else — and a value that has the
shape of a secret is refused before the evaluator starts, with the refusal naming the
variable and the shape and never the value. What is gone is the second policy of the
application — the classification of the names — and with it the second answer to the
question "what may this read".

The decision that says so is ADR
[`2026-12-28-the-appconfig-environment-inputs-are-declared-explicitly.md`](2026-12-28-the-appconfig-environment-inputs-are-declared-explicitly.md).
