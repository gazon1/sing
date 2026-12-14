# Test-task routing for coding agents

Compact decision procedure for choosing the owning test task for a change.
Keep detailed policy in its canonical owners:
[tests.md](../architecture/tests.md),
[test-tier-ownership.md](../architecture/test-tier-ownership.md),
[what-each-tier-proves.md](./what-each-tier-proves.md).

## How to use

1. Classify the change by the guarantee it touches, not by the file it edits.
2. Run the focused owning test(s) while iterating.
3. Run `./check.sh --affected` as an additional fast signal. It is not a
   replacement for the owning test, and not the handoff verdict.
4. Before handoff run the full/module/task-level validation named for that row.
5. An empty selector result is acceptable for docs-only changes. It is not a
   green verdict for unclassified production, build or test changes.

The existing `testVm` harness and MVI consumer contract tests are the default
for ViewModel and consumer behavior. Compose UI, Android host and device tiers
are used only for guarantees those tiers uniquely observe.

## Change type → owning guarantee → focused task → pre-handoff validation

| Change kind | Owning guarantee | Focused owning test/task | Pre-handoff validation |
|---|---|---|---|
| ViewModel / feature behavior; MVI consumer contracts | shared rules and `testVm` consumer contracts | `./gw :shared:jvmTest --tests '*<Class>*'`; MVI consumer: `./gw :mvi-consumer:jvmTest --tests '*<Class>*'` | `./gw :shared:jvmTest`; for MVI runtime work also `./gw :mvi:jvmTest :mvi-consumer:jvmTest :mvi-consumer:testAndroidHostTest` |
| MVI runtime / framework; consumer compatibility | MVI library behavior and consumer boundary | `./gw :mvi:jvmTest --tests '*<Class>*'` plus `./gw :mvi-consumer:jvmTest` | `./gw :mvi:jvmTest :mvi-consumer:jvmTest :mvi-consumer:testAndroidHostTest`; `./gw :mvi:checkKotlinAbi :mvi:verifyDependencyBoundary` |
| Repository / adapter / Room; DB contracts, migrations, schema | shared Room/SQLite rules and schema | `./gw :shared:jvmTest --tests '*<Class>*'`; migration tests require `./gw :shared:jvmTest -Ptest.tags=slow --tests '*MigrationRoundTripTest*' --tests '*PopulatedUpgradeTest*'` | migration/schema changes also run `./gw :shared:jvmTest -Ptest.tags=slow --tests '*MigrationRoundTripTest*' --tests '*PopulatedUpgradeTest*'`; `./gw :shared:jvmTest :shared:archTest`; Android-specific DB adapters: `./gw :shared:testAndroidHostTest` |
| Compose component / screen wiring vs domain behavior | rendering semantics vs shared rule | rendering: `./gw :desktopApp:test --tests '*<Class>*'`; domain behavior stays `./gw :shared:jvmTest --tests '*<Class>*'` | `./gw :desktopApp:test :shared:jvmTest` |
| Android host implementation vs device / platform guarantees | Android port behavior vs real runtime | host: `./gw :shared:testAndroidHostTest --tests '*<Class>*'`; device: `python3 scripts/run-android-ui-tests.py` (focused class: `GRADLE_ARGS="-Pandroid.testInstrumentationRunnerArguments.class=<fully.qualified.TestClass>" python3 scripts/run-android-ui-tests.py`) | host changes: `./gw :shared:testAndroidHostTest`; device-only guarantees: `python3 scripts/run-android-ui-tests.py` |
| Navigation / app shell / DI / integration | shell reachability, graph resolution, integration wiring | desktop shell: `./gw :desktopApp:test --tests '*<Class>*'`; Android shell/device: `python3 scripts/run-android-ui-tests.py` (focused class via `GRADLE_ARGS` as above); DI graph: `./gw :shared:testAndroidHostTest --tests '*AndroidGraphResolutionTest*'` | `./gw :desktopApp:test :shared:testAndroidHostTest`; device smoke for shell tags; `./check.sh --affected` |
| Test infra / Gradle / Kotlin / KSP / source sets / tags / selectors / CI | gate and inventory correctness, not app behavior | `python3 -m unittest discover -s scripts/tests`; `./gw verifySourceRootsInventory` | do not rely on narrow affected selection alone: run `./check.sh` (full lane), plus `./gw :shared:jvmTest :shared:archTest :desktopApp:test :shared:testAndroidHostTest` when the change touches their wiring |

## Empty selection

- `scripts/test-impact-map.py` selects fine-grained candidate test classes.
- `scripts/changed-modules.py` gives conservative module reach for detekt and checks.
- A zero-class result from `test-impact-map.py` means the selector could not narrow the
  change (or the change is docs-only). It does not mean a production, build or test
  change needs no tests.
- For docs-only changes an empty selection is acceptable.
- For production, build or test-infrastructure changes, fall back to the owning
  tests and the full/module validation in the table above.

## Links

- [tests.md](../architecture/tests.md) — test rules and recipes.
- [test-tier-ownership.md](../architecture/test-tier-ownership.md) — one owner per scenario.
- [what-each-tier-proves.md](./what-each-tier-proves.md) — what each tier can and cannot see.
- [android-instrumentation-runbook.md](./android-instrumentation-runbook.md) — device-tier execution and filtering.
- [verification.md](../architecture/verification.md) — local verification loop.
