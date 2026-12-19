# Script tooling audit

> **Reference, not a procedure.** This is the inventory of the repository's
> tooling under `scripts/`. The row-level inventory below is a snapshot taken
> on 2026-12-12 against `af40cdc2f46` (the `origin/main` base before #3262).
> It goes stale whenever the tooling changes; a change to the tooling updates
> this file in the same commit.
>
> **#3643 delta.** The pre-push hook and the machinery it owned are gone:
> `.githooks/pre-push`, `scripts/pre-push-hook.py`, `scripts/pre-push-verdict.py`,
> `scripts/pre-push-ratchet.py`, `scripts/measure-verdict-cost.py`,
> `scripts/run-gate-tests.py`, `scripts/package-binding.py` and
> `scripts/rumdl-advisory-files.py` are deleted, and the rows below that still
> name them describe the `af40cdc` snapshot, not the current tree. CI judges
> the merge result, and `main` requires it.
>
> **#3637 delta.** `scripts/release_version.py` is gone. semantic-release
> owns the version, the tag and the release notes, so the SemVer parser and
> the prerelease classifier in that module had no remaining job. The Android
> version code is no longer a counter in `config/release/version-code.txt`
> either; it is derived from the commit count by
> `scripts/release/release-versions.sh`, which replaces the module in the
> release table below. The row that still names `scripts/release_version.py`
> describes the `af40cdc` snapshot, not the current tree.
>
> **2026-12-17 delta.** The toolchain matrix gate is gone:
> `scripts/check-build-toolchain-matrix.py` and
> `scripts/tests/test_check_build_toolchain_matrix.py` are deleted, together
> with the documentation page they policed,
> `docs/architecture/build-toolchain-matrix.md`. Nothing replaced them: the
> pinned toolchain is checked by the build, and the pins live in
> `gradle.properties`, `gradle/libs.versions.toml` and the Gradle wrapper.
> The tree now holds 654
> tracked files under `scripts/` and 197 files matching
> `scripts/tests/test_*.py`. The row below that still names the deleted script
> describes the `af40cdc` snapshot, not the current tree. The deletion's own
> ADR is the record.
>
> The same delta removed the `DETEKT_KOTLIN_COMPATIBILITY` table from
> `scripts/build-version-catalog-gate.py` — a hand-written copy of a fact the
> analyser itself knows — and added `--compile-tasks` to
> `scripts/changed-modules.py`, which prints the compile task of every module
> the build declares. The CI lane that reads it is `Toolchain build` in
> `.github/workflows/ci.yml`; it is what makes a version bump compile before
> it merges (ADR
> `docs/decisions/2026-12-17-a-version-bump-is-compiled-before-it-merges.md`).
>
> **Later the same day, the catalog gate went too.** With Kover's version moved
> to the one place that applies it (`gradle.properties`, through
> `pluginManagement.plugins`; ADR
> `docs/decisions/2026-12-17-one-version-one-place.md`), the gate had no
> duplicated pair left to compare: every version it could compare was in the
> catalogue by definition, and the catalogue's own versions are read by the
> build through `libs.*`. So `scripts/build-version-catalog-gate.py` and
> `scripts/tests/test_build_version_catalog_gate.py` are deleted, and with them
> the step in `ci.yml` and the gate in `hk.pkl`. The row below that still names
> the deleted script describes the `af40cdc` snapshot, not the current tree.
>
> **#3262 delta at `7ecbfb9a047`.** The current tree has 664 tracked files under
> `scripts/` and 200 files matching `scripts/tests/test_*.py`; the snapshot
> below still says 657 and 205. The package manifest is now the one under
> `scripts/src/`; `scripts/documentation/requirements.txt` is gone, while
> `scripts/pyproject.toml` remains as the Ruff-only configuration. Runtime dependencies are
> `click`, `loguru`, `pyyaml`, `pydantic`, `pglast`, `pillow`, `GitPython` —
> `rich` is not declared. This patch removes `sg`, `rm`,
> `scripts/checkout-entry.py`, `scripts/setup-worktree.py`, `scripts/doctor.py`,
> `scripts/ci/setup-local-tools.py`, `scripts/ci/preflight-gate-tools.py`,
> `scripts/check-git-environment.py`, `scripts/git-env.sh` and
> `scripts/git_layout.py`; the rows below that still name them describe the
> `af40cdc` snapshot, not the current tree. The GitPython diagnostic in
> `scripts/lint-changed.py` names `uv sync --project scripts/src --group docs
> --locked` and the resulting PATH export, not only `just setup`.
>
> **This revision supersedes the 2026-10-20 audit** (commit `59163997`). That
> document was written before the 2026-12-04 CI redesign, and its counts and
> findings describe a tree that no longer exists: it counted 72 files in
> `scripts/` and four packages under `scripts/src/`, where the tree now holds
> 657 files and six packages. Its historical findings are not repeated here;
> they are recorded in `docs/decisions/` and in the git history of this file.
> Where the old document named a gate that has since been deleted, the
> deletion's own ADR is the record.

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
dependencies: `click`, `loguru`, `rich`, `pyyaml`, `pydantic`, `pillow`,
`GitPython`. Six are imported by the tree (`click` 72 files, `yaml` 23,
`loguru` 8, `git` 4, `pydantic` 2, `PIL` 2). **`rich` is declared and imported by
nothing** — the one dependency that violates the old audit's own "all six are
in use" claim. Removing it is a one-line manifest change; this audit records it
rather than making it, because the manifest is #3262's surface.

`sgate/commands/` is discovered at import time by `sgate/cli.py`
(`pkgutil.iter_modules`), so a command module with no literal importer
(`checkout_state.py`, `device_holders.py`, `whereami.py`) is still reachable and
is not dead code. The same is true of the gate commands: they are subcommands
of one Click group, discovered, not statically imported.

## The invocation surfaces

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

## Entry points and dispositions

One row per executable entry point, grouped by owner/domain (the group heading
is the domain). `I/O` is the CLI contract: the options name the inputs and
outputs (`--root`, `--baseline`, `--report-dir`, `--out`, `--json`), a dash
means the program takes none, and every one of them writes an exit status.
`Callers` names the hk / CI / Just / hook files that invoke it, then counts the
remaining surfaces. `Test` says whether a test file names it. `Disposition` is
one of:

- **KEEP** — enforced rule or named manual tool, correctly implemented.
- **CONSOLIDATE** — the same mechanism is implemented more than once; the shared
  reader exists and the differences that must survive are listed in the findings.
- **REPLACE** — a maintained tool covers the same input language and failure
  behaviour. None is proposed this round; see *What was measured and rejected*.
- **DELETE** — no caller anywhere and no external/manual use. None is proposed
  outright; the remaining candidate is INVESTIGATE until a human confirms.
- **INVESTIGATE** — nothing in the tree calls it; either wire it or remove it.

### gate (54)

| Entry point | Purpose | I/O | Callers | Test | Disposition |
|---|---|---|---|---|---|
| `scripts/check-adr-references.py` | check_adr_references.py — find references to ADRs that no longer exist. | --update-baseline, --baseline, --list-cited | ci.yml; hk.pkl; other ×3; docs ×16; imported by 1 | yes | KEEP |
| `scripts/check-baseline-ratchet.py` | check-baseline-ratchet.py — a detekt baseline may shrink, never grow. | --baseline, --config, --max-growth, --base, --root | ci.yml; hk.pkl; scripts ×2; other ×2; docs ×12; imported by 1 | yes | KEEP |
| `scripts/check-build-output-readers.py` | check-build-output-readers.py — a step that reads build output must read it first. | --verbose, --check, --json | ci.yml; hk.pkl; scripts ×1; docs ×10 | yes | KEEP |
| `scripts/check-build-toolchain-matrix.py` | check-build-toolchain-matrix.py — pinned Kotlin/Gradle/AGP contract is explicit. | --verbose, --json | ci.yml; hk.pkl; docs ×2; imported by 1 | yes | KEEP |
| `scripts/check-checkout-invariants.py` | check-checkout-invariants.py — the checkout has to be able to work. | --quiet | ci.yml; hk.pkl; other ×1; docs ×2 | yes | KEEP |
| `scripts/check-compose-stability-config.py` | check-compose-stability-config.py — the stability contract must name real types, and be wired. | --conf, --source-root, --root, --register, --debt-baseline | ci.yml; hk.pkl; other ×4; docs ×3 | yes | KEEP |
| `scripts/check-coverage-contract.py` | check_coverage_contract.py — what the coverage job promises, in three facts. | --only, --json | ci.yml; hk.pkl; docs ×1 | no | KEEP |
| `scripts/check-coverage-floor-declaration.py` | check-coverage-floor-declaration.py — the coverage floor is declared where Kover reads it. | --quiet | scripts ×2; skills ×1; other ×3; docs ×12; imported by 1 | yes | KEEP |
| `scripts/check-coverage-task-list.py` | check-coverage-task-list.py — the coverage report measures every module that is in it. | --quiet | ci.yml; scripts ×1; other ×1; docs ×3; imported by 1 | yes | KEEP |
| `scripts/check-coverage-timeout.py` | check-coverage-timeout.py — the coverage job's timeout covers the measured cost. | --quiet, --root, --json | scripts ×2; other ×1; docs ×6; imported by 1 | yes | KEEP |
| `scripts/check-dead-settings.py` | Find persisted settings that are collected, displayed, and read by no feature. | --quiet | ci.yml; hk.pkl; docs ×5 | yes | KEEP |
| `scripts/check-detekt-registrations.py` | check-detekt-registrations.py — validate the custom detekt rule registry. | — | ci.yml; hk.pkl; mod.just; scripts ×1; skills ×3; other ×3; docs ×3 | yes | KEEP |
| `scripts/check-di-fixture-sync.py` | check-di-fixture-sync.py — the DI fixture table must match the Koin definitions. | — | ci.yml; hk.pkl; scripts ×1; docs ×1; imported by 1 | yes | KEEP |
| `scripts/check-doc-dead-refs.py` | check-doc-dead-refs.py — find references to files that no longer exist. | --include-adr, --max, --strict, --baseline, --update-baseline, --force, --quiet-generated | ci.yml; hk.pkl; scripts ×3; skills ×3; other ×3; docs ×27; imported by 1 | yes | KEEP |
| `scripts/check-flaky-tests.py` | check-flaky-tests.py — classify a test run against the previous one. | --current, --previous, --baseline, --summary, --allow-missing-previous | ci.yml, flake.yml; scripts ×1; skills ×2; other ×3; docs ×9; imported by 1 | yes | KEEP |
| `scripts/check-gate-tooling-origin.py` | check-gate-tooling-origin.py — the gate CLI must serve THIS checkout. | --quiet | scripts ×1; docs ×4 | yes | KEEP |
| `scripts/check-git-environment.py` | check-git-environment.py — a git command that reads a tree must not inherit GIT_DIR, | --quiet, --root | ci.yml; hk.pkl; scripts ×1; docs ×6; imported by 1 | yes | KEEP |
| `scripts/check-gradle-test-population.py` | check-gradle-test-population.py — one test population per job, or the gate is noise. | --verbose, --check, --json | ci.yml; hk.pkl; scripts ×2; skills ×1; other ×1; docs ×9 | yes | KEEP |
| `scripts/check-instrumented-test-floor.py` | check-instrumented-test-floor.py — the instrumented suite's floor, and the ratchet on it. | --report-dir, --floor, --json, --quiet, --update-floor, --allow-drop | android-device-tests.yml; hk.pkl; scripts ×1; other ×1; docs ×4; imported by 1 | yes | KEEP (A3 done) |
| `scripts/check-maestro-flow-catalogue.py` | check-maestro-flow-catalogue.py — the flow catalogue must match the tree. | --json, --check | ci.yml; hk.pkl; scripts ×1; skills ×1; other ×1; docs ×4; imported by 1 | yes | KEEP |
| `scripts/check-maestro-flow-qualification.py` | check-maestro-flow-qualification.py — a flow in a blocking scope is qualified. | --json, --check, --root, --catalogue, --baseline, --initial, --evidence, --init-baseline, --init-evidence, --print-initial-digest, --print-baseline-digest | ci.yml; hk.pkl; scripts ×1; other ×2; docs ×18 | yes | KEEP |
| `scripts/check-maestro-keyboard-commands.py` | check-maestro-keyboard-commands.py — a `hideKeyboard` must have something to hide. | --json | ci.yml; hk.pkl; docs ×4; imported by 1 | yes | KEEP (A7 done) |
| `scripts/check-maestro-screen-geometry.py` | check-maestro-screen-geometry.py — a flow must not name a pixel. | --json | ci.yml; hk.pkl; skills ×1; other ×1; docs ×4; imported by 1 | yes | KEEP |
| `scripts/check-maestro-seeded-titles.py` | check-maestro-seeded-titles.py — a seeded fixture title carries no template variable. | --flows, --json, --check, --quiet | ci.yml; hk.pkl; docs ×1 | yes | KEEP |
| `scripts/check-maestro-smoke-suite.py` | check-maestro-smoke-suite.py — the smoke suite is what the doc says it is. | --list, --json, --check | ci.yml, e2e.yml; hk.pkl; docs ×3; imported by 1 | yes | KEEP |
| `scripts/check-memory-budget.py` | check-memory-budget.py — every test task runs with the heap the record holds. | --quiet, --root, --json | ci.yml; hk.pkl; other ×10; docs ×1; imported by 1 | yes | KEEP |
| `scripts/check-mobile-isolation.py` | check-mobile-isolation.py — the mobile build carries no external-agent code. | --check, --json, --root | ci.yml; hk.pkl; docs ×1 | yes | KEEP |
| `scripts/check-openspec-stale.py` | Warn when an active OpenSpec change is older than 14 days. | — | action.yml; docs ×5 | yes | KEEP |
| `scripts/check-pro-licence-boundary.py` | check-pro-licence-boundary.py — prove the Apache-2.0 half contains no `pro` code. | --self-test, --verify-apk, --expect | ci.yml; hk.pkl; mod.just; scripts ×1; other ×7; docs ×4; imported by 1 | yes | KEEP |
| `scripts/check-provenance.py` | check-provenance.py — a derivation marker in production code must be registered. | --self-test | ci.yml; hk.pkl; mod.just; docs ×5; imported by 1 | yes | KEEP |
| `scripts/check-rebase-compiles.py` | Post-rebase compile gate for DI and import-sensitive modules. | --quiet | ci.yml; other ×1; docs ×1 | yes | KEEP |
| `scripts/check-release-tags.py` | check-release-tags.py — every release must be able to describe itself. | --snapshot, --refresh, --dist, --tag, --prerelease | ci.yml, release.yml; hk.pkl; docs ×4; imported by 1 | yes | KEEP |
| `scripts/check-resource-bundle-parity.py` | check-resource-bundle-parity.py — a locale bundle has every key the default one has. | --quiet | ci.yml; hk.pkl; other ×1; imported by 1 | yes | KEEP |
| `scripts/check-room-schema-integrity.py` | check-room-schema-integrity.py — prove the declared schema, the exported | --self-test, --json, --write | ci.yml; hk.pkl; scripts ×1; skills ×1; other ×7; docs ×21; imported by 1 | yes | KEEP |
| `scripts/check-rule-intent.py` | check-rule-intent.py — a rule that reports findings must be a rule you chose. | --baseline | ci.yml; hk.pkl; scripts ×1; skills ×2; other ×2; docs ×4; imported by 1 | yes | KEEP |
| `scripts/check-selectable-text-coverage.py` | Find text surfaces that are neither selectable nor classified. | --quiet, --check, --json | ci.yml; hk.pkl; skills ×1; docs ×4 | no | KEEP |
| `scripts/check-shell-inventory.py` | check-shell-inventory.py — every tracked shell entrypoint has a disposition. | --root | ci.yml; hk.pkl; docs ×2; imported by 2 | yes | KEEP |
| `scripts/check-slow-tests-ran.py` | check-slow-tests-ran.py — every `@Tag("slow")` class ran in the full suite. | --quiet, --root | ci.yml; other ×3; docs ×5; imported by 1 | yes | KEEP (A3 done) |
| `scripts/check-source-roots-fixtures.py` | check-source-roots-fixtures.py — what the build says about the fixtures. | --model, --quiet | other ×1; docs ×2; imported by 1 | yes | KEEP |
| `scripts/check-source-roots.py` | check-source-roots.py — the source roots inventory against the build. | --model, --quiet | scripts ×3; other ×2; docs ×4; imported by 3 | yes | KEEP |
| `scripts/check-spec-requirement-traceability.py` | check-spec-requirement-traceability.py — every requirement in a spec is traced, and every check a spec promises exists. | --check, --json, --root | ci.yml; hk.pkl; docs ×1 | yes | KEEP |
| `scripts/check-supabase-schema-integrity.py` | check-supabase-schema-integrity.py — the versioned sync schema is self-consistent. | --dir | ci.yml; hk.pkl; docs ×4; imported by 1 | yes | KEEP |
| `scripts/check-suppression-intent.py` | check-suppression-intent.py — a file-level suppression must say what it is hiding. | --list | ci.yml; hk.pkl; docs ×6; imported by 1 | yes | KEEP |
| `scripts/check-sync-allowlist-regenerated.py` | Gate: fails if the sync field lists and the server's field table disagree. | --self-test | ci.yml; hk.pkl; other ×1; docs ×13 | yes | KEEP |
| `scripts/check-test-profiles.py` | check-test-profiles.py — the profiles are declared, and the declaration is true. | --verbose, --check, --json | ci.yml; hk.pkl; other ×1; docs ×3; imported by 1 | yes | KEEP |
| `scripts/check-test-runs.py` | check-test-runs.py — fail when a test run executed fewer tests than the baseline. | --quiet, --since, --max-age, --update-baseline, --allow-drop, --require, --gradle-log | ci.yml; hk.pkl; scripts ×6; skills ×4; other ×8; docs ×41; imported by 1 | yes | KEEP (A3 done) |
| `scripts/check-test-task-inputs.py` | check-test-task-inputs.py — a test task that reads a tree must declare it as an input. | --verbose, --json | ci.yml; hk.pkl; scripts ×1; skills ×1; other ×7; docs ×12 | yes | KEEP |
| `scripts/check-touch-targets.py` | check-touch-targets.py — a touch target is 48 dp, and the order of the modifiers decides it. | --json, --quiet, --root | ci.yml; hk.pkl; other ×1; docs ×3; imported by 1 | yes | KEEP |
| `scripts/check-traceability-ratchet.py` | check-traceability-ratchet.py — scenario coverage holes may shrink, never grow. | --config, --accept-growth | ci.yml; hk.pkl; other ×1; docs ×11; imported by 1 | yes | KEEP |
| `scripts/check-ui-wait-budgets.py` | check-ui-wait-budgets.py — one number for the wait, in every layer that waits. | --json, --quiet, --update-floor, --root | ci.yml; hk.pkl; scripts ×2; other ×4; docs ×11; imported by 1 | yes | KEEP |
| `scripts/check-workflow-env-context.py` | check-workflow-env-context.py — every `${{ env.X }}` in a workflow must resolve. | --json, --check | ci.yml; hk.pkl; docs ×4 | yes | KEEP |
| `scripts/check-workflow-exit-status.py` | check-workflow-exit-status.py — a `run:` block must not swallow its exit status. | --quiet | ci.yml; hk.pkl; scripts ×1; docs ×6; imported by 1 | yes | KEEP |
| `scripts/check_adr_status.py` | check_adr_status.py — catch ADR *drift*, not re-check what the writer enforces. | --stale-days | action.yml; scripts ×2; skills ×1; other ×3; docs ×14 | no | KEEP |

### CI (15)

| Entry point | Purpose | I/O | Callers | Test | Disposition |
|---|---|---|---|---|---|
| `scripts/ci/allure_deploy.py` | allure_deploy.py — check that the deploy published what it was asked to. | --repo, --output, --branch, --expected-file, --snapshot-file, --attempts, --delay | ci.yml; docs ×1 | yes | KEEP |
| `scripts/ci/allure_pages.py` | Allure Pages publication: history bootstrap, manifest, monotonic latest, and validation. | --run-id, --run-number, --run-attempt, --event, --sha, --population, --report-path, --results-dir, --gh-pages-dir, --tarball, --http-status, --site-dir, --keep-reports, --path | ci.yml; scripts ×1; docs ×7 | yes | KEEP |
| `scripts/ci/allure_report_build.py` | allure_report_build.py — build the Allure report and the publish tree ourselves. | --dest, --version, --sha256, --attempts, --allure-dir, --allure-bin, --results-dir, --report-dir, --gh-pages-dir, --history-dir, --population, --run-number, --run-id, --repo, --site-url, --server-url, --report-name | ci.yml; docs ×2 | yes | KEEP |
| `scripts/ci/allure_report_link.py` | allure_report_link.py — link the published Allure report on the merged PR and its issues. | --population, --run-number, --sha, --repo, --site-url | ci.yml; scripts ×1; docs ×4 | yes | KEEP |
| `scripts/ci/check-agent-review.py` | check-agent-review.py — a pull request carries the review of a separate agent. | --pr, --comments-file, --files-file, --reviews-dir, --check, --json | ci.yml; scripts ×1; skills ×1; docs ×10 | yes | KEEP |
| `scripts/ci/check-concurrency-classes-ran.py` | check-concurrency-classes-ran.py — every named test class really ran a test. | --quiet, --results-dir, --class | ci.yml; docs ×1 | yes | KEEP |
| `scripts/ci/check-maestro-results.py` | check-maestro-results.py — measure a Maestro run against a committed floor. | --scope, --results-dir, --catalogue, --floor, --debt, --environment, --json, --quiet | e2e.yml; other ×7; docs ×10 | yes | KEEP (A3 done) |
| `scripts/ci/check-profile-reset-inventory.py` | check-profile-reset-inventory.py — keep the profile reset's table list true. | --repo-root | ci.yml; hk.pkl; other ×5; docs ×2 | yes | KEEP |
| `scripts/ci/check-tag-entity-normalized.py` | Fail if a TagEntity(...) construction omits nameNormalized. | — | ci.yml; hk.pkl | no | KEEP |
| `scripts/ci/detekt-auto-fix.py` | detekt-auto-fix.py — run detekt --auto-correct, commit the result, push it. | — | ci.yml; mod.just; docs ×2 | yes | KEEP |
| `scripts/ci/github_api.py` | github_api.py — the GitHub API client the CI helpers talk through. | — | docs ×1 | no | KEEP |
| `scripts/ci/preflight-gate-tools.py` | Check that the tools the gate suite shells out to are present, and say how to get them. | — | ci.yml; hk.pkl; scripts ×2; skills ×3; docs ×3 | yes | KEEP |
| `scripts/ci/provision-avd.py` | provision-avd.py — make an Android emulator, its system image and its AVD exist | — | _setup-avd.yml, android-device-tests.yml, e2e.yml, store-screenshots.yml; docs ×5 | yes | KEEP |
| `scripts/ci/setup-local-tools.py` | Install the gate suite's Python package and link the external tools. | — | scripts ×8; skills ×5; other ×1; docs ×5 | yes | KEEP |
| `scripts/ci/validate-maestro-selectors.py` | Validates Maestro flow id: selectors against the TestTags.kt catalogue. | — | ci.yml, e2e.yml; hk.pkl; scripts ×2; other ×3; docs ×14 | yes | KEEP |

### release (9)

| Entry point | Purpose | I/O | Callers | Test | Disposition |
|---|---|---|---|---|---|
| `scripts/release/install-and-smoke-msi.ps1` | install-and-smoke-msi.ps1 — install an MSI-built Singularity and run it. | — | manual (the release workflow stopped building an MSI on 2026-12-19) | no | KEEP |
| `scripts/release/install-and-smoke.py` | install-and-smoke.py — install a packaged Singularity build and run it. | — | release.yml; docs ×1 | yes | KEEP |
| `scripts/release/rpm_repository.py` | rpm_repository.py - turn the release RPM into a signed DNF repository. | --dist, --key-id, --gnupg-home, --site, --base-url, --package-base-url, --allow-external-packages | release.yml; docs ×3 | yes | KEEP |
| `scripts/release/release-versions.sh` | The version facts of a release, derived from its tag: the SemVer string, the Android version code, the MSI-safe base and the Debian/RPM `~` form. | --version-code | release.yml; docs ×2 | yes | KEEP |
| `scripts/release/smoke-rpm-repository.sh` | Run the Fedora HTTPS clean-install/upgrade smoke against one repository URL. | — | release.yml; docs ×1 | yes | KEEP |
| `scripts/release/verify-production-rollback.sh` | Prove production is back at the repository tree saved before promotion. | — | release.yml | yes | KEEP |
| `scripts/release/verify-rpm-prerelease-order.py` | Prove RPM orders prerelease versions below their final release. | — | docs ×2 | no | KEEP |
| `scripts/release/verify-rpm-repository.py` | Verify an HTTPS DNF repository with a real Fedora package manager. | — | scripts ×1; docs ×1 | yes | KEEP |
| `scripts/release/verify-staging-gone.sh` | Prove a run-scoped staging repository is no longer publicly readable. | — | release.yml; scripts ×1 | yes | KEEP |

### hooks (2)

| Entry point | Purpose | I/O | Callers | Test | Disposition |
|---|---|---|---|---|---|
| `scripts/hooks/post-checkout-tasks.sh` | post-checkout tasks: the worktree's private Gradle home | — | `.githooks/post-checkout`; docs ×1 | yes | KEEP |
| `scripts/hooks/install-hooks.sh` | install the hooks into this worktree: a relative hooks path in the worktree's own config and the shared one | — | justfile; docs ×2 | yes | KEEP |

### local loop (40)

| Entry point | Purpose | I/O | Callers | Test | Disposition |
|---|---|---|---|---|---|
| `scripts/build-version-catalog-gate.py` | Build version catalog gate. | — | ci.yml; hk.pkl; scripts ×1; other ×1; docs ×9 | yes | DELETE (2026-12-17 — every version it compared was in the catalogue by definition; the catalogue is read by the build through `libs.*`) |
| `scripts/changed-modules.py` | changed-modules.py — which checks a change makes worth running. | --base, --explain, --detekt-tasks | ci.yml; mod.just; scripts ×6; skills ×2; other ×4; docs ×23; imported by 4 | yes | KEEP |
| `scripts/ci-verdict.py` | ci-verdict.py — the CI verdict of a commit, a branch or a pull request. | --workflow, --repo, --runs, --json | scripts ×2; docs ×8; imported by 1 | yes | KEEP |
| `scripts/compare-test-selection.py` | compare-test-selection.py — what the change to the selector changed. | --base, --paths | docs ×2 | yes | KEEP |
| `scripts/compile-changed.py` | compile-changed.py — compile the modules a change touches, and only those. | --base, --list, --json | hk.pkl; scripts ×1; docs ×4 | no | DELETE (2026-12-15, #3642 — Gradle owns the task graph) |
| `scripts/dependabot_bump.py` | Какой версиионный бамп несёт pull request Dependabot. | — | dependabot-auto-merge.yml | no | KEEP |
| `scripts/dependency_decision.py` | Что решено по зависимости. | — | dependabot-auto-merge.yml | no | KEEP |
| `scripts/doctor.py` | doctor.py — one call that says whether this checkout is sound. | — | scripts ×3; other ×1; docs ×1 | yes | KEEP |
| `scripts/fetch-ci-failures.py` | fetch-ci-failures.py — the failures of a CI run, read from its artifacts. | --keep, --depth | skills ×1; docs ×2; imported by 1 | yes | KEEP |
| `scripts/find-unwired-surfaces.py` | Find surfaces that are fully implemented but wired to nothing. | --quiet, --update-floor | scripts ×2; skills ×2; other ×16; docs ×79; imported by 1 | yes | KEEP |
| `scripts/gen-detekt-rule-table.py` | Generate the rule inventory table in the detekt-rules-authoring skill from source. | --check | ci.yml; hk.pkl; skills ×2; docs ×5; imported by 1 | yes | KEEP |
| `scripts/gen-detekt-rules-config.py` | Regenerate config/detekt/detekt-rules-module.yml from config/detekt/detekt.yml. | --check | ci.yml; hk.pkl; scripts ×1; other ×2; docs ×4; imported by 1 | yes | KEEP |
| `scripts/generate-hk-pkl.py` | generate-hk-pkl.py — keep hk.pkl's pinned hk version in lockstep with mise.toml. | — | docs ×2; imported by 1 | yes | KEEP |
| `scripts/git-env.sh` | The git environment a hook exports, dropped once. | — | scripts ×1; docs ×2 | yes | KEEP |
| `scripts/git_layout.py` | git_layout.py — the layout of the checkout the caller stands in. | --exports, --start | scripts ×2; docs ×3; imported by 3 | yes | KEEP |
| `scripts/gradle-daemons.py` | gradle-daemons.py — which Gradle daemons are running, and where. | — | docs ×1; imported by 1 | yes | KEEP |
| `scripts/gradle-slot.py` | gradle-slot.py — run a command while holding one of N machine slots. | — | mod.just; other ×1; docs ×2; imported by 1 | yes | KEEP |
| `scripts/gradle-stop-all.py` | gradle-stop-all.py — stop the Gradle daemons of every worktree. | — | mod.just; docs ×1; imported by 1 | yes | KEEP |
| `scripts/gw-progress.py` | gw-progress.py — run `./gw` with a live progress line. | — | docs ×1; imported by 1 | yes | KEEP |
| `scripts/ktlint-lint.py` | ktlint-lint.py — the Kotlin formatting gate, run by the ktlint CLI. | --root, --format, --require | autofix.yml, ci.yml; hk.pkl; mod.just; scripts ×3; skills ×3; other ×1; docs ×11 | yes | KEEP |
| `scripts/lint-autofix.py` | lint-autofix.py — apply detekt's own corrections to the working tree. | — | autofix.yml; skills ×1; docs ×2; imported by 1 | yes | KEEP |
| `scripts/lint-changed.py` | lint-changed.py — the scoped lint: ktlint and detekt over the changed files. | --base, --list, --print-command | hk.pkl; mod.just; other ×1; docs ×18; imported by 2 | yes | KEEP |
| `scripts/pre-push-hook.py` | pre-push-hook.py — the pre-push hook, in Python. | — | pre-push; docs ×2; imported by 1 | yes | KEEP |
| `scripts/pre-push-ratchet.py` | pre-push-ratchet.py — is this failure the push's own, or was it already there? | --pushed, --base, --pushed-rc, --base-rc, --pushed-tree, --base-tree, --report | scripts ×2; other ×1; docs ×4; imported by 1 | yes | KEEP (A3 done) |
| `scripts/pre-push-verdict.py` | pre-push-verdict.py — the detekt verdict about the tree that is being pushed. | --sha, --repo, --fallback-tree, --gradle-cmd, --tasks, --base, --no-base, --log-dir, --json | scripts ×6; other ×1; docs ×10; imported by 1 | yes | KEEP |
| `scripts/print-source-tree.py` | print-source-tree.py — emit core/ and feature/ package trees as markdown. | — | mod.just; skills ×1; docs ×5 | no | KEEP |
| `scripts/prune-merged-branches.py` | prune-merged-branches.py — remove local branches whose pull request was merged. | --yes, --dry-run, --json, --repo, --owner | docs ×6; imported by 1 | yes | KEEP |
| `scripts/push.sh` | a push that keeps git's exit code and its connection | — | docs ×2 | yes | KEEP |
| `scripts/ram-bench.py` | ram-bench.py — JVM/Linux RAM measurement for the Singularity Todo desktop app. | — | mod.just; skills ×1; docs ×1; imported by 1 | yes | KEEP |
| `scripts/release_version.py` | release_version — the version logic of `.github/workflows/release.yml`. | --version-code, --json, --format, --embedded, --tag, --file, --badging, --package, --previous, --exclude-tag, --ref | release.yml; docs ×5; imported by 2 | yes | REMOVED (#3637) |
| `scripts/resolve_stale_adr_status.py` | resolve_stale_adr_status.py — verify the one-shot stale-status migration of 2026-10-05. | — | other ×4 | no | INVESTIGATE |
| `scripts/rumdl-advisory-files.py` | Advisory rumdl check over an explicit newline-delimited file list (pre-push). | --files-from, --advisory | scripts ×1 | yes | KEEP |
| `scripts/run-evals.py` | Workflow Evals Runner | --task, --verbose, --json | mod.just; skills ×1; docs ×2 | no | KEEP |
| `scripts/session-start-check.py` | session-start-check.py — the automated session-start check. | — | docs ×1 | yes | KEEP |
| `scripts/setup-gradle-home.py` | Build this worktree's private Gradle user home, and link back to the real one. | — | scripts ×2; other ×2; docs ×3; imported by 1 | yes | KEEP |
| `scripts/setup-local-supabase.py` | setup-local-supabase.py — bootstrap a local Supabase stack for E2E testing. | — | docs ×1; imported by 1 | yes | KEEP |
| `scripts/setup-worktree.py` | setup-worktree.py — make a worktree use its OWN .githooks, and prepare its private Gradle home. | — | scripts ×2; other ×1; docs ×11 | yes | KEEP |
| `scripts/staged-tree.py` | staged-tree.py — hold the working tree at the index while the commit is checked. | --plan, --root | docs ×3; imported by 1 | yes | KEEP |
| `scripts/test-impact-map.py` | test-impact-map.py — which tests a change actually requires. | --base, --explain, --command, --run, --population, --gradle | ci.yml; hk.pkl; mod.just; scripts ×1; other ×3; docs ×22 | yes | KEEP |
| `scripts/toolchain-version.py` | toolchain-version.py — the pinned version of a tool, read out of mise.toml. | — | easement.yml; mise.toml; docs ×2 | yes | KEEP |

### e2e / device (8)

| Entry point | Purpose | I/O | Callers | Test | Disposition |
|---|---|---|---|---|---|
| `scripts/android-instrumentation.py` | android-instrumentation.py — run the instrumented suite on a connected device. | — | hk.pkl; docs ×3; imported by 1 | yes | KEEP |
| `scripts/e2e-shard-plan.py` | e2e-shard-plan.py — which flows a nightly shard holds, and how to run it locally. | — | ci.yml, e2e.yml; scripts ×1; other ×1; docs ×5; imported by 2 | yes | KEEP |
| `scripts/maestro-allure.py` | maestro-allure.py — converts existing Maestro JUnit artifacts into Allure results. | --results, --scope, --out, --root, --catalogue, --run-id, --run-number, --run-attempt, --commit, --maestro-version, --apk-sha256, --task-outcome, --now | e2e.yml; docs ×1; imported by 1 | yes | KEEP |
| `scripts/maestro-flow-timings.py` | maestro-flow-timings.py — how long each Maestro flow takes. | --record, --list, --json, --results, --floor | ci.yml, e2e.yml; scripts ×1; other ×1; docs ×1; imported by 1 | yes | KEEP (A3 done) |
| `scripts/maestro-flows.py` | maestro-flows.py — run the Maestro UI flows of this checkout. | — | hk.pkl; docs ×3; imported by 1 | yes | KEEP |
| `scripts/maestro-qualify-flows.py` | maestro-qualify-flows.py — qualify new or changed Maestro flows by repeat runs. | --flow, --admission-needed, --list, --attempts, --serial, --engine, --skip-install, --allow-stale-apk, --out, --catalogue, --baseline, --initial, --evidence, --record, --no-write, --report | docs ×16; imported by 1 | yes | KEEP (A3 done) |
| `scripts/run-android-ui-tests.py` | Run Android UI instrumentation tests on a connected device. | --artifact-dir | android-device-tests.yml; mod.just; scripts ×2; other ×1; docs ×12; imported by 1 | yes | KEEP |
| `scripts/run-maestro-e2e.py` | Run Maestro E2E flows on a device acquired via ensure-emulator. | --apk, --suite, --shard, --shards, --serial, --artifact-dir, --skip-device-check, --engine | e2e.yml; scripts ×1; skills ×1; other ×1; docs ×13; imported by 2 | yes | KEEP (#3482) |

### store (2)

| Entry point | Purpose | I/O | Callers | Test | Disposition |
|---|---|---|---|---|---|
| `scripts/store-capture.py` | Capture the store screenshots locally, and check what came out. | --flow, --serial, --apk | store-screenshots.yml; capture.just; scripts ×2; other ×1; docs ×3; imported by 2 | yes | KEEP |
| `scripts/store-render.py` | Render the store screenshots from the raw captures, and check what came out. | --raw-dir, --out-dir | store-screenshots.yml; capture.just; scripts ×1; other ×1; docs ×2; imported by 1 | yes | KEEP |

### measurement (9)

| Entry point | Purpose | I/O | Callers | Test | Disposition |
|---|---|---|---|---|---|
| `scripts/measure-baseline-composition.py` | measure-baseline-composition.py — where the detekt suppressions actually are. | --config, --top | mod.just; other ×1; docs ×2 | yes | KEEP |
| `scripts/measure-compose-frame-time.py` | Measure Android frame times for the app's primary screens. | --serial, --profile-name, --scenario, --runs, --warmup, --project, --task, --out | scripts ×1; docs ×8; imported by 1 | yes | KEEP |
| `scripts/measure-flake-rate.py` | measure-flake-rate.py — measure the per-test flake rate over N repeated runs. | --current, --runs, --baseline, --max-flaky-rate, --summary, --verdict-file | flake.yml; other ×1; docs ×3; imported by 1 | yes | KEEP |
| `scripts/measure-verdict-cost.py` | measure-verdict-cost.py — what the local pre-push verdict costs, measured. | --repo, --out, --sha, --tasks, --together-tasks, --gradle-cmd, --verdict-script, --base, --no-base, --phases, --expires-days, --refresh | scripts ×1; docs ×5 | yes | KEEP |
| `scripts/publish-android-frame-time-evidence.py` | Publish the Android frame-time evidence from the report of the script. | --out | docs ×4 | yes | KEEP |
| `scripts/publish-desktop-frame-time-evidence.py` | Publish the desktop frame-time evidence from the runs of the test. | --out | docs ×9 | yes | KEEP |
| `scripts/render-android-frame-time-table.py` | Render the Android results table of the document from the report. | — | scripts ×1; docs ×1 | yes | KEEP |
| `scripts/render_rustore_icon.py` | Render the RuStore icon (512x512 PNG) from the adaptive icon sources. | --out, --size, --corner | docs ×1; imported by 1 | yes | KEEP |
| `scripts/update-frame-time-doc-tables.py` | Write the result tables of the document from the artifacts. | --android-report, --desktop-evidence, --doc | docs ×1 | yes | KEEP |

### test reporting (8)

| Entry point | Purpose | I/O | Callers | Test | Disposition |
|---|---|---|---|---|---|
| `scripts/detekt-summary.py` | detekt-summary.py — the detekt findings, in a form that fits in a screen. | --root, --module, --limit, --report, --json | skills ×1; docs ×1 | no | KEEP |
| `scripts/instrumented-run-summary.py` | instrumented-run-summary.py — what the instrumented tier actually did, in words. | --report-dir, --tier, --json | android-device-tests.yml; docs ×3 | no | KEEP (A3 done) |
| `scripts/junit-annotations.py` | turn JUnit results into GitHub annotations | --glob | ci.yml; scripts ×2; docs ×11 | yes | KEEP |
| `scripts/kover-markdown-table.py` | Parse Kover XML reports and emit a markdown coverage table. | — | other ×1; docs ×5; imported by 1 | yes | KEEP |
| `scripts/print-test-failures.py` | print-test-failures.py — the failures of a Gradle test run, as text. | — | hk.pkl; docs ×5; imported by 1 | yes | KEEP |
| `scripts/run-gate-tests.py` | run-gate-tests.py — the tooling's own tests, and the report the ratchet reads. | --tests-dir, --junit-xml, --module | scripts ×3; skills ×1; other ×1; docs ×11; imported by 1 | yes | KEEP |
| `scripts/step-duration-report.py` | Aggregates step durations from desktop test step-recorder output. | — | skills ×1; docs ×4 | no | KEEP |
| `scripts/test-evidence.py` | test-evidence.py — what failed, and where the evidence for it is. | --root, --glob, --expect, --profile, --metadata, --metadata-file, --task-outcome, --population, --commit, --run-id, --out-dir, --summary | android-device-tests.yml, ci.yml, e2e.yml; scripts ×2; docs ×3; imported by 1 | yes | KEEP |

### docs / spec (7)

| Entry point | Purpose | I/O | Callers | Test | Disposition |
|---|---|---|---|---|---|
| `scripts/adr_corpus.py` | adr_corpus.py — the single place that knows what the ADR corpus is. | — | scripts ×1; other ×2; docs ×5; imported by 4 | yes | KEEP |
| `scripts/document_corpus.py` | document_corpus.py — the single place that knows what the document corpora are. | — | other ×2; docs ×3 | yes | KEEP |
| `scripts/normalize-adr-frontmatter.py` | normalize-adr-frontmatter.py — report (or repair) YAML frontmatter in all ADR files. | — | scripts ×2; skills ×1; other ×3; docs ×6; imported by 1 | yes | KEEP |
| `scripts/openspec-import-all.py` | Bulk-import all OpenSpec change stubs into spec-kit issues. | --dry-run, --replace, --only-active, --only-archive | scripts ×1; skills ×1; other ×715; docs ×16; imported by 1 | yes | KEEP |
| `scripts/refresh-decisions-digest.py` | refresh-decisions-digest.py — generate the decision digests from ADR entries. | — | ci.yml; mod.just; scripts ×6; skills ×3; other ×8; docs ×20; imported by 1 | yes | KEEP |
| `scripts/refresh-issues-snapshot.py` | refresh-issues-snapshot.py — fetch all issues and write a local snapshot. | --output, --dry-run | mod.just; other ×1; docs ×4 | no | KEEP |
| `scripts/render-adr-tools-section.py` | render-adr-tools-section.py — write the "ADR tools" block into the agent skills. | --check | skills ×1; other ×2; docs ×8 | yes | KEEP |

### verification (3)

| Entry point | Purpose | I/O | Callers | Test | Disposition |
|---|---|---|---|---|---|
| `scripts/verify-consumer-boundary.py` | Judge the consumer fixture's resolved dependency graph against the allowed set. | --graph, --report | other ×1; docs ×3 | yes | KEEP |
| `scripts/verify-large-restore.py` | Restore a synthetic backup into the Android app and check what came out. | --serial, --apk, --profile, --seed, --test-profile, --out | scripts ×1; docs ×7; imported by 1 | yes | KEEP |
| `scripts/verify-source-roots-configuration-cache.py` | verify-source-roots-configuration-cache.py — does the cached configuration | — | ci.yml; other ×1; docs ×2 | yes | KEEP |

### documentation (3)

| Entry point | Purpose | I/O | Callers | Test | Disposition |
|---|---|---|---|---|---|
| `scripts/documentation/backtest.py` | One-off backtest harness: for each commit in a range, list affected concepts. | — | scripts::docs-backtest (Just); docs ×1 | no | KEEP (A1 wired) |
| `scripts/documentation/benchmark.py` | AI benchmark harness for stale-knowledge detection (plan §6). | --branch, --task, --run, --stale-detected, --invariants-missed, --false-claims, --out | docs ×1 | no | KEEP |
| `scripts/documentation/check.py` | check.py — documentation knowledge concept status checker (Phase 1a spike). | --git-diff, --verified, --by, --yes, --quiet | skills ×2; docs ×4 | yes | KEEP |

### lint (1)

| Entry point | Purpose | I/O | Callers | Test | Disposition |
|---|---|---|---|---|---|
| `scripts/lint/normalize-when-blank-lines.py` | Normalise the blank lines between `when` branches. | — | docs ×2 | no | KEEP |

### probe (3)

| Entry point | Purpose | I/O | Callers | Test | Disposition |
|---|---|---|---|---|---|
| `scripts/acp-bridge-probe.py` | acp-bridge-probe.py — the application's ACP client, against a real agent bridge. | — | other ×4; docs ×5; imported by 1 | yes | KEEP |
| `scripts/mcp-toolbox-usage.py` | mcp-toolbox-usage.py — what the agents actually called. | --data-dir, --since-days, --json | other ×3; docs ×7 | yes | KEEP |
| `scripts/probe-packaged-tool-server.py` | probe-packaged-tool-server.py — determine HOW the MCP tool server can be launched | --app-image, --build, -h | docs ×4; imported by 1 | yes | KEEP |

### shared tooling (1)

| Entry point | Purpose | I/O | Callers | Test | Disposition |
|---|---|---|---|---|---|
| `scripts/checkout-entry.py` | checkout-entry.py — the one place that binds a checkout and runs an entry point in it. | — | scripts ×1; other ×2; docs ×1 | yes | KEEP |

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
`check_adr_status.py`, `ci/check-tag-entity-normalized.py`,
`dependabot_bump.py`, `dependency_decision.py`,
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
| `python3 scripts/check-doc-dead-refs.py` | exit 0 |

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
