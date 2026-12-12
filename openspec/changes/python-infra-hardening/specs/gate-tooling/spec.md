# gate-tooling

## ADDED Requirements

### Requirement: REQ-TOOLING-8

Repository Python commands SHALL run with the checkout's uv project interpreter.
The `just` command surface SHALL make `scripts/src/.venv/bin` available without a
manual export, and the Ruff gate SHALL use a version pinned by mise.

Ruff SHALL check Python imports and public module docstrings in hk and CI.

#### Scenario: A just recipe runs a Python gate

- **Given** a checkout synchronized by `just setup`
- **When** a just recipe invokes `python3 scripts/...`
- **Then** it uses the checkout's uv project interpreter
- **And** it does not depend on a globally installed Python package

#### Scenario: Ruff is missing

- **Given** the pinned Ruff tool is not installed
- **When** the gate suite runs
- **Then** the Ruff step fails loudly rather than skipping

### Requirement: REQ-TOOLING-9

Source readers SHALL treat Kotlin string literals and comments as data, not as
structure. A parenthesis, brace or comment marker inside a literal SHALL NOT end
a constructor, class body, preview body or field reference.

#### Scenario: A default value contains a closing parenthesis

- **Given** a Room entity or stability-contract class whose default value is `")"`
- **When** the source reader scans the declaration
- **Then** it reads every following property
- **And** a later mutable property is still reported

#### Scenario: A preview contains a closing brace in a string

- **Given** a preview function whose string literal contains `"}`
- **When** the unwired-surface reader blanks the preview body
- **Then** the call after the literal is still inside the blanked body

### Requirement: REQ-TOOLING-10

PostgreSQL syntax SHALL be parsed by a PostgreSQL parser. A static `INSERT ...
SELECT` SHALL be read as rows; a computed or dynamic row SHALL remain a named
failure rather than being called a syntax error.

#### Scenario: A migration inserts constants with SELECT

- **Given** an allowlist migration using `INSERT ... SELECT` with constant values
- **When** the sync allowlist gate runs
- **Then** the rows are checked against the derived field list

#### Scenario: A migration computes a row from another query

- **Given** an `INSERT ... SELECT` whose values are columns from another table
- **When** the gate cannot resolve the values statically
- **Then** it fails with an unreadable-row finding
