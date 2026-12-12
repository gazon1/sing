# Design

The Python gates remain repository-specific policy. Standard tools own the
mechanisms they are good at:

- `scanners.source_text` is the single Kotlin lexical boundary for braces,
  parentheses and comments used by the Room, Compose, unwired-surface and
  settings readers.
- the source-root inventory and the generated source-roots model supply module
  directories, so a custom Gradle `projectDir` is not guessed from an include
  path. A disagreement between those sources is a planner error; the committed
  owner is retained in the diagnostic path so the file is not silently lost,
  and every planner entry (`changed-modules`, `compile-changed`, pre-push)
  refuses before using the graph;
- mise owns external tool installation and the checkout uv environment;
- Ruff owns Python imports and module-docstring checks;
- pglast owns PostgreSQL syntax, while the allowlist gate keeps its own policy
  for dynamic SQL and unreadable rows.
- the wheel is tested as an artifact: an empty environment, dependencies from
  uv's resolver, imports and console scripts from the installed distribution,
  and no system `purelib` or source tree on the import path.

The SQL reader keeps a fallback for dynamic PL/pgSQL because pglast does not
interpret PL/pgSQL bodies. A static insert is located by the parser's `RawStmt`
locations, and the exact statement is parsed before its `InsertStmt` is read.
This keeps several statements, dollar-quoted bodies and data-modifying CTEs
from disabling the AST path. A static `INSERT ... SELECT` is read from the
tree; a computed row remains a named failure.

Git invokes the hooks directly, and each hook entrypoint clears the inherited
repository variables before it starts a child Git command. Tests exercise that
boundary through checkout, linked worktrees, merge and a deliberately foreign
git environment; Python scripts do not grow their own copy of the cleanup.

The easement workflow installs mise before it asks `toolchain-version.py` to
resolve the pinned binary. A resolver failure exits the step instead of writing
an empty version that turns the download into `releases/download/v/`.

Tests cover parser and tool behavior. They do not re-encode the current shape of
CI YAML, `hk.pkl` or `mise.toml`: actionlint, yamllint, `hk` itself and the real
tool invocations are the enforcement for declarations. CI runs `hk validate`
against the real Pkl file rather than restoring a config-shape test.
