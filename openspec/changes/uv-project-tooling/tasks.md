# Tasks - uv-project-tooling

## Phase 1 - uv project

- [x] **scripts/src/**: discover all runtime packages, declare scenario package
  data and move documentation dependencies into the `docs` group.
  Test: `scripts/tests/test_uv_project.py::UvProjectTest`.
- [x] **scripts/src/**: refresh `uv.lock` from the project definition.
  Test: `uv lock --check --project scripts/src`.
- [x] **justfile**: make `just setup` run `mise install` and the locked uv sync,
  and expose the project CLIs as `uv run` recipes.
  Test: `scripts/tests/test_uv_project.py::UvProjectTest::test_just_is_the_human_command_surface`.
- [x] **scripts/**: use the project interpreter for the scoped lint bootstrap.
  Test: `scripts/tests/test_lint_changed_gitpython.py`.

## Phase 2 - provenance and entry points

- [x] **.githooks/**: clear the Git environment once at the hook boundary.
  Test: `scripts/tests/test_pre_push_hook.py`,
  `scripts/tests/test_pre_commit_hook.py`.
- [x] **scripts/**: keep the origin gate behavioral where the ratchet measures
  a second tree.
  Test: `scripts/tests/test_check_gate_tooling_origin.py`,
  `scripts/tests/test_pre_push_ratchet.py`.
- [x] **scripts/src/**: prove the wheel installs every runtime package,
  console entry point and scenario file in a clean environment.
  Test: `scripts/tests/test_uv_project.py::UvProjectTest::test_a_built_wheel_installs_every_package_entry_point_and_scenario`.

## Phase 3 - local and CI surfaces

- [x] **./check.sh** and **.github/**: use the same locked uv synchronization,
  docs group and project-relative run commands locally and in CI.
  Test: `scripts/tests/test_check_sh_format_step.py` and actionlint.
- [x] **.agents/skills/** and **docs/**: document the project environment,
  docs group, mise ownership and provenance commands.
  Test: documentation and link gates.
- [x] **docs/decisions/** and **openspec/**: record the decision and register
  this change.
  Test: documentation gate and issue-registry gate.

## Phase 4 - remove bespoke wrappers

- [x] **repository**: delete `sg`, `rm`, `scripts/checkout-entry.py`,
  `scripts/setup-worktree.py`, `scripts/doctor.py`,
  `scripts/ci/setup-local-tools.py`, `scripts/ci/preflight-gate-tools.py`,
  `scripts/check-git-environment.py`, `scripts/git_layout.py` and
  `scripts/git-env.sh`.
  Test: full Python tooling discovery.
- [x] **justfile**: replace `./sg` and `./rm` with `just sgate`, `just maestro`,
  `just emulator` and `just trace`.
  Test: affected recipe and wrapper callers.
- [x] **.github/** and **hk.pkl**: remove preflight and wrapper-only gate steps.
  Test: actionlint, yamllint and the real `hk` pre-commit hook.

## Verification

```bash
mise install
uv sync --project scripts/src --group docs --locked
uv run --project scripts/src --group docs python -m unittest \
  scripts.tests.test_uv_project \
  scripts.tests.test_check_gate_tooling_origin \
  scripts.tests.test_lint_changed_gitpython \
  scripts.tests.test_pre_push_hook \
  scripts.tests.test_pre_push_ratchet \
  scripts.tests.test_run_gate_tests
npx --yes @fission-ai/openspec@1.14.0 validate --all --json --strict
easement check
```
