---
title: One local Gradle slot pool and fresh test evidence
status: open
date: 2026-12-21
tags: [gradle, build, concurrency, worktrees, testing, evidence]
issue: '#3829, #3830, #3633'
---

## Context

The Gradle wrapper used the `heavy` default pool when the executable was on PATH.
On the 16-core development host that pool had four slots, and `TMPDIR` could
change its location. Generic `HEAVY_HELD` also suppressed the Gradle guard, even
when the outer command belonged to an unrelated pool or could run on timeout.
Several local scripts invoked `gradlew` directly. The Gradle status recipe in
`.just/gradle/` reported the obsolete Python slot pool, and the root justfile
did not register the module.

The existing shared Build Cache design has a private daemon registry and private
per-version Configuration Cache keystore. Compilation cache reuse was measured
in October and November, but the home-layout tests only checked filesystem links.
The root build excludes `Test` tasks from the Build Cache because their reports
support fresh execution evidence. The count gate previously treated `FROM-CACHE`
as a freshness exemption, although restoring files cannot prove execution.

## Idea

One named `heavy` pool can bound all local Gradle commands. Separate pools for
tests and lighter Gradle work would allow their limits to add up even though
both compete for CPU and RAM. The general-purpose heavy pool serves non-Gradle
commands and advisory hook timeouts. Prove the accepted cache topology with a
small independent Gradle project, and audit actual Test tasks for eligibility.

## Decision

- `gw` selects `heavy` 0.1.2's `singularity-gradle` pool with two slots, an
  explicit 1800-second wait and `--on-timeout fail`. The directory is
  `/tmp/singularity-heavy-<uid>` (mode 0700, owned by the invoking user),
  independent of the worktree, `HOME`, `TMPDIR` and other heavy defaults.
  Missing or unusable heavy fails before Gradle starts.
- The POSIX `gradlew` delegates to `gw` for local CLI builds. Preserve the
  small delegation patch when regenerating the wrapper. `GW_SKIP_HEAVY=1`
  is the visible isolated-diagnostics opt-out. An explicit Gradle user home
  controls the home layout. Otherwise the existing setup script creates it.
  A nested call in a different worktree replaces an automatically selected
  parent or direnv home with the nested worktree's own private home. Failed home setup
  stops the invocation before Gradle can use the default shared home.
- A nested invocation inherits the slot acquired by `gw`. A generic outer
  heavy marker cannot grant a Gradle slot. CI uses its workflow concurrency.
- `just gradle::status` and `./gw --heavy-status` inspect the authoritative
  pool. `just gradle::status` also prints the existing daemon/RSS diagnostic.
  The slot pool in `scripts/gradle-slot.py` is legacy and identifies itself as such.
- Every root-build `Test` task has a named `doNotCacheIf` condition for the
  execution-evidence contract. Population and tags are explicit task inputs
  because the manifest records them even when effective filters are the same.
  The count gate rejects restored test reports when given the Gradle log and
  bounds freshness by the recorded execution time when a manifest is present.
  A manifest in a task's report directory identifies custom Test task names
  that are outside the historical floors and conventional task-name patterns.
  The fallback name pattern is restricted to task names ending with `Test` or
  `Tests` and excludes a whole camelCase `compile` or `generate` segment
  anywhere in the name (including AGP's `javaPreCompile<Variant>UnitTest`), so
  compile/codegen cache hits cannot be mistaken for test execution evidence
  while a compiler suite such as `compilerTest` remains a test task.
  Local `UP-TO-DATE` reports are usable within the selected age window. A CI
  run still requires reports from within its own `--since` window.
- The generic cache fixture uses the pinned wrapper, temporary shared and
  private homes, strict Configuration Cache and no external dependencies.
  It runs in CI's Gradle-backed detekt lane and the affected/full local
  gate script tests. A second case in the same isolated fixture drives a real
  Gradle `Test` task whose JUnit filters stay empty across `-Ptest.population`
  and `-Ptest.tags` changes, proving `UP-TO-DATE` invalidation, refreshed
  manifest values and a new `finishedAt`.

## Entry point inventory (#3829)

Audited on the 2026-12-21 `dev` base using `gw`, `gradlew`, `check.sh`, `hk.pkl`,
`.just/`, Git-tracked scripts and workflow Gradle invocations.

| Surface | Route and classification |
| --- | --- |
| `check.sh` full, affected, fast, device, `hk check`, `hk run device` | Gradle steps use `./gw` for compile, lint, tests, coverage and assembly. Python steps delegate as below. |
| `just` root aliases, `.just/` recipes | Gradle commands use `./gw` or the Python launchers. `gradle::status` uses `gw --heavy-status`. `stop-all` uses installed distributions for private-daemon stop operations only. |
| `gw`, POSIX `gradlew`, developer commands and agent instructions | Local CLI guard. `gradlew` enters `gw` even when historical instructions or scripts name the standard wrapper. |
| `scripts/test-impact-map.py`, `check-app-config-env-fingerprint.py`, `check-app-config-runtime-deps.py`, `verify-source-roots-configuration-cache.py` | Parameterized launcher. Defaults reach `gw` directly or via POSIX wrapper. CI can choose `gradlew`. |
| `scripts/check-rebase-compiles.py`, `lint-changed.py`, `lint-autofix.py`, `gen-detekt-rule-table.py` | Local compile/lint via `gw`. Scoped lint no longer adds an outer timeout-and-run generic heavy. |
| `scripts/run-android-ui-tests.py`, `run-android-restart-proof.py`, `android-instrumentation.py`, `e2e-shard-plan.py` | Local Gradle build/test calls reach `gw`, including commands emitted by the shard planner. Emulator ownership is separate. Maestro execution does not hold a Gradle slot. |
| Gradle-backed Python fixture tests, CLI and smoke scripts | Local `gw` or POSIX wrapper delegation. The isolated cache fixture copies both launchers. |
| `.githooks/`, pre-commit `hk.pkl` | Cheap staged ktlint and advisory markdown only. Generic heavy may run ktlint on timeout. No Gradle invocation. |
| `.github/workflows/{ci,release,flake,e2e,store-screenshots,codeql,android-device-tests,...}`, `scripts/ci/detekt-auto-fix.py` | CI direct wrapper when `CI` is set. The POSIX wrapper delegates if run locally. |
| Android Studio Gradle Tooling API, separately installed `gradle`, Windows `gradlew.bat`, archived standalone spikes, custom alternate executable | Intentional direct paths outside the POSIX agent launcher. Use the repository CLI for local agent builds on this host. |

## Pinned semaphore contract

`heavy --version` returned 0.1.2. [CLI source at the pinned tag](https://github.com/mokevnin/heavy/blob/v0.1.2/src/main.rs)
checks nesting by equality of `HEAVY_HELD` and the pool name, sets `HEAVY_SLOT`
when acquired, and distinguishes timeout failure (75) from an optional unguarded
run. The default directory is `temp_dir()/heavy` and slots default to one quarter
of the visible cores (at least one). [The pinned pool implementation](https://github.com/mokevnin/heavy/blob/v0.1.2/src/lib.rs)
holds an exclusive file lock in the parent until the child exits. The child does
not inherit the descriptor. SIGINT, SIGTERM and SIGHUP are forwarded and the child
exit status returned. SIGKILL releases the holder's lock immediately, and the tool
cannot forward uncatchable signals. Normal cancellation should signal the
client/holder process group.

`test_gw.py` exercises the real pinned binary with independent worktree stubs,
distinct `TMPDIR` values, overridden pool defaults, nested calls, a failed client,
a timeout and SIGTERM. CI independence and the explicit opt-out are exercised
without heavy on PATH. The test also checks POSIX wrapper delegation.

## Test task inventory (#3830)

Sources are `settings.gradle.kts`, `config/test-profiles.properties`, `hk.pkl`,
`.just/tests/mod.just`, `scripts/test-impact-map.py` and the module build scripts.
The fast/full profiles select the 16 JVM task labels in test-profiles. Affected
selection additionally uses `--tests`. Kover can schedule tests through report
entry points. Explicit local and optional tasks are included below.

Executable rows are Gradle `Test` (including KMP and AGP JVM subclasses) with
JUnit Platform. Common declared inputs are compiled test classes, runtime
production/dependency classpath, filters, JUnit options, JVM launcher and
configured JVM/system properties. Outputs include Gradle XML, HTML and binary
results and the root `run-manifest.properties` (task, filters, population, tags,
executed classes, finish time). Test workers inherit process environment unless
overridden. No row has an audited declaration of every environment-dependent
input or a portable fresh-execution report contract. Each executable row is
`MUST_EXECUTE` for cross-worktree reuse. Local up-to-date checks remain available.

| Task path | Source/classpath, selection, JVM and task-specific inputs | Additional reason and evidence consumers |
| --- | --- | --- |
| `:shared:jvmTest` | KMP commonTest + jvmTest, excludes arch package, tags/CLI filter, JDK 21, 4-fork cap, coroutines agent. Absolute repo/source properties, Room schemas, Maestro, backup/search docs/policy, fixtures, `updateGoldens`, timeout and build-dir props. | Allure, coroutine diagnostics, Kover, count/class/slow floors, flake history. Golden update is a write. |
| `:shared:archTest` | Custom Test sharing jvmTest classes/runtime, arch package filter, JDK 21 and arch fork cap. Relative inputs for platform/domain roots, fixtures, skills, repository-wide Kotlin and Gradle files. | Actual architecture scan, Allure, count/class/slow floors and current-tree evidence. |
| `:shared:testAndroidHostTest` | KMP Android host/common compilation, shared tags policy, native SQLite extraction/library path, Robolectric SDK resolver (Maven mirror/cache), Android runtime. | Host/native and runtime service dependency. Allure, count/class/slow floors and Kover. |
| `:desktopApp:test` | JVM `src/jvmTest`, app runtime, tags and retry case filter, JDK 21, headless, coroutine agent, 4-fork cap, inspector/version/git SHA, `singularity.test.*`, retry and UI dump properties. | Compose/Skiko host harness, step/screenshot artifacts, Allure, count/class/slow floors, Kover and evidence index. |
| `:androidApp:testDebugUnitTest`, `:androidApp:testReleaseUnitTest` (via `:androidApp:test`) | AGP variant JVM tests, app BuildConfig/variant classpath, tags and concurrent JUnit options, JVM target 11. | Variant/config behavior, debug count floor, Kover and evidence index. |
| `:core-domain:jvmTest` | KMP commonTest + JVM runtime, JDK 21, unfiltered. | Required count and coverage evidence even for deterministic domain tests. |
| `:mvi:jvmTest` | KMP commonTest + JVM runtime, JDK 21, unfiltered coroutine tests. | CI profile, execution index and timestamped manifest. |
| `:mvi-consumer:jvmTest`, `:mvi-consumer:testAndroidHostTest` | JVM and Android host/common consumer tests, JDK 21, no tag filter. MVI source root (relative file input) and fixture root properties. | Consumer visibility scan of actual worktree, evidence index. |
| `:spike:protobuf:jvmTest`, `:spike:protobuf:testAndroidHostTest` | KMP JVM/Android host/common test compilation, generated Wire classes, JDK 21, no tag filter. | Required generated-code contract in profile/evidence index. |
| `:adr-core:jvmTest` | KMP JVM ADR tests/runtime, tags. Reads current repository markdown and invokes Python readers using ProcessBuilder/PATH. | Slow floor, XML artifacts, current corpus and interpreter. |
| `:adr-cli:test` | Kotlin JVM tests/runtime, JDK 21, tags, generated version/SHA, filesystem corpus and CLI behavior. | Slow floor, XML artifacts and CLI verdict. |
| `:mcp-server:test` | JVM runtime, JDK 21, tags (one slow E2E test), inspector property, fat JAR dependency/absolute path, Allure working directory. | Spawns actual server, Allure, count/slow floors, Kover and evidence index. |
| `:detekt-rules:test` | JVM tooling tests/runtime, JDK 21, unfiltered. Detekt config and service provider file inputs, heap dump args and task-specific budget. | Actual rule/config wiring, slow scan, module Kover floor and execution index. |
| `:tools:unwritten-properties:test` | JVM tooling tests, JDK 21, unfiltered Kotlin test runtime. | Required profile, execution index and manifest. |
| `:import-cli:test` | JVM importer tests, JDK 21, unfiltered, `synthetic.test.classpath`, subprocess and archive/filesystem fixtures. | Actual subprocess and filesystem publication/failure behavior, XML, manifests. |
| `:pro:testDebugUnitTest`, `:pro:testReleaseUnitTest` (optional `-PwithPro=true`) | AGP variant JVM runtime, JUnit Platform, unfiltered, JVM target 11. | Pro DI/production variant checks and CI matrix verdict. |

`:core-base:jvmTest`, `:core-database:jvmTest`, `:shared-test-fixtures:test`
have no executable test sources on this base. The flag-controlled source-root
and typed Detekt fixture modules exercise compilation/model tasks. There is no
included build-logic test build on this base. Future root Test tasks inherit
the same cache exclusion. Device and Maestro execution have their own evidence
contracts and are outside JVM Build Cache reuse.

Even pure domain/tooling suites produce execution-specific manifests and are
part of the CI evidence surface. There is no `SAFE_TO_CACHE` task and no proposed
`SAFE_AFTER_FIX` exception under the current contract. A future exception needs
an explicit lane accepting replay, complete declared inputs and outputs, and
real cross-home invalidation and report-consumer tests for that task. Cache-hit
invalidation experiments on source, classpath, filters, JVM or external inputs
are conditional on a candidate being permitted to reuse the Build Cache.

## Rationale and measurements

The October measured daemon peak was 5.9 GiB with the 6144 MiB heap. The full
shared suite completed at 1536 MiB per fork. The current build still permits
four such forks, so one heavy invocation can reserve 12 GiB of Java heap before
native RSS and idle daemons. Four invocations could reserve 48 GiB of heap on
the 62 GiB host. On 2026-12-21 the four-slot pool had four active commands,
seven Gradle daemons with individual RSS up to 6.2 GiB, CPU PSI `some avg10`
above 60%, near-full swap and 2.5–10 GiB available RAM. Two slots are a
conservative initial limit (24 GiB shared-test heap budget). This is a command
limit. Worker/fork/heap bounds are separate. Controlled single and concurrent
full-run measurements are still pending, so the two-slot limit is provisional.

The planned comparison uses `./gw :shared:jvmTest --rerun
-Ptest.population=full -Pcoverage.enabled=false --no-parallel --no-daemon
--console=plain --info` in one and then two independent worktrees. Sample the
Gradle process families, test forks and host CPU PSI/memory every five seconds,
and record the run manifests, exit codes and elapsed time. Kotlin compilation
runs in the Gradle process (`kotlin.compiler.execution.strategy=in-process`).
The initial measurement waited for 18 GiB available RAM for one invocation
and 32 GiB for two, with load at most 32 on 16 cores and CPU PSI at most 30%.
Across 86 host observations during the attempted measurements, available RAM
ranged from 1.28 to 23.03 GiB, load from 25.36 to 323.05 and CPU PSI from
6.78% to 66.86%. Swap was full at the end (8 GiB). After a further 69-minute
wait the host still had active builds in other worktrees and `sgate host-load`
reported a busy host. No controlled invocation started. The waiting process
was stopped before running the local verification gates to avoid overlapping
builds in the same worktree. Do not interpret those host observations as
full-test wall times or evidence that either two or four concurrent full runs
are safe. Repeat the comparison when the host has sufficient capacity.

On 2026-12-22 a fresh preflight for the same comparison again found active
Gradle clients/test forks in other worktrees and unacceptable pressure:
25.05 GiB available RAM, load 53.11 on 16 cores (3.32 per core), CPU PSI
`some avg10` 65.74%, and 8.00 GiB swap used. The preflight refused to start
either the single or the concurrent invocation. This is an external block,
not a measurement result; the two-slot limit remains provisional.

An observational sample of a concurrent default-population `:shared:jvmTest`
invocation in the old four-slot pool captured 12 five-second samples across
56 seconds of client lifetime. Peak daemon-family RSS was 6315 MiB, with
4509 MiB daemon RSS, 1866 MiB aggregate test-fork RSS and two live forks
(largest 1048 MiB). Host CPU PSI `some avg10` reached 67.21% and available
memory fell to 2.93 GiB. This sample records resource consumption under
contention. The observed invocation's exit verdict and complete population
were unavailable, so it cannot serve as the controlled full-suite comparison.

A second old-pool observation sampled an unfiltered `:shared:jvmTest
:shared:compileKotlinJvm :shared:testAndroidHostTest` invocation 49 times over
246 seconds. Peak daemon-family RSS was 5980 MiB, daemon RSS 5017 MiB and
aggregate test-fork RSS 1113 MiB, with two live forks (largest 967 MiB).
CPU PSI reached 62.19% and available memory fell to 1.57 GiB. Its fresh
manifests recorded 738 JVM test classes and 12 Android host test classes,
both unfiltered. The client's exit code was unavailable.

The isolated cache fixture completed in 115 s on Gradle 9.9.4 and passed again
in 123 s after separating provisioning into its own disposable project. A third
run passed in 89 s after aligning the fixture deadline with the local pool. A
fourth run passed in 67.5 s after correcting mise shim resolution. It
wrote an entry, restored it in a separate worktree, executed on changed input,
regenerated identical bytes with caching disabled, and found shared storage
with different private keystores and daemon registries.

On 2026-12-22 the expanded isolated fixture passed both cases under Gradle
9.9.4: the cache/private-home case and the real Test task whose selection
inputs invalidated `UP-TO-DATE`, refreshed the manifest and changed
`finishedAt`.

The real-pool launcher tests resolve the pinned `heavy` executable inside the
checkout before changing into temporary worktrees. CI installs mise shims, which
need the checkout's tool configuration to select a version. The isolated cache
fixture invokes the real home-setup script with the test runner's Python and
resolves the pinned local semaphore before changing into its temporary home
for the same reason.

## Consequences

- Update local checkouts to the new launcher together. Older checkouts still
  using the default heavy pool are outside the new Gradle cap. Same-UID updated
  worktrees share the pool. Separate OS users and private `/tmp` namespaces have their own pools.
- Existing worker/fork/heap budgets, test selection, coverage floors, CI
  concurrency and cache trust continue under their current owners.
- The two-slot limit remains provisional because the controlled single and
  concurrent full-run comparison is blocked by competing host builds; the
  observational samples above are not a substitute for it.
- Fresh evidence costs test execution on a different checkout. Compilation
  and other eligible tasks still reuse the shared cache.
- The focused cache/run-manifest fixture uses `GRADLE_CACHE_CONTRACT=1` and
  `python3 -m unittest discover -s scripts/tests -p test_gradle_cache_contract.py -v`
  (run through `heavy --`). The semaphore contract uses
  `GRADLE_HEAVY_CONTRACT=1` and `test_gw.py`.

## Links

- [#3829](https://github.com/gazon1/sing/issues/3829), [#3830](https://github.com/gazon1/sing/issues/3830), [#3633](https://github.com/gazon1/sing/issues/3633)
- [Gradle daemon isolation](2026-10-04-gradle-daemon-isolation.md)
- [Gradle memory budget](2026-10-22-gradle-memory-budget.md)
- [Configuration Cache hardening](2026-10-04-configuration-cache-hardening.md)
- [Koin compile cache reuse](2026-11-05-the-koin-plugin-forced-the-aggregator-compile-to-rerun.md)
