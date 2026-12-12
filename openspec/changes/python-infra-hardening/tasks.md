# Tasks

- [x] Make Room and Compose source readers ignore parentheses and braces inside
  Kotlin literals and comments, with positive controls for the measured shapes.
- [x] Make unwired preview blanking and settings comment stripping use the shared
  lexical reader, with controls for `}` and `https://` inside strings.
- [x] Validate generated and committed module ownership, refuse malformed,
  ambiguous or conflicting data, and preserve nested and custom modules.
- [x] Put the checkout uv environment on the normal command PATH.
- [x] Add the pinned Ruff gate to hk and CI, and make the existing Python tree pass it.
- [x] Add pglast, select the exact `RawStmt`/`InsertStmt`, and read static
  `INSERT ... SELECT` rows from its tree while keeping dynamic rows a named
  failure.
- [x] Cover `requiredSize`, `requiredWidth` and `requiredHeight` in touch-target checks.
- [x] Resolve tool versions through mise and pin every gate tool used by CI.
- [x] Escape workflow-command data and properties emitted by JUnit annotations.
- [x] Build the wheel, install it into an empty environment through uv, and
  execute every runtime package, packaged scenario and console entry point from
  that installation with no source, system or user-site import path.
- [x] Cover module ownership with generated, committed and missing metadata,
  including custom directories, stale fallback data and loud source conflicts
  in every planner (`changed-modules`, `compile-changed`, pre-push).
- [x] Install mise before the easement workflow resolves its pinned binary and
  fail the step when the resolver cannot answer.
- [x] Validate `hk.pkl` with the real `hk validate` command in CI instead of a
  test that re-encodes the declaration.
- [x] Exercise commit, checkout, merge, linked-worktree and foreign-`GIT_*` hook
  boundaries while taking the variable list from `sgate.gatekit.gitenv` once.
- [x] Remove tests that only re-encode declarative CI, `hk` and tool-pin
  configuration; their real tools and workflow validators are the enforcement.
- [x] Run the affected Python tests, Ruff, the gate suite and OpenSpec validation.
