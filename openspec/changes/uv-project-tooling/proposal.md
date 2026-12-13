# uv-project-tooling

Issue: #3262. Parent: #3480.

## What

Make `scripts/src` the single uv project for repository Python tooling.

- Synchronize dependencies and entry points from the committed `uv.lock`.
- Keep the project environment at `scripts/src/.venv`, local to each worktree.
- Move documentation dependencies into the locked `docs` group.
- Run Python commands through `uv run --project scripts/src`.
- Keep external binaries in mise and stop linking them into a Python venv.
- Replace custom installers, preflight, doctor, worktree setup and `./sg` /
  `./rm` wrappers with `just` recipes over `mise`, `uv`, `git` and `hk`.
- Keep the origin check for the pre-push ratchet, which measures a second tree.
- Prove that a built wheel carries every runtime package, entry point and
  traceability scenario.

## Why

The existing installer maintained a second environment model beside the uv
project: custom names under `~/.venvs`, ownership probes, destructive clears,
manual editable installs and binary symlinks. That model made worktree
isolation depend on installer policy and could conceal packaging omissions
because editable installs read the source tree.

## Scope

### In scope

- Package discovery and package data for the built project.
- The `docs` uv dependency group and removal of the separate requirements file.
- Local setup recipes, Git hook environment handling and lint bootstrap paths.
- CI setup, release, and Maestro jobs that install or run repository Python
  tools.
- Documentation and tests for the project environment.

### Out of scope

- Rewriting `sgate`, emulator, Maestro or traceability behavior.
- Replacing mise, hk or just.
- Changing the Python package architecture beyond packaging discovery.
- Removing package binding from the pre-push ratchet, which measures the base
  tree by design.

## References

- `docs/decisions/2026-12-12-the-python-tooling-is-one-uv-project.md`
- `openspec/specs/gate-tooling/spec.md`
- `scripts/src/pyproject.toml`
- `scripts/src/uv.lock`
