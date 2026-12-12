# Design

The Python gates remain repository-specific policy. Standard tools own the
mechanisms they are good at:

- `scanners.source_text` is the single Kotlin lexical boundary for braces,
  parentheses and comments used by the Room, Compose, unwired-surface and
  settings readers.
- `settings.gradle.kts` supplies the declared Gradle modules, while the generated
  source-roots model and committed source-root inventory supply project
  directories. The root declaration is required; only an explicitly supplied
  test-fixture path may use the module fallback. Both ownership tables are
  validated structurally and semantically. Two answers for one module, one
  directory claimed by two modules, unsafe paths and a generated/committed
  disagreement make the graph untrustworthy. Every planner entry
  (`changed-modules`, `compile-changed`, pre-push) refuses before using such a
  graph; a missing directory is never replaced by the include path;
- mise owns external tool installation and the checkout uv environment;
- Ruff owns Python imports and module-docstring checks;
- pglast owns PostgreSQL syntax, while the allowlist gate keeps its own policy
  for dynamic SQL and unreadable rows.
- the wheel is tested as an artifact: an empty environment, dependencies from
  uv's resolver, imports and console scripts from the installed distribution,
  and no system `purelib`, user site or source tree on the import path. The
  probe must run from the test virtualenv with safe-path enabled.

The SQL reader keeps a fallback for dynamic PL/pgSQL because pglast does not
interpret PL/pgSQL bodies. A static insert is located by the parser's `RawStmt`
locations, and the exact statement is parsed before its `InsertStmt` is read.
This keeps several statements, dollar-quoted bodies and data-modifying CTEs
from disabling the AST path. A static `INSERT ... SELECT` is read from the
tree; a computed row remains a named failure.

Git invokes the hooks directly, and each hook entrypoint asks
`sgate.gatekit.gitenv` which inherited repository variables to clear before it
starts a child Git command. Python scripts do not grow their own copy of the
list. Tests exercise that boundary through commit, checkout, linked worktrees,
merge and a deliberately foreign git environment.

The easement workflow installs mise before it asks `toolchain-version.py` to
resolve the pinned binary. A resolver failure exits the step instead of writing
an empty version that turns the download into `releases/download/v/`.

Tests cover parser and tool behavior. They do not re-encode the current shape of
CI YAML, `hk.pkl` or `mise.toml`: actionlint, yamllint, `hk` itself and the real
tool invocations are the enforcement for declarations. CI runs `hk validate`
against the real Pkl file rather than restoring a config-shape test.
