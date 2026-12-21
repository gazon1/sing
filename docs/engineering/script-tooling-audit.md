# Script tooling audit

> **Reference, not a procedure.** This file inventories `scripts/` tooling and
> records dispositions for the #3722 epic. Sections marked snapshot describe
> the **2026-12-12 snapshot** (`af40cdc2f46`). The refresh for issue #3726,
> dated 2026-12-17, and its entry-point table describe that refresh's base
> commit. The implementation disposition records the changes made for issues
> numbered 3723 and 3724.
>
> **#3643 delta.** The pre-push hook and the machinery it owned are gone:
> `.githooks/pre-push`, `scripts/pre-push-hook.py`, `scripts/pre-push-verdict.py`,
> `scripts/pre-push-ratchet.py`, `scripts/measure-verdict-cost.py`,
> `scripts/run-gate-tests.py`, `scripts/package-binding.py` and
> `scripts/rumdl-advisory-files.py` are deleted, and snapshot rows that still
> name them describe `af40cdc`, not the current tree. CI judges the merge
> result; `main` requires the CI checks.
>
> **2026-12-17 deltas (current tree).** `scripts/check-build-toolchain-matrix.py`
> and its test were deleted (toolchain pins live in `gradle.properties`,
> `gradle/libs.versions.toml`, Gradle wrapper; the build checks them). Then
> `scripts/build-version-catalog-gate.py` and its test were deleted after the
> Kover-version duplication was removed (`pluginManagement.plugins` reads
> `gradle.properties`; ADRs `2026-12-17-a-version-bump-is-compiled-before-it-merges.md`,
> `2026-12-17-one-version-one-place.md`). Snapshot rows naming those scripts are
> historical. `scripts/changed-modules.py` gained `--compile-tasks`; CI
> `Toolchain build` uses it.
>
> **#3262 delta at `7ecbfb9a047` (historical context).** Package manifest moved to
> `scripts/src/pyproject.toml`; `scripts/pyproject.toml` remains Ruff-only.
> Runtime deps: `click`, `loguru`, `pyyaml`, `pydantic`, `pglast`, `pillow`,
> `GitPython` (`rich` is not declared). Several pre-push/setup helpers named in
> that delta are now absent/present per current tree table below.
>
> **This revision supersedes the 2026-10-20 audit** (`59163997`) and refreshes
> counts/dispositions against the current tree for #3726.

Scope: every tracked file under `scripts/`, the packages under `scripts/src/`,
and the surfaces that invoke them: `.github/workflows/**` and composite
actions, `hk.pkl`, `justfile` / `.just/**`, `check.sh`, `.githooks/**`,
`mise.toml`, package console scripts, documentation and agent skills, and the
tooling's own tests. Product code (Kotlin) is out of scope.

The question this document answers is not "how few files can the tooling have".
It is **which custom code enforces a rule of this repository, which custom code
is a convenience that a maintained tool already does correctly, and which code
nothing calls**. The first kind stays. The second is a liability. The third is a
trap for the next reader.

## Implementation disposition (#3723 and #3724)

The tables below this section inventory the #3726 snapshot at `82375dab393`.
The implementation changes the ownership of two checks and removes their old
whole-tree Python entry points.

| Candidate | Disposition | Evidence and enforcement |
|---|---|---|
| `check-test-task-inputs.py` | KEEP_REPOSITORY_POLICY | `hk.pkl` and CI static step `test-task external inputs declared`; `test_check_test_task_inputs.py` covers missing external root declarations, names, wrapped calls and path bases. The script checks a repository convention linking path-valued system properties to external tree declarations at module level. The same property is deliberately supplied to both `:shared:jvmTest` and `:shared:archTest`, while only the architecture task reads several trees. A generic check over each task's properties and inputs would mandate unrelated inputs on the fast suite. Gradle cannot infer which test reads which path. Keep the cheap policy check. |
| `check-gradle-test-population.py` | KEEP_PYTHON_CROSS_SURFACE_GATE | CI static and hk, `test_check_gradle_test_population.py`. Compares effective test selections across workflow invocations and hk with `config/test-populations.properties`; flags workflow questions without answers and name-based comparisons. Gradle reads the same properties but cannot observe external invocations. |
| `check-source-roots.py` | KEEP_REPOSITORY_POLICY | `verifySourceRootsInventory` in CI detekt and hk, `test_check_source_roots.py`, `test_source_roots_model.py`, `test_source_roots_fixtures.py`. The Gradle collector already supplies the live source-set model, including conditional modules and explicit roles. Python compares the model with the selector's TSV contract and exclusions. Retained, with a conditional directory exclusion for the Android pro overlay checked in the free and pro models. |
| `check-coverage-task-list.py` | MOVE_TO_GRADLE | Removed after creating `verifyCoverageTaskList`. Task dependencies identify enabled test tasks (including Android's lifecycle aggregate); declared project dependencies determine the built denominator, excluding Kover's synthetic dependency configurations; Kover's own skipProjects property supplies the exclusions. Reuses the source-roots model to detect test sources. CI static coverage step and hk's existing source-roots Gradle invocation enforce it. `test_check_coverage_task_list.py` exercises the actual Gradle model and missing measurement control. |
| `check-coverage-floor-declaration.py` | KEEP_REPOSITORY_POLICY | Static/hk via `check-coverage-contract.py`, `test_check_coverage_floor_declaration.py`. Checks the declaration's single home, minimums, ordering and module binding. Kover's execution-time verification handles measured coverage. |
| `check-build-toolchain-matrix.py` | ALREADY_REDUNDANT | Deleted before `82375dab393`; the toolchain lane compiles the pins the build actually reads. No remaining invocations. |
| `check-coverage-timeout.py` | KEEP_PYTHON_CROSS_SURFACE_GATE | Static/hk cluster and `test_check_coverage_timeout.py`; compares the workflow timeout with the measured cost record. |
| `ktlint-lint.py` | REPLACED | Full-tree CI, hk and Just use `ktlintCheck` / `ktlintFormat` from `org.jlleitschuh.gradle.ktlint` 15.0.1. The plugin's file input API receives the Git-selected Kotlin files in disjoint project partitions. The engine version comes from `mise.toml` (1.8.0); the CLI and plugin use the same `.editorconfig`. |
| `ktlint-files.py` and `lint-changed.py` | KEEP_REPOSITORY_POLICY | Staged hk files and the existing changed-path selector go through the explicit-file CLI adapter. Empty selections do no work and missing tools fail a nonempty selection. `test_pre_commit_selection.py`, `test_check_sh_format_step.py`, and `test_lint_changed_gitpython.py` cover these contracts. |

See the decisions `2026-12-19-gradle-owns-full-tree-ktlint.md` and
`2026-12-19-coverage-list-reads-the-build-model.md` for the implementation and
verification contracts.

## Explicit re-check (current tree, #3726)

| Entry point / area | Current role | Caller/test evidence | Disposition |
|---|---|---|---|
| `scripts/changed-modules.py` | Affected module/compile-task selector from settings/build graph + git changes. | `ci.yml`, just/scripts, lint/test-impact helpers; `test_changed_modules.py`. | KEEP (#3528 no-go for plugin replacement). |
| `scripts/test-impact-map.py` | Affected test-class selector. | `hk.pkl`, `ci.yml`, just; `test_test_impact_map.py`. | KEEP (#3528). |
| `scripts/ktlint-lint.py` | ktlint CLI adapter (full-tree + explicit file list), missing-tool behavior. | `hk.pkl`, `ci.yml`, `autofix.yml`, just, `lint-changed.py`; no direct test file. | KEEP as adapter for now; full-tree Gradle plugin candidate (#3723) needs parity proof. |
| `scripts/lint-changed.py` | Changed-file scoped lint contract (git-changed paths, ktlint subset + detektChanged). | hk/local lint flow, docs; `test_lint_changed_gitpython.py`. | KEEP (#3723: preserve exact changed-file contract). |
| `scripts/kover-markdown-table.py` | Repo-specific Kover XML -> Markdown summary. | manual/just/docs; `test_kover_markdown_table.py`. | KEEP (no proven maintained equivalent). |
| `scripts/package-dependency-graph.py` | Package/import graph + declared Gradle dependency projection. | manual/docs; `test_package_dependency_graph.py`. | KEEP; only Gradle dependency-hygiene subset is #3725 spike. |
| Gradle model/policy gates (`check-test-task-inputs.py`, `check-gradle-test-population.py`, `check-source-roots.py`, `check-coverage-task-list.py`, `check-coverage-floor-declaration.py`, `check-coverage-timeout.py`, wrapper `check-coverage-contract.py`) | Mix of Gradle-model-backed checks, build-script contract checks, and cross-surface CI/workflow policy. | hk/CI/wired Gradle task as listed in table; unit tests exist for members except wrapper direct test gap. | KEEP with per-candidate disposition in #3722 section; no blind migration. |
| Gradle worktree/process helpers (`gradle-slot.py`, `gradle-daemons.py`, `gradle-stop-all.py`, `setup-gradle-home.py`) | Local process isolation/worktree Gradle-home/daemon control. | just/manual/docs; tests present. | KEEP (not build-model assertions). |

## Method and limits

Every count below is a `git ls-files` query over tracked files, written next to
the number so it can be re-run. The caller map was produced by matching each
entry point's exact file name (with its suffix, so `push.sh` does not match the
word "push") against every tracked text file, bucketed by surface. Imports were
read separately from `from`/`import` statements.

The limits of that method, stated once:

- A file invoked through a variable, a generated command line or an external
  scheduler is invisible to a text match. The four declared surfaces (workflows,
  hk, Just, hooks) were also checked directly for the entry points the tables
  mark as wired; the match is the evidence, not a proof of absence.
- A mention in a document is a consumer only when the document tells a human to
  run it. The tables count document mentions, not document *use*.
- A consumer outside this repository cannot be excluded. `sgate`, `emulator`,
  `scanners` and `traceability` are repo-local packages installed from
  `scripts/src/pyproject.toml`; nothing here is published.
- "No test" means no test file names the entry point. Indirect coverage can
  exist; absence of a reference is the evidence, not a claim of zero coverage.

The tooling suite at this commit: **4732 tests, OK, 19 skipped** (416 s),
`python3 -m unittest discover -s scripts/tests`.

## The tree

> Snapshot (`af40cdc2f46`, 2026-12-12). Current-tree counts are in "Current-tree refresh (2026-12-17, #3726)".

657 tracked files under `scripts/`, 177 530 lines. They are not 657 scripts:

| Class | Files | Rule |
|---|---|---|
| tests | 205 | `scripts/tests/test_*.py` + `git_sandbox.py` |
| executable entry points | 171 | `*.py`/`*.sh`/`*.ps1` outside `tests/` and `src/` |
| scenario data | 141 | `scripts/src/traceability/scenarios/**/*.yaml` |
| package Python | 67 | `scripts/src/**/*.py` (63 modules + 4 `__main__.py`) |
| fixtures | 35 | `scripts/source-roots-fixtures/**` |
| test fixtures | 28 | `scripts/tests/fixtures/**` |
| other | 6 | 4 `verify-large-restore/*.yaml`, `documentation/requirements.txt`, `scripts/pyproject.toml` |
| declarative data | 2 | the two gate baselines at `scripts/*.txt` |
| package config + lockfile | 2 | `scripts/src/pyproject.toml`, `scripts/src/uv.lock` |
| **total** | **657** | |

The commands, copy-pasteable (each count is the output of one of these):

```bash
git ls-files scripts | wc -l                                                        # 657
git ls-files scripts | grep -E '\.(py|sh|ps1)$' | grep -vE '^scripts/(tests|src)/' | wc -l   # 171
git ls-files scripts/tests | grep -E '^(scripts/tests/test_.*\.py|scripts/tests/git_sandbox\.py)$' | wc -l  # 205
git ls-files scripts/tests/fixtures | wc -l                                         # 28
git ls-files scripts/source-roots-fixtures | wc -l                                  # 35
git ls-files scripts/src/traceability/scenarios | wc -l                             # 141
git ls-files scripts/src | grep '\.py$' | wc -l                                     # 67
git ls-files scripts/src/pyproject.toml scripts/src/uv.lock | wc -l                 # 2
git ls-files scripts/check-dead-settings-baseline.txt scripts/find-unwired-surfaces-baseline.txt | wc -l  # 2
git ls-files scripts/documentation/requirements.txt scripts/pyproject.toml 'scripts/verify-large-restore/*.yaml' | wc -l  # 6
```

The "other" six, named because a bucket called *other* hides things:
`scripts/documentation/requirements.txt` (the documentation checker's
dependencies), `scripts/pyproject.toml` (ruff configuration only; it carries no
`[project]`), and the four Maestro YAML files under
`scripts/verify-large-restore/`.

**The executable share is smaller than the number suggests.** 205 tests, 141
scenario files, 63 fixtures and 2 data files are 411 files (62 %) that are not
tooling at all. Of the 171 entry points, 7 are root-level library modules with
no `__main__` guard that other scripts import (`arch_suite.py`, `docs_tree.py`,
`frame_time_evidence.py`, `git_changed.py`, `gitenv_loader.py`,
`package-binding.py`, `scanning.py`), leaving **164 executable entry points**.
The seven shell entry points under `scripts/` are owned by
`docs/architecture/shell-inventory.md` and guarded by
`scripts/check-shell-inventory.py`; this document links to that disposition
instead of repeating it.

Line counts by class: tests 81 281, entry points 73 718, package modules
16 229, scenario data 3 844, test fixtures 779, module entry points 504,
lockfile 433, fixtures 349, other 293, package config 54, declarative data 46.

## The packages

> Snapshot (`af40cdc2f46`, 2026-12-12). Current manifest: `scripts/src/pyproject.toml` (installable), `scripts/pyproject.toml` (Ruff-only). Current runtime deps: `click`, `loguru`, `pyyaml`, `pydantic`, `pglast`, `pillow`, `GitPython` (no `rich`).

`scripts/src/pyproject.toml` is the only installable manifest (plus the
ruff-only `scripts/pyproject.toml`):

| Package | Python files | Lines | Role |
|---|---|---|---|
| `sgate` | 25 | 5 975 | CLI: checkout questions, host load, gate cost, `gatekit` helpers |
| `emulator` (+ `emulator.maestro`) | 23 | 4 773 | device acquisition, locking, Maestro execution |
| `traceability` | 13 | 4 085 | scenario model, JUnit mapping, links, rendering |
| `scanners` | 4 | 877 | Kotlin source scanning and the Maestro flow reader |
| `scripts/src` root | 2 | 1 023 | `source_roots.py`, `workflow_gradle.py` |

Console scripts declared: `sgate`, `ensure-emulator`, `run-maestro`. Runtime
dependencies at snapshot: `click`, `loguru`, `rich`, `pyyaml`, `pydantic`, `pillow`,
`GitPython`; `rich` was declared/imported-by-nothing at snapshot. Current manifest
(2026-12-17 refresh) declares `click`, `loguru`, `pyyaml`, `pydantic`, `pglast`,
`pillow`, `GitPython` and no `rich`.

`sgate/commands/` is discovered at import time by `sgate/cli.py`
(`pkgutil.iter_modules`), so a command module with no literal importer
(`checkout_state.py`, `device_holders.py`, `whereami.py`) is still reachable and
is not dead code. The same is true of the gate commands: they are subcommands
of one Click group, discovered, not statically imported.

## The invocation surfaces

> Snapshot (`af40cdc2f46`, 2026-12-12). Use "Current-tree refresh (2026-12-17, #3726)" for current counts/callers.

GitPython reaches the local hooks through the tooling venv: `scripts/lint-changed.py`
re-runs itself with the venv's interpreter when the `python3` of the shell has no
`git` module. When that venv is missing, the error names
`uv sync --project scripts/src --group docs --locked` and the PATH export for
the project's `bin` directory.

| Surface | Size at this commit | What it owns |
|---|---|---|
| `.github/workflows/**` + `.github/actions/**` | 16 workflows, 6 269 lines, 4 actions | CI orchestration; 92 entry points are named there |
| `hk.pkl` | 590 lines | local check profiles and hooks; 60 entry points |
| `justfile` + `.just/**` | 1 + 17 files | developer recipes; 19 entry points |
| `check.sh` | 96 lines | thin entry over the hk `check` pipeline (ADR `2026-11-05-check-sh-is-an-hk-pipeline.md`); it names no script directly |
| `.githooks/**` | 6 hooks | commit/push/rebase/checkout entry; they run `hk run …`, so hk owns the scripts they reach; only `pre-push` names one directly (`pre-push-hook.py`) |
| `mise.toml` | tool pins | the environment the scripts run in |
| `scripts/tests/**` | 205 test files | 143 entry points are named by a test |
| `.agents/skills/**` + documentation | 129 skills, 1 414 docs files | manual invocation and explanation; 154 entry points are mentioned in docs, 34 in skills |

The overlap is real: a gate is typically named by CI, hk, a test, its own
documentation and one or two sibling scripts. **108 of the 164 entry points are
wired into at least one of hk / CI / Just / hooks.**

## Current-tree refresh (2026-12-17, #3726)

This section is the current-tree disposition refresh requested by #3726 (parent #3722).
It does not migrate/delete code; implementation is tracked by child issues.

### Reproducible counts (current tree)

```bash
git rev-parse HEAD                                        # 82375dab393ba15e24d62fd84bfa2146e4d47298
git ls-files scripts | wc -l                               # 652
git ls-files 'scripts/tests/test_*.py' | wc -l             # 196
python3 - <<'PY2'
from pathlib import Path
execs=[p for p in Path('scripts').rglob('*') if p.is_file() and p.suffix in ('.py','.sh','.ps1') and 'tests' not in p.parts and p.parts[1] != 'src']
print(len(execs))
PY2
# 158
git ls-files 'scripts/src/*.py' 'scripts/src/**/*.py' | wc -l   # 68
git ls-files 'scripts/src/traceability/scenarios/**/*.yaml' | wc -l  # 141
```

Current-tree totals: tracked `scripts/` files 652; test files named `scripts/tests/test_*.py` 196 (+ `scripts/tests/git_sandbox.py` = 197 test-side Python files); executable entry points outside `tests/`/`src/` 158 (`.py`/`.sh`/`.ps1`); package Python 68; scenario YAML 141; fixtures 35 (`source-roots-fixtures`) + 28 (`scripts/tests/fixtures`) + 17 (`detekt-typed-fixtures`) = 80; declarative baselines 2; other config/data 6 (`scripts/pyproject.toml`, `scripts/src/pyproject.toml`, `scripts/src/uv.lock`, 4 `verify-large-restore/*.yaml` minus lockfile already counted by tracked total buckets as appropriate).

Root `scripts/*.py` modules: 129. Six have no `__main__` guard and are imported library modules (not standalone executables): `arch_suite.py`, `docs_tree.py`, `frame_time_evidence.py`, `git_changed.py`, `gitenv_loader.py`, `scanning.py`.

Package manifest: `scripts/src/pyproject.toml` (installable; console scripts `sgate`, `ensure-emulator`, `run-maestro`). `scripts/pyproject.toml` is Ruff-only. Runtime deps declared: `click>=8.0`, `loguru>=0.7`, `pyyaml>=6.0`, `pydantic>=2.0`, `pglast==8.9`, `pillow==12.3.0`, `GitPython==3.2.1` (no `rich`).

Dynamic/indirect reachability note: `sgate` Click commands are discovered by `pkgutil.iter_modules`; package console scripts are declared in `scripts/src/pyproject.toml`; `lint-changed.py` self-reexecs into `scripts/src/.venv` when GitPython is missing; tests load some scripts by path (`importlib.spec_from_file_location`). A missing literal caller is not dead-code proof.

### #3722 candidate dispositions (evidence)

| Entry point | Current owner / source of truth | Declared callers / refs (current) | Tests | Disposition | Evidence / gap |
|---|---|---|---|---|---|
| `scripts/check-test-task-inputs.py` | Cross-build-script policy: path-valued test `systemProperty` roots escaping a module must be declared as task inputs; Gradle model does not expose "this test reads this external tree". | `hk.pkl` gate, `.github/workflows/ci.yml` static step, docs/skills refs; module imported by tests. | `scripts/tests/test_check_test_task_inputs.py` | **KEEP (repository policy / partial Gradle candidate only with new task API).** | The check reads build scripts because the dependency is declared there (`inputs.dir/file` + `systemProperty` pairing). Moving to Gradle would need a convention that records external test roots as typed task inputs/properties; no such convention exists. Keep until a Gradle-native declaration makes text scan redundant. |
| `scripts/check-gradle-test-population.py` | Cross-surface policy over CI workflow + `hk.pkl` + `config/test-populations.properties` (also read by Gradle). Not owned by Gradle model. | `hk.pkl` gate, `.github/workflows/ci.yml` static step, docs refs. | `scripts/tests/test_check_gradle_test_population.py` | **KEEP_REPOSITORY_POLICY.** | Validates workflow/hk command intent, population/property consistency, and name-vs-tags selection. Gradle cannot observe GitHub workflow/hk surfaces. |
| `scripts/check-source-roots.py` | Source-root inventory contract; compares `config/source-roots.tsv` + exclusions to **Gradle-reported model** (`writeSourceRootsModel`). | Indirect via Gradle task `verifySourceRootsInventory` (wired in `hk.pkl` and `ci.yml` as `./gw verifySourceRootsInventory`); also used by `check-source-roots-fixtures.py`/tests. | `scripts/tests/test_check_source_roots.py`, `scripts/tests/test_source_roots_model.py` | **KEEP (hybrid: Gradle owns model, Python owns policy judgment).** | Already reads the live Gradle model file; does not re-parse Gradle source as source of truth. Migration target would be redundant unless the TSV policy moves into build logic. |
| `scripts/check-coverage-task-list.py` | Coverage denominator/task-list policy across root build, settings, source sets, and Gradle project dependencies. | Cluster member called by `scripts/check-coverage-contract.py` (hk + CI). | `scripts/tests/test_check_coverage_task_list.py` | **KEEP (repository policy; candidate for Gradle/TestKit follow-up).** | Uses build-script/settings text + filesystem to catch "module built but tests not in koverReport" drift. A Gradle task could assert this against live project graph/dependencies, but needs careful KMP/Android source-set semantics and same CI/local wiring. Not migrated in this refresh. |
| `scripts/check-coverage-floor-declaration.py` | Coverage floor declaration policy (single-source floor constants in `settings.gradle.kts`, module bindings, minimums). | Cluster member called by `scripts/check-coverage-contract.py`. | `scripts/tests/test_check_coverage_floor_declaration.py` | **KEEP (repository policy).** | Cross-file contract/policy guard; Gradle enforces values at verification time but does not express "declared once/no literal/no second home" policy. |
| `scripts/check-coverage-timeout.py` | Cross-surface CI timeout policy tied to measured coverage cost. | Cluster member called by `scripts/check-coverage-contract.py`. | `scripts/tests/test_check_coverage_timeout.py` | **KEEP (cross-surface policy).** | Reads workflow YAML + `config/docs/coverage-cost.properties`; Gradle cannot own GitHub Actions timeout. |
| `scripts/check-coverage-contract.py` | Cluster wrapper for coverage task-list/floor-declaration/timeout. | `hk.pkl` gate, `.github/workflows/ci.yml` static step. | No direct test file (members tested). | **KEEP (orchestrator) / CONSOLIDATE not needed.** | Keeps one CI/hk row and per-member tests/controls. |
| `scripts/check-build-toolchain-matrix.py` | Deleted on 2026-12-17. | none (file absent). | deleted. | **ALREADY_REDUNDANT / deleted.** | Pins live in `gradle.properties`, `gradle/libs.versions.toml`, Gradle wrapper; build/CI toolchain lanes cover compatibility. |
| `scripts/ktlint-lint.py` | Formatting gate/formatter adapter over pinned `ktlint` CLI (tree/file list, require-installed semantics). | `hk.pkl` pre-commit + check, `.github/workflows/ci.yml` static `ktlint`, `.github/workflows/autofix.yml`, `just ktlint/ktlint-fix`, `scripts/lint-changed.py`. | No direct test file (indirect usage; gap). | **KEEP (scoped/CI adapter candidate; #3723).** | Full-tree CI format gate can move to maintained Gradle ktlint plugin only after parity (rules/editorconfig/exclusions/generated sources/KMP source sets/baselines/failure behavior/CC). Do not replace changed-file scoped path until equivalent path-scoped task/input narrowing is proven. |
| `scripts/lint-changed.py` | Changed-file scoped lint contract (git-changed paths + ktlint over those paths + module `detektChanged`). | `hk.pkl`/local hook path (`just lint-changed` / hook wiring), used by developers; not a CI full gate. | `scripts/tests/test_lint_changed_gitpython.py` | **KEEP (repository policy/workflow glue; #3723).** | Owns exact changed-path semantics (merge-base + staged/unstaged/untracked handling as implemented). Must not silently widen to whole-repo lint. |
| `scripts/kover-markdown-table.py` | Repo-specific Markdown renderer from Kover XML. | `just`/docs/manual usage; no CI/hk gate. | `scripts/tests/test_kover_markdown_table.py` | **KEEP.** | Kover owns report generation; this renders a custom summary format. No maintained equivalent adopted. |
| `scripts/package-dependency-graph.py` | Repo-specific package/import graph + declared Gradle dependency projection + source-root/platform constraints. | Manual/docs/investigation flow; not a CI gate. | `scripts/tests/test_package_dependency_graph.py` | **KEEP (see #3725 spike for Gradle-dependency subset only).** | Plugin may inform Gradle dependency hygiene only; cannot replace package/import graph or ownership projection. |
| `scripts/changed-modules.py` | Repo-specific affected-module/compile-task selector from Gradle settings/build graph + git change set. | CI workflows, `just`/scripts, lint/test selection helpers. | `scripts/tests/test_changed_modules.py` | **KEEP (#3528 explicit no-go for plugin replacement).** | Carries project-specific task mapping and local/CI selection semantics; not replaceable by generic affected-module plugins proven incompatible. |
| `scripts/test-impact-map.py` | Repo-specific affected test-class selector. | `hk.pkl` fast/affected flows, CI/test selection. | `scripts/tests/test_test_impact_map.py` | **KEEP (#3528).** | Accepted custom selector; no plugin replacement without equivalent proof. |
| `scripts/gradle-slot.py` | Local machine slot/locking for heavy Gradle commands. | `just` recipes. | `scripts/tests/test_gradle_slot.py` | **KEEP (local process isolation).** | Not a Gradle task/model concern. |
| `scripts/gradle-daemons.py` | Local Gradle daemon inspection across worktrees. | Manual/docs. | `scripts/tests/test_gradle_daemons.py` | **KEEP.** | Process/worktree observability. |
| `scripts/gradle-stop-all.py` | Local stop of Gradle daemons across worktrees. | `just` recipes/manual. | `scripts/tests/test_gradle_stop_all.py` | **KEEP.** | Process control; not build logic. |
| `scripts/setup-gradle-home.py` | Worktree-private Gradle home bootstrap with shared caches/JDK and private cc-keystore. | setup/hooks/just flows. | `scripts/tests/test_setup_gradle_home.py` | **KEEP.** | Environment/bootstrap invariant; outside Gradle project model. |

### Explicit no-go / boundaries (#3722)

- Affected-module/test selector: keep custom (`changed-modules.py`, `test-impact-map.py`) per #3528 / epic no-go; no plugin adoption.
- Package/import graph: keep custom (`package-dependency-graph.py`); dependency-analysis plugin is spike-only for Gradle dependency-hygiene subset (#3725).
- No Gradle invocation added to hot local path just to keep a cheap check; cross-surface workflow/Git policy remains in Python.
- No deletion/migration in this audit issue.

### Package CLIs (current)

| Console script | Module | Purpose | Test | Disposition |
|---|---|---|---:|---|
| `sgate` | `scripts/src/sgate/cli.py` | Repo-local gate/checkout/device/diagnostics CLI (Click group, command modules discovered at import). | many `scripts/tests/test_sgate_*.py` / command tests | KEEP (repo-specific gate/tooling surface). |
| `ensure-emulator` | `scripts/src/emulator/_cli.py` | Acquire/ensure Android emulator/device for local/CI flows. | emulator tests under `scripts/tests/` | KEEP (device orchestration; not Gradle-owned). |
| `run-maestro` | `scripts/src/emulator/maestro/_cli.py` | Run Maestro flows via packaged runner. | maestro/emulator tests | KEEP (device/UI orchestration). |

### Linked issues / boundaries

- #3726 (this refresh): inventory + dispositions only; no deletions/migrations.
- #3724: move only Gradle-model-owned assertions into Gradle/build logic; keep cross-surface policy in Python.
- #3723: adopt maintained Gradle ktlint plugin for full-tree format/check ownership while preserving changed-file lint contract.
- #3725: evaluate `autonomousapps/dependency-analysis-gradle-plugin` for Gradle dependency-hygiene subset only.
- #3528: affected-module/test selector remains custom; affected-module detector plugin no-go (AGP9/KMP/CC/dirty-tree contract mismatch as recorded in #3722).

Affected-module detector decision (epic #3722, retained): `danielriverolosa/affected-module-detector` is not a drop-in (published integration/auth friction, KMP/AGP9 contract unproven, no staged/unstaged/untracked local contract). `flo-health/AffectedModuleDetector` explicitly disables Configuration Cache and KMP/AGP9 compatibility is unproven. No production adoption; keep `changed-modules.py` + `test-impact-map.py`.

## Entry points (current tree snapshot, refreshed)

Snapshot commit: `82375dab393ba15e24d62fd84bfa2146e4d47298` (`dev`-lineage worktree branch `3726-3723-3724`, 2026-12-17).
Reproducible counts:

```bash
git rev-parse HEAD
git ls-files scripts | wc -l
git ls-files 'scripts/tests/test_*.py' | wc -l
git ls-files 'scripts/src/*.py' 'scripts/src/**/*.py' | wc -l
git ls-files 'scripts/src/traceability/scenarios/**/*.yaml' | wc -l
find scripts -type f \( -name '*.py' -o -name '*.sh' -o -name '*.ps1' \) | grep -v '/tests/' | grep -v '/src/' | wc -l
```

Current counts: tracked `scripts/` files **652**; test files (`scripts/tests/test_*.py`) **196** (+`scripts/tests/git_sandbox.py` = 197 tracked test-support/test files); package Python **68**; scenario YAML **141**; fixture files **35** (`source-roots-fixtures`) + **28** (`scripts/tests/fixtures`) + **17** (`detekt-typed-fixtures`) + **2** baseline `.txt` + **6** other data/config = **25** other tracked files; executable entry points outside `tests/`/`src/` **158**. Root `.py` modules: **129**, of which **6** have no `__main__` guard and are library modules (`arch_suite.py`, `docs_tree.py`, `frame_time_evidence.py`, `git_changed.py`, `gitenv_loader.py`, `scanning.py`).

Caller-map method: literal filename match over `hk.pkl`, `.github/workflows/**`, `.github/actions/**`, `justfile`/`.just/**`, `.githooks/**`, and `scripts/**`; doc/skill mention count from `grep -rl` over `docs/` and `.agents/skills`. Dynamic invocation/imports were inspected separately for the #3722 candidates named below.

Disposition legend: `KEEP` (enforced rule/manual tool), `KEEP (...)` (repo-specific/cross-surface invariant, noted), `MOVE_TO_GRADLE` (live Gradle model owner), `REPLACE_WITH_MAINTAINED_TOOL` (proven equivalent), `CONSOLIDATE`, `DELETE_CONFIRMED_UNUSED` (none), `INVESTIGATE`.

### root (131)

| Entry point | Purpose | Callers (declared surfaces + scripts refs) | Doc/skill mentions | Test | Disposition |
|---|---|---|---:|---|---|
| `acp-bridge-probe.py` | acp-bridge-probe.py — the application's ACP client, against a real agent bridge. | scripts×2 | 5 | test_acp_bridge_probe.py | KEEP |
| `adr_corpus.py` | adr_corpus.py — the single place that knows what the ADR corpus is. | scripts×3 | 4 | test_adr_corpus.py | KEEP |
| `android-instrumentation.py` | android-instrumentation.py — run the instrumented suite on a connected device. | hk.pkl; scripts×2 | 4 | test_android_instrumentation.py | KEEP |
| `arch_suite.py` | arch_suite.py — the one reader of the architecture suite's declaration. | scripts×1 | 1 | test_arch_suite.py | KEEP |
| `changed-modules.py` | changed-modules.py — which checks a change makes worth running. | ci:ci.yml; just; scripts×6 | 24 | test_changed_modules.py | KEEP (repo-specific module/test selector; #3528 no-go) |
| `check-adr-references.py` | check_adr_references.py — find references to ADRs that no longer exist. | hk.pkl; ci:ci.yml; scripts×2 | 9 | test_check_adr_references.py | KEEP |
| `check-baseline-ratchet.py` | check-baseline-ratchet.py — a detekt baseline may shrink, never grow. | hk.pkl; ci:ci.yml; scripts×6 | 13 | test_check_baseline_ratchet.py | KEEP |
| `check-build-output-readers.py` | check-build-output-readers.py — a step that reads build output must read it first. | hk.pkl; ci:ci.yml; scripts×4 | 6 | test_check_build_output_readers.py | KEEP (cross-surface CI/workflow policy) |
| `check-checkout-invariants.py` | check-checkout-invariants.py — the checkout has to be able to work. | hk.pkl; ci:ci.yml; scripts×1 | 4 | no | KEEP |
| `check-compose-stability-config.py` | check-compose-stability-config.py — the stability contract must name real types, and be wired. | hk.pkl; ci:ci.yml; scripts×2 | 4 | test_check_compose_stability_config.py | KEEP |
| `check-coverage-contract.py` | check_coverage_contract.py — what the coverage job promises, in three facts. | hk.pkl; ci:ci.yml | 2 | no (cluster wrapper; members have tests) | KEEP (cluster wrapper over coverage policy members; #3724) |
| `check-coverage-floor-declaration.py` | check-coverage-floor-declaration.py — the coverage floor is declared where Kover reads it. | scripts×4 | 7 | test_check_coverage_floor_declaration.py | KEEP (Gradle-model/policy gate; #3724 disposition) |
| `check-coverage-task-list.py` | check-coverage-task-list.py — the coverage report measures every module that is in it. | ci:ci.yml; scripts×3 | 2 | test_check_coverage_task_list.py | KEEP (Gradle-model/policy gate; #3724 disposition) |
| `check-coverage-timeout.py` | check-coverage-timeout.py — the coverage job's timeout covers the measured cost. | scripts×4 | 2 | test_check_coverage_timeout.py | KEEP (Gradle-model/policy gate; #3724 disposition) |
| `check-dead-settings.py` | Find persisted settings that are collected, displayed, and read by no feature. | hk.pkl; ci:ci.yml; scripts×2 | 4 | test_check_dead_settings.py | KEEP |
| `check-detekt-registrations.py` | check-detekt-registrations.py — validate the custom detekt rule registry. | hk.pkl; ci:ci.yml; just; scripts×4 | 7 | test_check_detekt_registrations.py | KEEP |
| `check-di-fixture-sync.py` | check-di-fixture-sync.py — the DI fixture table must match the Koin definitions. | hk.pkl; ci:ci.yml; scripts×2 | 2 | test_check_di_fixture_sync.py | KEEP |
| `check-doc-dead-refs.py` | check-doc-dead-refs.py — find references to files that no longer exist. | hk.pkl; ci:ci.yml; scripts×7 | 22 | test_check_doc_dead_refs.py | KEEP |
| `check-flaky-tests.py` | check-flaky-tests.py — classify a test run against the previous one. | ci:ci.yml,flake.yml; scripts×4 | 10 | test_check_flaky_tests.py | KEEP |
| `check-gate-tooling-origin.py` | no-sgate: this script asks where the importable `sgate` comes from, so it | scripts×2 | 6 | test_check_gate_tooling_origin.py | KEEP |
| `check-gradle-test-population.py` | check-gradle-test-population.py — one test population per job, or the gate is noise. | hk.pkl; ci:ci.yml; scripts×5 | 6 | test_check_gradle_test_population.py | KEEP (cross-surface workflow/hk/property policy; #3724) |
| `check-instrumented-class.py` | check-instrumented-class.py — one class of the device tier, held to a verdict. | ci:android-device-tests.yml; scripts×2 | 3 | test_check_instrumented_class.py | KEEP |
| `check-instrumented-test-floor.py` | check-instrumented-test-floor.py — the instrumented suite's floor, and the ratchet on it. | hk.pkl; ci:android-device-tests.yml; scripts×3 | 4 | test_check_instrumented_test_floor.py | KEEP |
| `check-maestro-flow-catalogue.py` | check-maestro-flow-catalogue.py — the flow catalogue must match the tree. | hk.pkl; ci:ci.yml; scripts×2 | 4 | test_check_maestro_flow_catalogue.py | KEEP |
| `check-maestro-flow-qualification.py` | check-maestro-flow-qualification.py — a flow in a blocking scope is qualified. | hk.pkl; ci:ci.yml; scripts×3 | 17 | test_check_maestro_flow_qualification.py | KEEP |
| `check-maestro-keyboard-commands.py` | The defect this gate holds closed | hk.pkl; ci:ci.yml; scripts×2 | 5 | test_check_maestro_keyboard_commands.py | KEEP |
| `check-maestro-screen-geometry.py` | The defect this gate holds closed | hk.pkl; ci:ci.yml; scripts×2 | 4 | test_check_maestro_screen_geometry.py | KEEP |
| `check-maestro-seeded-titles.py` | check-maestro-seeded-titles.py — a seeded fixture title carries no template variable. | hk.pkl; ci:ci.yml; scripts×2 | 2 | test_check_maestro_seeded_titles.py | KEEP |
| `check-maestro-smoke-suite.py` | check-maestro-smoke-suite.py — the smoke suite is what the doc says it is. | hk.pkl; ci:ci.yml,e2e.yml; scripts×3 | 3 | test_check_maestro_smoke_suite.py | KEEP |
| `check-memory-budget.py` | check-memory-budget.py — every test task runs with the heap the record holds. | hk.pkl; ci:ci.yml; scripts×2 | 2 | test_check_memory_budget.py | KEEP |
| `check-mobile-isolation.py` | check-mobile-isolation.py — the mobile build carries no external-agent code. | hk.pkl; ci:ci.yml; scripts×2 | 1 | test_check_mobile_isolation.py | KEEP |
| `check-openspec-stale.py` | (no docstring) | scripts×1 | 2 | test_check_openspec_stale.py | KEEP |
| `check-pro-licence-boundary.py` | check-pro-licence-boundary.py — prove the Apache-2.0 half contains no `pro` code. | hk.pkl; ci:ci.yml; just; scripts×5 | 4 | test_check_pro_licence_boundary.py | KEEP |
| `check-provenance.py` | check-provenance.py — a derivation marker in production code must be registered. | hk.pkl; ci:ci.yml; just; scripts×2 | 5 | test_check_provenance.py | KEEP |
| `check-rebase-compiles.py` | (no docstring) | ci:ci.yml; scripts×2 | 1 | test_check_rebase_compiles.py | KEEP |
| `check-release-tags.py` | check-release-tags.py — every release must be able to describe itself. | hk.pkl; ci:ci.yml,release.yml; scripts×2 | 5 | test_check_release_tags.py | KEEP |
| `check-resource-bundle-parity.py` | check-resource-bundle-parity.py — a locale bundle has every key the default one has. | hk.pkl; ci:ci.yml; scripts×2 | 1 | test_check_resource_bundle_parity.py | KEEP |
| `check-room-schema-integrity.py` | check-room-schema-integrity.py — prove the declared schema, the exported | hk.pkl; ci:ci.yml; scripts×4 | 14 | test_check_room_schema_integrity.py | KEEP |
| `check-rule-intent.py` | check-rule-intent.py — a rule that reports findings must be a rule you chose. | hk.pkl; ci:ci.yml; scripts×3 | 5 | test_check_rule_intent.py | KEEP |
| `check-selectable-text-coverage.py` | Find text surfaces that are neither selectable nor classified. | hk.pkl; ci:ci.yml; scripts×1 | 3 | no | KEEP |
| `check-shell-inventory.py` | check-shell-inventory.py — every tracked shell entrypoint has a disposition. | hk.pkl; ci:ci.yml; scripts×2 | 3 | test_check_shell_inventory.py | KEEP |
| `check-slow-tests-ran.py` | check-slow-tests-ran.py — every `@Tag("slow")` class ran in the full suite. | ci:ci.yml; scripts×3 | 5 | test_check_slow_tests_ran.py | KEEP |
| `check-source-roots-fixtures.py` | check-source-roots-fixtures.py — what the build says about the fixtures. | scripts×3 | 3 | test_check_source_roots_fixtures.py | KEEP |
| `check-source-roots.py` | check-source-roots.py — the source roots inventory against the build. | scripts×7 | 5 | test_check_source_roots.py | KEEP (Gradle-model/policy gate; #3724 disposition) |
| `check-spec-requirement-traceability.py` | check-spec-requirement-traceability.py — every requirement in a spec is traced, and every check a spec promises exists. | hk.pkl; ci:ci.yml; scripts×2 | 1 | test_check_spec_requirement_traceability.py | KEEP |
| `check-supabase-schema-integrity.py` | check-supabase-schema-integrity.py — the versioned sync schema is self-consistent. | hk.pkl; ci:ci.yml; scripts×2 | 3 | test_check_supabase_schema_integrity.py | KEEP |
| `check-suppression-intent.py` | check-suppression-intent.py — a file-level suppression must say what it is hiding. | hk.pkl; ci:ci.yml; scripts×2 | 5 | test_check_suppression_intent.py | KEEP |
| `check-sync-allowlist-regenerated.py` | (no docstring) | hk.pkl; ci:ci.yml; scripts×3 | 6 | test_check_sync_allowlist_regenerated.py | KEEP |
| `check-test-profiles.py` | check-test-profiles.py — the profiles are declared, and the declaration is true. | hk.pkl; ci:ci.yml; scripts×2 | 4 | test_check_test_profiles.py | KEEP |
| `check-test-runs.py` | check-test-runs.py — fail when a test run executed fewer tests than the baseline. | hk.pkl; ci:ci.yml; scripts×14 | 24 | test_check_test_runs.py | KEEP |
| `check-test-task-inputs.py` | check-test-task-inputs.py — a test task that reads a tree must declare it as an input. | hk.pkl; ci:ci.yml; scripts×5 | 9 | test_check_test_task_inputs.py | KEEP (Gradle-model/policy gate; #3724 disposition) |
| `check-touch-targets.py` | check-touch-targets.py — a touch target is 48 dp, and the order of the modifiers decides it. | hk.pkl; ci:ci.yml; scripts×2 | 3 | test_check_touch_targets.py | KEEP |
| `check-traceability-ratchet.py` | check-traceability-ratchet.py — scenario coverage holes may shrink, never grow. | hk.pkl; ci:ci.yml; scripts×3 | 4 | test_check_traceability_ratchet.py | KEEP |
| `check-ui-wait-budgets.py` | check-ui-wait-budgets.py — one number for the wait, in every layer that waits. | hk.pkl; ci:ci.yml; scripts×3 | 7 | test_check_ui_wait_budgets.py | KEEP |
| `check-workflow-env-context.py` | check-workflow-env-context.py — every `${{ env.X }}` in a workflow must resolve. | hk.pkl; ci:ci.yml; scripts×2 | 3 | test_check_workflow_env_context.py | KEEP (cross-surface CI/workflow policy) |
| `check-workflow-exit-status.py` | check-workflow-exit-status.py — a `run:` block must not swallow its exit status. | hk.pkl; ci:ci.yml; scripts×3 | 2 | test_check_workflow_exit_status.py | KEEP (cross-surface CI/workflow policy) |
| `check_adr_status.py` | check_adr_status.py — catch ADR drift, not re-check what the writer enforces. | ci:ci.yml; scripts×4 | 11 | no | KEEP |
| `ci-verdict.py` | ci-verdict.py — the CI verdict of a commit, a branch or a pull request. | scripts×2 | 6 | test_ci_verdict.py | KEEP |
| `compare-test-selection.py` | compare-test-selection.py — what the change to the selector changed. | scripts×2 | 3 | test_compare_test_selection.py | KEEP |
| `dependabot_bump.py` | (deleted 2026-12-17) Dependabot PR bump classifier; removed with Dependabot→Renovate migration. | — | 0 | no | DELETE |
| `dependency_decision.py` | (deleted 2026-12-17) dependency decision table reader for Dependabot auto-merge; removed with Dependabot→Renovate migration. | — | 0 | no | DELETE |
| `detekt-summary.py` | detekt-summary.py — the detekt findings, in a form that fits in a screen. | scripts×1 | 3 | no | KEEP |
| `docs_tree.py` | docs_tree.py — draw `docs/` as a bounded tree for the orientation layer. | scripts×2 | 3 | test_docs_tree.py | KEEP |
| `document_corpus.py` | document_corpus.py — the single place that knows what the document corpora are. | scripts×2 | 3 | test_document_corpus.py | KEEP |
| `e2e-shard-plan.py` | e2e-shard-plan.py — which flows a nightly shard holds, and how to run it locally. | ci:ci.yml,e2e.yml; scripts×3 | 5 | test_e2e_shard_plan.py | KEEP |
| `fetch-ci-failures.py` | fetch-ci-failures.py — the failures of a CI run, read from its artifacts. | scripts×2 | 4 | test_fetch_ci_failures.py | KEEP |
| `find-unwired-surfaces.py` | Find surfaces that are fully implemented but wired to nothing. | scripts×3 | 55 | test_find_unwired_surfaces.py | KEEP |
| `frame_time_evidence.py` | frame_time_evidence.py — the rule of a complete measurement. | — | 7 | test_publish_frame_time_evidence.py | KEEP |
| `gen-detekt-rule-table.py` | Generate the rule inventory table in the detekt-rules-authoring skill from source. | hk.pkl; ci:ci.yml; scripts×2 | 4 | test_gen_detekt_rule_table.py | KEEP |
| `gen-detekt-rules-config.py` | Regenerate config/detekt/detekt-rules-module.yml from config/detekt/detekt.yml. | hk.pkl; ci:ci.yml; scripts×3 | 3 | test_gen_detekt_rules_config.py | KEEP |
| `gen-detekt-typed-baselines.py` | Write the type-resolution detekt baselines of the modules. | scripts×2 | 3 | test_gen_detekt_typed_baselines.py | KEEP |
| `generate-hk-pkl.py` | generate-hk-pkl.py — keep hk.pkl's pinned hk version in lockstep with mise.toml. | scripts×2 | 4 | test_generate_hk_pkl.py | KEEP |
| `git_changed.py` | Shared helpers for "files this change touches" (lint-changed). | scripts×2 | 2 | test_git_changed.py | KEEP |
| `gitenv_loader.py` | gitenv_loader.py — load sgate.gatekit.gitenv by path when the package is out of reach. | — | 2 | (indirect) | KEEP |
| `gradle-daemons.py` | gradle-daemons.py — which Gradle daemons are running, and where. | scripts×2 | 2 | test_gradle_daemons.py | KEEP (local process/worktree Gradle isolation) |
| `gradle-slot.py` | gradle-slot.py — run a command while holding one of N machine slots. | just; scripts×2 | 2 | test_gradle_slot.py | KEEP (local process/worktree Gradle isolation) |
| `gradle-stop-all.py` | gradle-stop-all.py — stop the Gradle daemons of every worktree. | just; scripts×2 | 2 | test_gradle_stop_all.py | KEEP (local process/worktree Gradle isolation) |
| `gw-progress.py` | gw-progress.py — run `./gw` with a live progress line. | scripts×2 | 2 | test_gw_progress.py | KEEP |
| `instrumented-run-summary.py` | instrumented-run-summary.py — what the instrumented tier actually did, in words. | ci:android-device-tests.yml; scripts×1 | 3 | no | KEEP |
| `junit-annotations.py` | junit-annotations.py — turn JUnit results into GitHub annotations. | ci:ci.yml; scripts×4 | 6 | test_junit_annotations.py | KEEP |
| `kover-markdown-table.py` | Parse Kover XML reports and emit a markdown coverage table. | scripts×2 | 4 | test_kover_markdown_table.py | KEEP (repo-specific Kover XML->MD renderer) |
| `ktlint-lint.py` | ktlint-lint.py — the Kotlin formatting gate, run by the ktlint CLI. | hk.pkl; ci:autofix.yml,ci.yml; just; scripts×5 | 13 | no (indirect via lint-changed/CI usage; test gap) | KEEP (scoped/CI adapter until plugin parity proven; #3723) |
| `lint-autofix.py` | lint-autofix.py — apply detekt's own corrections to the working tree. | ci:autofix.yml; scripts×2 | 4 | test_lint_autofix.py | KEEP |
| `lint-changed.py` | lint-changed.py — the scoped lint: ktlint and detekt over the changed files. | hk.pkl; just; scripts×4 | 9 | test_lint_changed_gitpython.py | KEEP (changed-file contract; #3723) |
| `maestro-allure.py` | maestro-allure.py — converts existing Maestro JUnit artifacts into Allure results. | ci:e2e.yml; scripts×2 | 2 | test_maestro_allure.py | KEEP |
| `maestro-flow-timings.py` | maestro-flow-timings.py — how long each Maestro flow takes. | ci:ci.yml,e2e.yml; scripts×3 | 2 | test_maestro_flow_timings.py | KEEP |
| `maestro-flows.py` | maestro-flows.py — run the Maestro UI flows of this checkout. | hk.pkl; scripts×2 | 4 | test_maestro_flows.py | KEEP |
| `maestro-qualify-flows.py` | maestro-qualify-flows.py — qualify new or changed Maestro flows by repeat runs. | scripts×3 | 15 | no | KEEP |
| `mcp-toolbox-usage.py` | mcp-toolbox-usage.py — what the agents actually called. | scripts×2 | 7 | test_mcp_toolbox_usage.py | KEEP |
| `measure-baseline-composition.py` | measure-baseline-composition.py — where the detekt suppressions actually are. | just; scripts×2 | 2 | test_measure_baseline_composition.py | KEEP |
| `measure-compose-frame-time.py` | Measure Android frame times for the app's primary screens. | scripts×3 | 9 | test_measure_compose_frame_time.py | KEEP |
| `measure-flake-rate.py` | measure-flake-rate.py — measure the per-test flake rate over N repeated runs. | ci:flake.yml; scripts×2 | 3 | test_measure_flake_rate.py | KEEP |
| `measure-generator-resources.sh` | Measures the cost of the synthetic dataset generator (#3449). | scripts×1 | 2 | no | KEEP |
| `merge-bench-reports.py` | Merges the reports of several runs of the generator benchmark (#3449). | scripts×3 | 1 | test_merge_bench_reports.py | KEEP |
| `normalize-adr-frontmatter.py` | normalize-adr-frontmatter.py — report (or repair) YAML frontmatter in all ADR files. | scripts×4 | 5 | test_normalize_adr_frontmatter.py | KEEP |
| `openspec-import-all.py` | (no docstring) | scripts×4 | 10 | test_openspec_import_all.py | KEEP |
| `package-dependency-graph.py` | Generate the package and declared-Gradle dependency inventory for #3505. | scripts×2 | 1 | test_package_dependency_graph.py | KEEP (package/import graph + Gradle declaration projection; #3725) |
| `print-source-tree.py` | print-source-tree.py — emit core/ and feature/ package trees as markdown. | just; scripts×1 | 5 | no | KEEP |
| `print-test-failures.py` | print-test-failures.py — the failures of a Gradle test run, as text. | hk.pkl; scripts×3 | 6 | test_print_test_failures.py | KEEP |
| `probe-packaged-tool-server.py` | probe-packaged-tool-server.py — determine HOW the MCP tool server can be launched | scripts×2 | 2 | test_probe_packaged_tool_server.py | KEEP |
| `prune-merged-branches.py` | prune-merged-branches.py — remove local branches whose pull request was merged. | scripts×2 | 3 | test_prune_merged_branches.py | KEEP |
| `publish-android-frame-time-evidence.py` | Publish the Android frame-time evidence from the report of the script. | scripts×2 | 5 | (indirect) | KEEP |
| `publish-desktop-frame-time-evidence.py` | Publish the desktop frame-time evidence from the runs of the test. | scripts×2 | 10 | (indirect) | KEEP |
| `push.sh` | scripts/push.sh — a push that keeps git's exit code. | scripts×2 | 3 | test_push_sh.py | KEEP |
| `ram-bench.py` | ram-bench.py — JVM/Linux RAM measurement for the Singularity Todo desktop app. | just; scripts×2 | 3 | test_ram_bench.py | KEEP |
| `refresh-decisions-digest.py` | refresh-decisions-digest.py — generate the decision digests from ADR entries. | just; scripts×6 | 18 | test_refresh_decisions_digest.py | KEEP |
| `refresh-issues-snapshot.py` | refresh-issues-snapshot.py — fetch all issues and write a local snapshot. | just; scripts×1 | 2 | no | KEEP |
| `release_version.py` | release_version — the version logic of `.github/workflows/release.yml`. | ci:release.yml; scripts×3 | 5 | test_release_version.py | KEEP |
| `render-adr-tools-section.py` | render-adr-tools-section.py — write the "ADR tools" block into the agent skills. | scripts×2 | 8 | test_render_adr_tools_section.py | KEEP |
| `render-android-frame-time-table.py` | Render the Android results table of the document from the report. | scripts×3 | 2 | (indirect) | KEEP |
| `render_rustore_icon.py` | Render the RuStore icon (512x512 PNG) from the adaptive icon sources. | scripts×2 | 2 | test_render_rustore_icon.py | KEEP |
| `resolve_stale_adr_status.py` | resolve_stale_adr_status.py — verify the one-shot stale-status migration of 2026-10-05. | scripts×1 | 1 | no | INVESTIGATE |
| `run-android-restart-proof.py` | Prove on a device that committed data survives the death of the process that wrote it. | scripts×2 | 1 | test_run_android_restart_proof.py | KEEP |
| `run-android-ui-tests.py` | Run Android UI instrumentation tests on a connected device. | ci:android-device-tests.yml; just; scripts×6 | 13 | test_run_android_ui_tests.py | KEEP |
| `run-evals.py` | run-evals.py — workflow evals runner. | just; scripts×1 | 3 | no | KEEP |
| `run-maestro-e2e.py` | Run Maestro E2E flows on a device acquired via ensure-emulator. | ci:e2e.yml; scripts×5 | 11 | test_run_maestro_e2e_script.py | KEEP |
| `scanning.py` | scanning.py — import repository scanners from a gate script. | scripts×5 | 5 | (indirect) | KEEP |
| `session-start-check.py` | session-start-check.py — the automated session-start check. | scripts×2 | 2 | test_session_start_check.py | KEEP |
| `setup-gradle-home.py` | Build this worktree's private Gradle user home, and link back to the real one. | scripts×4 | 2 | test_setup_gradle_home.py | KEEP (local process/worktree Gradle isolation) |
| `setup-local-supabase.py` | setup-local-supabase.py — bootstrap a local Supabase stack for E2E testing. | scripts×2 | 2 | test_setup_local_supabase.py | KEEP |
| `staged-tree.py` | no-sgate: this script must run when the gate tooling is foreign or missing — | scripts×2 | 4 | test_staged_tree.py | KEEP |
| `step-duration-report.py` | Aggregates step durations from desktop test step-recorder output. | scripts×1 | 6 | no | KEEP |
| `store-capture.py` | Capture the store screenshots locally, and check what came out. | ci:store-screenshots.yml; just; scripts×4 | 3 | test_store_capture.py | KEEP |
| `store-render.py` | Render the store screenshots from the raw captures, and check what came out. | ci:store-screenshots.yml; just; scripts×3 | 2 | test_store_render.py | KEEP |
| `test-evidence.py` | test-evidence.py — what failed, and where the evidence for it is. | ci:android-device-tests.yml,ci.yml,e2e.yml; scripts×7 | 5 | test_test_evidence.py | KEEP |
| `test-impact-map.py` | test-impact-map.py — which tests a change actually requires. | hk.pkl; ci:ci.yml; just; scripts×7 | 21 | test_test_impact_map.py | KEEP (repo-specific class selector; #3528 no-go) |
| `toolchain-version.py` | toolchain-version.py — the active version of a tool, as mise resolves it. | ci:easement.yml; scripts×1 | 3 | no | KEEP |
| `update-frame-time-doc-tables.py` | Write the result tables of the document from the artifacts. | scripts×2 | 2 | (indirect) | KEEP |
| `verify-consumer-boundary.py` | Judge the consumer fixture's resolved dependency graph against the allowed set. | scripts×2 | 4 | test_verify_consumer_boundary.py | KEEP |
| `verify-large-restore.py` | Restore a synthetic backup into the Android app and check what came out. | scripts×3 | 8 | test_verify_large_restore.py | KEEP |
| `verify-source-roots-configuration-cache.py` | no-sgate: this script measures the configuration cache of one Gradle task — it | ci:ci.yml; scripts×2 | 3 | test_verify_source_roots_configuration_cache.py | KEEP (measures Gradle CC behavior for source-roots contract) |

### ci (13)

| Entry point | Purpose | Callers (declared surfaces + scripts refs) | Doc/skill mentions | Test | Disposition |
|---|---|---|---:|---|---|
| `ci/allure_deploy.py` | allure_deploy.py — check that the deploy published what it was asked to. | ci:ci.yml; scripts×3 | 2 | test_allure_deploy.py | KEEP |
| `ci/allure_pages.py` | Allure Pages publication: history bootstrap, manifest, monotonic latest, and validation. | ci:ci.yml; scripts×3 | 8 | test_allure_pages.py | KEEP |
| `ci/allure_report_build.py` | allure_report_build.py — build the Allure report and the publish tree ourselves. | ci:ci.yml; scripts×3 | 3 | test_allure_report_build.py | KEEP |
| `ci/allure_report_link.py` | allure_report_link.py — link the published Allure report on the merged PR and its issues. | ci:ci.yml; scripts×4 | 5 | test_allure_report_link.py | KEEP |
| `ci/check-agent-review.py` | no-sgate: this check does not go through `sgate.commands.base.run` — it asks | scripts×4 | 7 | test_check_agent_review.py | KEEP |
| `ci/check-concurrency-classes-ran.py` | check-concurrency-classes-ran.py — every named test class really ran a test. | ci:ci.yml; scripts×2 | 2 | test_check_concurrency_classes_ran.py | KEEP |
| `ci/check-maestro-results.py` | check-maestro-results.py — measure a Maestro run against a committed floor. | ci:e2e.yml; scripts×3 | 10 | test_check_maestro_results.py | KEEP |
| `ci/check-profile-reset-inventory.py` | check-profile-reset-inventory.py — keep the profile reset's table list true. | hk.pkl; ci:ci.yml; scripts×2 | 4 | test_check_profile_reset_inventory.py | KEEP |
| `ci/check-tag-entity-normalized.py` | Fail if a TagEntity(...) construction omits nameNormalized. | hk.pkl; ci:ci.yml | 1 | no | KEEP |
| `ci/detekt-auto-fix.py` | detekt-auto-fix.py — run detekt --auto-correct, commit the result, push it. | ci:ci.yml; just; scripts×2 | 3 | test_detekt_auto_fix.py | KEEP |
| `ci/github_api.py` | github_api.py — the GitHub API client the CI helpers talk through. | scripts×1 | 2 | no | KEEP |
| `ci/provision-avd.py` | provision-avd.py — make an Android emulator, its system image and its AVD exist | ci:_setup-avd.yml,android-device-tests.yml,e2e.yml,store-screenshots.yml; scripts×3 | 3 | test_provision_avd.py | KEEP |
| `ci/validate-maestro-selectors.py` | (no docstring) | hk.pkl; ci:ci.yml,e2e.yml; scripts×5 | 9 | test_validate_maestro_selectors.py | KEEP |

### release (9)

| Entry point | Purpose | Callers (declared surfaces + scripts refs) | Doc/skill mentions | Test | Disposition |
|---|---|---|---:|---|---|
| `release/install-and-smoke-msi.ps1` | install-and-smoke-msi.ps1 — install an MSI-built Singularity and run it. | ci:release.yml; scripts×1 | 1 | no | KEEP |
| `release/install-and-smoke.py` | install-and-smoke.py — install a packaged Singularity build and run it. | ci:release.yml; scripts×2 | 2 | test_install_and_smoke.py | KEEP |
| `release/rpm_repository.py` | rpm_repository.py - turn the release RPM into a signed DNF repository. | ci:release.yml; scripts×3 | 3 | test_rpm_repository.py | KEEP |
| `release/smoke-rpm-repository.sh` | Run the Fedora HTTPS clean-install/upgrade smoke against one repository URL. | ci:release.yml; scripts×2 | 1 | no | KEEP |
| `release/verify-production-rollback.sh` | Prove production is back at the repository tree saved before promotion. | ci:release.yml; scripts×3 | 1 | test_verify_production_rollback.py | KEEP |
| `release/verify-rpm-prerelease-order.py` | Prove RPM orders prerelease versions below their final release. | — | 2 | no | KEEP |
| `release/verify-rpm-repository.py` | Verify an HTTPS DNF repository with a real Fedora package manager. | scripts×3 | 2 | test_verify_rpm_repository.py | KEEP |
| `release/verify-staging-gone.sh` | Prove a run-scoped staging repository is no longer publicly readable. | ci:release.yml; scripts×4 | 1 | test_verify_staging_gone.py | KEEP |

### hooks (2)

| Entry point | Purpose | Callers (declared surfaces + scripts refs) | Doc/skill mentions | Test | Disposition |
|---|---|---|---:|---|---|
| `scripts/hooks/install-hooks.sh` | Install this repository's Git hooks into this worktree. | just; scripts×1 | 4 | test_setup_hooks.py | KEEP |
| `scripts/hooks/post-checkout-tasks.sh` | post-checkout tasks: give this worktree its own Gradle user home | .githooks/post-checkout; scripts×1 | 3 | test_lifecycle_hooks.py | KEEP |

### lint (1)

| Entry point | Purpose | Callers (declared surfaces + scripts refs) | Doc/skill mentions | Test | Disposition |
|---|---|---|---:|---|---|
| `lint/normalize-when-blank-lines.py` | Normalise the blank lines between `when` branches. | — | 2 | no | KEEP |

### documentation (3)

| Entry point | Purpose | Callers (declared surfaces + scripts refs) | Doc/skill mentions | Test | Disposition |
|---|---|---|---:|---|---|
| `documentation/backtest.py` | One-off backtest harness: for each commit in a range, list affected concepts. | just; scripts×1 | 1 | no | KEEP |
| `documentation/benchmark.py` | AI benchmark harness for stale-knowledge detection (plan §6). | — | 2 | no | KEEP |
| `documentation/check.py` | check.py — documentation knowledge concept status checker (Phase 1a spike). | scripts×4 | 10 | test_check_adr_references.py | KEEP |

## Shared library modules at the scripts root

These seven are entry points by location but not by use: they have no
`__main__` guard and are imported by other scripts. They are the "shared
mechanism" layer that already exists. **All seven: KEEP** — each is the single
owner of a mechanism, and the one bootstrap that remains duplicated (A5) is
deliberately not folded into them.

| Module | Importers | Role |
|---|---|---|
| `scripts/gitenv_loader.py` | 6 | load `sgate.gatekit.gitenv` by path when the package is out of reach |
| `scripts/scanning.py` | 5 | import `scanners` from a gate script |
| `scripts/package-binding.py` | 3 | bind the editable packages to this checkout |
| `scripts/frame_time_evidence.py` | 4 | the rule of a complete measurement |
| `scripts/arch_suite.py` | 4 | the architecture suite's declaration |
| `scripts/git_changed.py` | 2 | changed paths via GitPython |
| `scripts/docs_tree.py` | 1 | the bounded `docs/` tree |

`scripts/checkout-entry.py` is the exception: no guard, but it is the runner
`./sg` and `./rm` load by path, so it is an entry point with two callers.

## Findings

### A1 — One entry point has no caller at all

`scripts/documentation/backtest.py` is a one-off backtest harness: for each
commit in a revision range it lists the knowledge concepts whose declared
sources changed. No workflow, hk step, Just recipe, hook, test, script or
document names it. Its sibling `scripts/documentation/check.py` is the
documentation gate and is widely used; `benchmark.py` at least has
`docs/how-to/ai-benchmark.md`.

**Disposition: INVESTIGATE → resolved as WIRE (2026-12-12).** It is reachable
now as `just scripts::docs-backtest [range]`, and the recipe names the consumer:
whoever asks whether the docs index would have flagged the right concepts for
a commit range. Verified: `just scripts::docs-backtest HEAD~2..HEAD` prints the
CSV.

### A2 — The one-shot migration verifier

`scripts/resolve_stale_adr_status.py` verifies the 2026-10-05 stale-ADR-status
migration. It writes nothing (it was reduced to a check in #518) and nothing
invokes it. It is named only in code comments (`AdrCorpus.kt`, `AdrStorage.kt`,
`config/docs/adr-corpus.json`) as the historical second reader that drifted.

**Disposition: INVESTIGATE (still open).** The migration is history and its
record lives in the ADRs and in the corpus contract. The script is a candidate
for deletion, but it encodes the classification of 24 ADRs that no other file
repeats, so a human should decide whether that table is worth keeping before it
goes. Deliberately not deleted by this change: deleting it would throw away the
only copy of that classification.

### A10 — #3722/#3726 current-tree disposition summary (2026-12-17)

This refresh rechecked the #3722 candidates against current callers/tests on
`82375dab393` (no code migrations/deletions performed):

- **MOVE_TO_GRADLE (not migrated now):** none proven safe/equivalent in this refresh.
  Closest candidate is `check-source-roots.py`, but it already consumes the
  Gradle-generated model (`writeSourceRootsModel`) and adds policy judgment over
  TSV/exclusions; moving judgment into build logic would duplicate policy, not
  remove a second parser.
- **KEEP (cross-surface/repo policy):** `check-gradle-test-population.py`,
  `check-build-output-readers.py`, `check-workflow-exit-status.py`,
  `check-workflow-env-context.py`, `check-coverage-timeout.py`,
  `check-coverage-floor-declaration.py`, `check-coverage-task-list.py` (+ cluster
  wrapper `check-coverage-contract.py`), `check-test-task-inputs.py` (declared
  input/property contract not exposed as a Gradle model).
- **REPLACE_WITH_MAINTAINED_TOOL (candidate, not executed):** `ktlint-lint.py`
  full-tree/CI path may move to `org.jlleitschuh.gradle.ktlint` only after
  parity proof (#3723). `lint-changed.py` stays custom for exact changed-file
  semantics unless path-scoped Gradle equivalent is proven.
- **KEEP (custom by design):** `changed-modules.py`, `test-impact-map.py` (#3528
  no-go), `package-dependency-graph.py` package/import graph (#3725 spike only
  for Gradle dependency-hygiene subset), `kover-markdown-table.py` (repo-specific
  renderer), Gradle worktree/process helpers (`gradle-slot/daemons/stop-all`,
  `setup-gradle-home`).
- **ALREADY_REDUNDANT (deleted before this refresh):** `check-build-toolchain-matrix.py`,
  `build-version-catalog-gate.py` (and their tests).
- **INVESTIGATE:** `resolve_stale_adr_status.py` (no caller; historical migration
  evidence only).

No script deletions/migrations were made as part of #3726; this is evidence + disposition only.

### A3 — One JUnit XML reader is declared, and it is now the only one

`scripts/src/traceability/junit_xml.py` is the JUnit XML reader. It has real
contracts (`TestCaseResult` with `classname`, `name`, `status`, `time`,
`message`, `file`, `flaky_attempts`, `stacktrace`, `timestamp`, plus `suite` and
`raw_status` added for the consumers below; malformed files are reported and
skipped by the tolerant reader, never raised) and is imported by
`check-flaky-tests.py`, `fetch-ci-failures.py`, `junit-annotations.py`,
`maestro-allure.py`, `measure-flake-rate.py`, `print-test-failures.py`,
`test-evidence.py`, `ci/check-concurrency-classes-ran.py`, and now
`check-instrumented-test-floor.py`, `check-slow-tests-ran.py`,
`check-test-runs.py`, `ci/check-maestro-results.py`,
`instrumented-run-summary.py`, `maestro-flow-timings.py`,
`maestro-qualify-flows.py`, `pre-push-ratchet.py`.

**Disposition: CONSOLIDATE (mechanism only) → DONE (2026-12-12).** The eight
remaining scripts now read through the shared module. The mechanisms added to
it are `parse_junit_file_raw` (the document, for callers that judge suite
attributes) and `JUNIT_READ_ERRORS` (the errors a read can raise, so no caller
imports ElementTree). The gates kept their policies, which the tests pin:

| Script | Reader | Policy kept | Test |
|---|---|---|---|
| `check-test-runs.py` | raw | `<testsuite>` attributes `tests`, `skipped`, `failures`; `[jvm]` suffix stripped | existing suite |
| `check-slow-tests-ran.py` | raw | per-suite `skipped` counts keyed by class, target suffix stripped | existing suite |
| `check-instrumented-test-floor.py` | tolerant | `classname` → `class` fallback; the `skipped` child as names | existing suite |
| `instrumented-run-summary.py` | strict | unreadable reports counted, not zeroed | existing suite |
| `ci/check-maestro-results.py` | strict | `file` as the flow identity; a finding for an unreadable report | existing suite |
| `maestro-flow-timings.py` | tolerant | per-case `time`; a non-positive time is skipped, not recorded as a free flow | existing suite |
| `maestro-qualify-flows.py` | strict | `failure`/`error` children and the raw `status`; unreadable report is an infra failure | existing suite |
| `pre-push-ratchet.py` | strict | failure/error ids with the setUp/tearDown special case; an unreadable report says so | existing suite |

The reader is chosen by what the caller does with a malformed report: the
tolerant one skips it (a measurement), the strict one raises (a verdict), and
the raw one hands back the document for callers that judge suite attributes.
`test_junit_xml.py` pins that difference directly.

The full tooling suite is green with these changes (see *Verification* at the
end).

A malformed report is the case where policy still differs, deliberately: the
tolerant reader skips it, while `check-maestro-results` records a finding,
`maestro-qualify-flows` calls it an infra failure, and `pre-push-ratchet` raises.
That difference is policy, and each caller still decides it.

### A4 — Thirteen wired entry points have no test

Named by hk, CI, Just or a hook, and by no test file:
`check-coverage-contract.py`, `check-selectable-text-coverage.py`,
`ci/check-tag-entity-normalized.py`,
`dependabot_bump.py` (deleted), `dependency_decision.py` (deleted),
`instrumented-run-summary.py`, `print-source-tree.py`,
`refresh-issues-snapshot.py`, `release/install-and-smoke-msi.ps1`,
`run-evals.py`.

Two are gates over the coverage contract; one is the ADR status policy;
one is a CI entity check. A gate with no test is a gate whose behaviour is
pinned by nobody. **Disposition: KEEP, with the test gap named.** This is the
same shape as the old audit's F13; it is a list of work, not a defect in the
gate.

### A5 — The `scripts/src` bootstrap is repeated in 71 files

71 non-test files put `scripts/src` on `sys.path` before importing `sgate`,
`scanners` or `traceability`; 17 more put a different directory (their own, or
`scripts/`) on it for a sibling import.
The repository already has the owners of the answers: `scanning.py` for
`scanners`, `gitenv_loader.py` for the git environment, and
`package-binding.py` for binding a checkout's packages (used by
`checkout-entry.py`, `pre-push-ratchet.py`, `run-gate-tests.py`).

**Measured, not proposed.** The two-line insert is the minimum that works before
the package is importable, and a shared helper would need the same bootstrap to
import itself. Consolidating it would add a layer to remove two lines. The
binding, which has semantics (first on the path, not merely on it), is already
one implementation and should stay one. **Disposition: KEEP as is; do not
consolidate.**

### A6 — Device primitives are still duplicated in the standalone E2E runner

`scripts/run-maestro-e2e.py` carries its own `try_run`, `device_alive`,
device discovery and wake/unlock/IME calls, while `emulator/_device.py` and
`emulator/maestro/` implement the same primitives for the packaged runner. The
two differ on purpose: the package's `try_run_detailed` distinguishes a timeout
from a failure, and the standalone `device_alive` probes with `echo ping` where
the packaged one does not.

This is already filed as **#3482** (verify and consolidate only equivalent
behaviour). The audit does not duplicate it. **Disposition: KEEP**, owned by
issue #3482.

### A7 — Two Maestro keyboard validators; one is a duplicate

`check-maestro-hidekeyboard.py` and `check-maestro-keyboard-commands.py` both
read the Maestro flows to judge `hideKeyboard` placement, from different sides
(precedes an input vs. has something to hide). This is already **#3365**.
**Disposition: DONE (#3365)** — `check-maestro-hidekeyboard.py` and its test
are gone; the YAML-aware, stateful `check-maestro-keyboard-commands.py` owns the
rule alone. Do not create a third implementation.

### A8 — The shell surface has its own disposition gate

Seven shell entry points live under `scripts/`, and the repository root has
more (`gw`, `sg`, `rm`, `check.sh`, hooks). Their dispositions are
`docs/architecture/shell-inventory.md`, enforced by
`scripts/check-shell-inventory.py` (hk and CI). This document does not repeat
them. #3355 owns the remaining shell cleanup. **Disposition: KEEP, delegated.**

### A9 — The packaging and environment work is tracked elsewhere

`scripts/src/pyproject.toml` + `scripts/src/uv.lock` define an installable
project, while `scripts/ci/setup-local-tools.py` still owns a per-checkout venv
lifecycle and tool symlinking. #3262 owns the uv project environment, including
installed-wheel verification. The test-evidence/reporting scripts
(`test-evidence.py`, `junit-annotations.py`, `instrumented-run-summary.py`,
`maestro-allure.py`, `test-evidence` helpers) are #2762's scope. **Disposition:
KEEP, delegated.**

## What was measured and rejected

**REPLACE candidates.** The issue asks for a maintained tool to be named before
a custom implementation is removed. This round found no family where the
substitution is proven:

- JUnit XML → `junitparser`: already evaluated and rejected in
  `traceability/junit_xml.py`'s docstring, because it drops the `<testcase
  file=…>` attribute the Maestro joins need.
- Kotlin parsing → `tree-sitter-kotlin` / `ast-grep`: rejected with data in ADR
  `2026-10-19-ast-grep-for-kotlin-parsing-in-python-gates` (39 of 1646 files
  mis-parsed).
- YAML → PyYAML: already the parser everywhere it should be; the remaining
  hand parsers are ADR frontmatter (`adr_corpus.frontmatter`) and the Maestro
  tag header (`scanners/maestro_flow`), both of which scan a header for
  specific keys with strict failure behaviour that `safe_load` does not
  reproduce.
- git → GitPython: already the decision of
  `2026-11-12-the-git-operations-are-gitpythons`; one-shot commands stay in
  `subprocess` on purpose.
- GitHub API → `gh`: already the client (`scripts/ci/github_api.py`); there is
  no second HTTP client library to remove.

A replacement without an equivalent-coverage demonstration is a removal, and
this audit does not propose one.

**A count is not a claim.** Every number in this document moves with the tree.
The previous audit's corpus figures (1676 Kotlin files) were true when written
and are now wrong (`git ls-files '*.kt'` is 2974).
This document therefore states the commit it measured and puts a reproduce
command next to every number, rather than leaving a number that only looks
true.

## Linked work (not duplicated here)

| Issue | What it owns |
|---|---|
| #3480 | the parent epic |
| #3262 | uv project environment for the scripts |
| #2762 | extract the test evidence reporter into `scripts/src/evidence` |
| #3365 | remove the duplicate Maestro `hideKeyboard` validator |
| #3354 | the CI meta-framework (closed: dismantled) |
| #3355 | Bash orchestration sweep (closed: minimal shell glue) |
| #3482 | consolidate the E2E device primitives |
| #620 | the earlier JUnit-reader unification (closed; A3 is the remaining list) |
| #819 | the flake-rate measurement finding no JUnit XML (open; a consumer of the reader) |

## Verification

The work this audit implemented was checked at this commit, not by reading:

| Command | Result |
|---|---|
| `python3 -m unittest discover -s scripts/tests` | **4737 tests, OK, 19 skipped** (384 s) |
| `just scripts::docs-backtest HEAD~2..HEAD` | prints the CSV (`fd46b2e2,10,koin`) |
| `easement check` | `easement passed: 0 violation(s), 0 stale, 0 legalized; 3441 files` |
| `rumdl check docs/engineering/script-tooling-audit.md` | no issues |

Changing `junit_xml.TestCaseResult` is a change to a shared contract, so the
full suite was re-run rather than only the touched modules.

## Limits

- Caller evidence is a file-name match over tracked text plus a hand check of
  the four declared surfaces. Dynamic invocation could still hide a caller.
- Manual/external consumers are not exhaustively enumerable; an entry point
  marked KEEP because a document names it is kept on that document's authority,
  not on a measurement of use.
- The test count and every tree count are of this commit; they will
  drift, and the commands above are how they are re-taken.
