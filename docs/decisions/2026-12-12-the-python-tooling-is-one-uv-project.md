---
title: The repository's Python tooling is one uv project
status: accepted
date: 2026-12-12
tags: [tooling, ci, gates, python]
supersedes: 2026-12-05-the-installer-never-clears-a-venv-it-cannot-prove
---

# The repository's Python tooling is one uv project

## Context

`scripts/src/pyproject.toml` already declared the repository's Python packages,
runtime dependencies and console entry points, and `scripts/src/uv.lock` already
existed. The local installer nevertheless owned a second environment lifecycle:
it derived a name under `~/.venvs`, probed whether an editable install belonged
to the checkout, cleared a venv it considered owned, installed the project with
`uv pip`, installed documentation requirements separately, and linked
mise-managed binaries into the venv.

That lifecycle repeated facts uv already owns. It also left editable installs
capable of hiding a packaging defect: the explicit setuptools package list
omitted `sgate.gatekit`, which source-tree imports concealed but a wheel would
not contain.

## Idea

Let the project root decide both dependency resolution and environment
location. A linked worktree then gets a different project environment because
it has a different `scripts/src`, not because an installer guessed a safe name.

## Decision

- **`scripts/src` is the uv project.** `uv sync --project scripts/src` creates
  `scripts/src/.venv`; `uv run --project scripts/src` runs project entry points
  in that environment. The committed `uv.lock` is the dependency source.
- **Documentation dependencies are the `docs` dependency group.** The separate
  `scripts/documentation/requirements.txt` is deleted, so a documentation
  command uses `uv run --project scripts/src --group docs`.
- **mise owns external tools and their versions.** `mise.toml` pins uv along
  with the gate binaries. No mise-managed binary is symlinked into the Python
  environment, and commands launched through uv inherit them from PATH.
- **There is no Python lifecycle wrapper.** `just setup` runs `mise install`
  and the locked uv sync. `just sgate`, `just maestro`, `just emulator` and
  `just trace` launch project entry points through `uv run`. Custom
  installers, preflight checks and project-entry wrappers are deleted.
- **Git hooks clean Git's environment at the boundary.** Pre-commit and
  pre-push unset the repository variables Git exports once, before they start
  subprocesses. The repository does not need a checker for every Python
  script.
- **Provenance stays behavioral where a second tree is measured.**
  `check-gate-tooling-origin.py` and package binding remain for the pre-push
  ratchet, which deliberately measures a base tree in another directory.
- **Packaging is proved from a wheel.** setuptools discovers the runtime
  packages, traceability scenario YAML is declared package data, and a clean
  environment installs the wheel and imports every package and entry point.

## Rationale

- A project-local environment has one owner and one path. Worktree isolation is
  structural rather than a name-comparison policy, and an old environment
  under `$HOME/.venvs` is never mutated.
- One lockfile answers what a fresh checkout installs. A separate requirements
  file would be a second dependency source that can drift.
- Editable installs are useful in development but are not evidence that a
  distributable artifact is complete. Building and installing the wheel is the
  check that catches omitted subpackages and package data.
- The provenance check is still necessary. A project-local path describes where
  the environment should be; it does not prove that the CLI inside it serves
  this checkout.

## Consequences

- A fresh checkout runs `just setup`. No hand-managed venv, installer, doctor,
  preflight or project-entry wrapper is involved.
- `./check.sh` synchronizes the project with the docs group and puts
  `scripts/src/.venv/bin` first on PATH for the hk steps it launches.
- CI uses the same `uv sync` and `uv run` commands as local development.
- The old ownership probe, worktree initializer, doctor, preflight and `./sg` /
  `./rm` wrappers disappear.
- A change to project dependencies must update `uv.lock`; wheel tests fail when
  an omitted subpackage or scenario file would disappear from a non-editable
  install.

## Links

- Issue #3262
- Parent issue #3480
- `scripts/src/pyproject.toml`
- `scripts/src/uv.lock`
- `justfile`
- `.githooks/pre-commit`
- `.githooks/pre-push`
- `scripts/tests/test_uv_project.py`
- `openspec/changes/uv-project-tooling/`
- `docs/decisions/2026-11-10-the-base-tree-is-measured-with-the-binding-mechanism.md`
  records the narrow binding safeguard that remains for the pre-push ratchet.
