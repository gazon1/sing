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

### Requirement: REQ-TOOLING-11

Module ownership data SHALL be complete and unambiguous before a check plan is
built. Malformed table rows, duplicate module answers, duplicate directory
claims, unsafe project directories and disagreements between generated and
committed ownership SHALL fail the plan.

#### Scenario: Generated ownership is stale

- **Given** a generated model that names one directory for a module
- **And** the committed inventory names another directory for the same module
- **When** a changed path would use that module
- **Then** the planner refuses with a diagnostic naming both answers
- **And** no check plan is returned

#### Scenario: A nested module shares a parent directory

- **Given** a nested module with a longer project-directory prefix
- **When** a file under the nested module changes
- **Then** the longest valid module prefix owns the file

### Requirement: REQ-TOOLING-12

Wheel verification SHALL isolate the installed artifact from the source tree and
from system or user site packages. The probe SHALL confirm that it runs from the
test virtualenv before checking runtime imports, package data and entry points.

#### Scenario: The checkout is on disk during wheel verification

- **Given** a wheel installed into a fresh virtualenv beside the source tree
- **When** the verification imports every runtime package and runs every entry point
- **Then** every module resolves inside that virtualenv
- **And** a missing wheel dependency cannot be satisfied from the checkout or a
  user site package

### Requirement: REQ-TOOLING-13

Git hook entrypoints SHALL clear inherited repository variables before running a
child Git command, and the variable list SHALL have one owner.

#### Scenario: A hook fixture creates its own repository

- **Given** a hook invoked with `GIT_DIR`, `GIT_WORK_TREE`, `GIT_INDEX_FILE` and
  `GIT_COMMON_DIR` pointing at another repository
- **When** the fixture runs Git in its temporary repository
- **Then** Git reads and writes only the fixture repository
