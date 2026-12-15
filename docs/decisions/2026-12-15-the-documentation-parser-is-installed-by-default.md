---
title: "The documentation parser is installed by default"
date: 2026-12-15
status: accepted
tags: [tooling, python, testing]
follows: 2026-12-12-the-python-tooling-is-one-uv-project
---

# The documentation parser is installed by default

## Context

`scripts/src/pyproject.toml` keeps the documentation parser (`ruamel.yaml`) in
the `docs` dependency group, and every command that reads the concept
frontmatter asks for that group explicitly:
`uv run --project scripts/src --group docs python scripts/documentation/check.py`.
That is the shape ADR `2026-12-12-the-python-tooling-is-one-uv-project` decided,
and the pin lives in exactly one place.

The repository's own test suite does not follow that shape.
`scripts/tests/test_check_documentation.py` loads the check module directly and
the check runs `python3 scripts/documentation/check.py` as a subprocess - with
whatever `python3` is on PATH. A plain `uv sync --project scripts/src` does not
install the `docs` group, so a venv created that way has no parser, and the
documentation tests fail on the import. The failure is in the environment, not
in the code: the same suite is green when it is run through
`uv run --project scripts/src --group docs`.

A gate that only passes with an extra flag on the command line is a gate whose
result depends on how the environment was created. The documentation check is
not an optional extra of the tooling - the tests of the tooling load it - so
its parser belongs to the environment the tooling is used from.

## Idea

Keep the pin where the ADR put it, and stop making the group's installation a
choice the caller has to remember.

## Decision

**The `docs` group is a default group of the uv project.**

- `scripts/src/pyproject.toml` declares `tool.uv.default-groups = ["docs"]`.
  `uv sync --project scripts/src` now installs the documentation parser, and so
  does `uv run --project scripts/src`.
- The pin stays in the `docs` group. The group is still the single source of
  the version, and `--group docs` still works: uv accepts a group that is both
  default and named explicitly.
- The parser stays out of `[project].dependencies`, so the built wheel does not
  declare a dependency it never imports. `scripts/documentation/` is not one of
  the packages the wheel ships (`emulator`, `evidence`, `scanners`, `sgate`,
  `traceability`), and a dependency the artifact does not use is a claim about
  the artifact that is not true.

## Rationale

Moving the parser into `[project].dependencies` would also make the plain sync
install it, and it would do it at the price of a false statement in the wheel
metadata: every consumer of `singularity-repo-tools` would install a YAML
parser that nothing in the wheel imports. Keeping the group and making it
default says the same thing truthfully - the parser is part of the working
environment - without claiming it is part of the distributed package.

Deleting the group instead would have been the third option, and it would have
been the wrong one: the flag `--group docs` appears in the justfile, in the CI
setup action, in the tooling's own messages and in the documentation. Removing
the group means editing all of them, and every one of those edits would be a
chance to leave a stale command behind.

The group stays the single source of the pin for the same reason it was
created: a second place to write the version is a second place to forget it.

## Consequences

- `python3 -m unittest discover -s scripts/tests` works from a venv created by
  a plain `uv sync --project scripts/src`. The documentation tests stop
  depending on how the environment was made.
- `uv sync --project scripts/src --group docs --locked` (the justfile recipe
  and the CI setup action) is unchanged and still valid.
- The `docs` group now reads as "the documentation tooling's dependencies"
  rather than "the dependencies you have to ask for". Anyone adding a second
  documentation dependency adds it to the same group and gets it installed by
  the same plain sync.

## Links

- ADR `2026-12-12-the-python-tooling-is-one-uv-project`
- `scripts/src/pyproject.toml`
- `scripts/src/uv.lock`
- `scripts/tests/test_check_documentation.py`
- `scripts/documentation/check.py`
