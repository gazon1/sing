---
title: Python infrastructure uses standard parsers and the uv project boundary
date: 2026-12-12
status: accepted
tags: [tooling, python, gates, quality, postgres, kotlin]
---

## Context

The Python gate suite had accumulated several mechanisms that looked like parsers
but were not complete enough for the source they read. The audit reproduced two
silent false negatives: a `)` in a Kotlin default string hid a later Room column,
and a `}` in a preview string left a preview-only call counted as shipped. The
same audit found direct `python3 scripts/...` commands outside the checkout uv
environment, a Ruff configuration with no gate, and a hand-written PostgreSQL
reader that rejected static `INSERT ... SELECT` statements.

## Decision

- Kotlin text gates share `scanners.source_text` for literals and comments. The
  Room, Compose stability, unwired-surface and settings readers use that boundary.
- Module ownership reads the build-generated source-root model when available and
  the committed source-root inventory as the pre-build fallback. A `projectDir`
  is not derived solely from an include path. If the two sources disagree, the
  committed owner is used so the changed file still schedules checks, and the
  planner refuses with a named conflict instead of trusting a stale model. The
  refusal is in the shared planner used by commit and push, not only in one CLI.
- `mise.toml` puts `scripts/src/.venv/bin` on PATH, and Ruff is a pinned gate in
  both `hk.pkl` and CI. `just setup` remains the only setup command.
- pglast parses PostgreSQL statements. The sync allowlist gate uses `RawStmt`
  locations to parse the exact statement that holds an insert, including a
  data-modifying CTE, then reads static rows from the parsed tree;
  dynamic/computed rows remain explicit policy failures.
- Wheel verification installs the built artifact into an empty environment,
  lets uv resolve its declared dependencies, and runs imports and console entry
  points outside the source tree. A system `purelib` is not an input.
- Declarative CI, hook and tool pins are enforced by the tools that execute
  them (`mise`, `hk`, actionlint, yamllint). Tests that only re-encode the
  current YAML/TOML/Pkl shape were removed rather than retrained; CI validates
  actually executable Pkl with `hk validate`.
- Tool versions are resolved by `mise current`; gate tool pins live only in
  `mise.toml`.
- JUnit annotations escape GitHub workflow-command data and property values.

## Rationale

The repository-specific policies remain custom because no library can know which
Room column is exported, which unwired composable matters, or which sync fields
are allowed. The mechanisms that read another language or resolve a tool version
belong to the tool that owns that language or version. Keeping those boundaries
explicit prevents a gate from being green because its parser stopped matching.

## Consequences

- A Kotlin literal cannot end a Room constructor or a preview body.
- A custom Gradle project directory can still be owned by its module.
- Conflicting generated and committed module directories are a loud planner
  failure, not a silently unowned file.
- Python commands run with one checkout-local interpreter, and Ruff blocks new
  import and module-docstring drift.
- Static SQL selects are read instead of rejected; computed SQL remains loud.
- A released wheel must carry its runtime packages and package data on its own;
  an editable install or the source tree cannot make the packaging test pass.
- The CI and local tool versions come from mise. Adding a gate tool means adding
  its pin and both declarations.

## Links

- `openspec/changes/python-infra-hardening/`
- `scripts/src/scanners/source_text.py`
- `scripts/check-sync-allowlist-regenerated.py`
- `scripts/tests/test_uv_project.py`
- `scripts/tests/test_lifecycle_hooks.py`
- `.github/workflows/easement.yml`
- `scripts/tests/test_gatekit_room.py`
- `scripts/tests/test_check_compose_stability_config.py`
- `scripts/tests/test_find_unwired_surfaces.py`
- `scripts/tests/test_check_dead_settings.py`
