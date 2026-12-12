# python-infra-hardening

## What

Harden the repository Python tooling around the boundaries that had already been
identified by the infrastructure audit:

- read Kotlin source without counting braces or parentheses inside string literals;
- use the build and source-root inventory when a module's directory is not the
  lowercase form of its Gradle path;
- make the uv project's interpreter available to the normal `just` command surface;
- enforce Ruff, with a pinned version, in both hk and CI;
- use pglast for PostgreSQL syntax instead of treating every valid `INSERT ...
  SELECT` as unreadable;
- verify the built wheel in an isolated environment, with uv resolving its
  declared dependencies and every runtime package, entry point and packaged
  traceability scenario executed from the installed artifact;
- include `requiredSize`, `requiredWidth` and `requiredHeight` in touch-target checks;
- resolve tool versions through mise, and pin every tool that participates in a gate;
- escape GitHub workflow-command properties emitted from JUnit reports;
- keep Git environment cleanup at the hook boundary, including checkout and merge
  hooks in ordinary and linked worktrees.

## Why

The audit found two classes of failure. First, several source-text readers were
not lexical: a `)` or `}` inside a Kotlin string could hide a later declaration or
preview call. Second, the Python project existed but was not consistently the
command environment: direct `python3 scripts/...` calls depended on whether
`check.sh` had exported the venv, and Ruff had configuration but no gate. Both
make a green check say less than it appears to say.

## Scope

### In scope

- Room and Compose stability source readers
- Changed-module ownership and compile/test selection
- Python command environment and Ruff
- Sync allowlist PostgreSQL parsing
- Wheel packaging and isolated installation
- Touch-target modifier coverage
- Toolchain resolution and mise pins
- JUnit GitHub annotation escaping
- Git hook environment isolation

### Out of scope

- Rewriting `sgate`, emulator, Maestro or traceability architecture
- Replacing the affected-test selector or the pre-push ratchet
- Product Kotlin behavior
