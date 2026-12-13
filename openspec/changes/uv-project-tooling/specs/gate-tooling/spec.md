# gate-tooling

## MODIFIED Requirements

### Requirement: REQ-TOOLING-1

The repository Python tools SHALL use the uv project rooted at `scripts/src` as
their single reproducible dependency source. The committed `uv.lock` SHALL
resolve every project dependency, dependency group and console entry point. A
fresh checkout SHALL be able to synchronize the project with uv and run its
CLIs without a manually maintained virtual environment.

Documentation dependencies SHALL be represented as the `docs` dependency group.
External binaries the gates invoke SHALL remain managed by mise and SHALL be
available on PATH to commands launched through uv. Repository commands SHALL
use the standard `mise`, `uv`, `git` and `hk` surfaces rather than custom Python
installers, preflight checks, project-entry wrappers or worktree setup scripts.

A built wheel SHALL install in a clean environment and expose every runtime
package and declared entry point, including `sgate.gatekit` and traceability
scenario data.

#### Scenario: A machine that has never run the gates

- **Given** a fresh checkout with mise and uv installed
- **When** the documented uv synchronization and run commands are executed
- **Then** the project environment is created at `scripts/src/.venv`
- **And** the requested CLI runs from this checkout's project

#### Scenario: The unit tests run the scripts with a minimal environment

- **Given** the gate CLI is installed in the project environment
- **And** it is not on `PYTHONPATH`
- **When** the gate scripts' own unit tests run
- **Then** the scripts import the gate CLI successfully

#### Scenario: Two worktrees run concurrently

- **Given** two worktrees of the repository
- **When** each synchronizes its `scripts/src` project
- **Then** each resolves the editable source from its own worktree
- **And** neither synchronization changes the other worktree's environment

#### Scenario: Documentation dependencies are synchronized

- **Given** the `docs` dependency group is declared in the project
- **When** the project is synchronized with that group
- **Then** documentation commands run from the locked group
- **And** no separate documentation requirements file is needed

#### Scenario: A built wheel misses a runtime package

- **Given** a runtime subpackage is absent from the built wheel
- **When** the wheel smoke imports every declared runtime package
- **Then** the smoke fails and names the missing import

### Requirement: REQ-TOOLING-2

A missing tool SHALL be a loud failure that names the fix, never a skip.

Setup SHALL be one documented command: `just setup` SHALL install mise's pinned
external tools and synchronize the locked uv project. A missing tool or Python
dependency SHALL fail the command that needs it rather than pass silently.

#### Scenario: A tool that is not installed

- **Given** the link checker is not on `PATH`
- **When** the gate command runs without `just setup`
- **Then** it reports the link checker as missing
- **And** it exits non-zero

#### Scenario: Every tool is installed

- **Given** every external and Python tool the gate suite needs is present
- **When** `just setup` and the gate command run
- **Then** the gate command uses the mise and uv versions from the checkout
- **And** it exits zero

### Requirement: REQ-TOOLING-3

A gate run SHALL measure the checkout it is run in. The Python environment the
gates use SHALL resolve to the uv project of that checkout and not to another
checkout's environment. The pre-push ratchet SHALL bind the base tree it
measures, and an origin check SHALL name the path when a package resolves
outside the tree being measured.

#### Scenario: The tooling belongs to another checkout

- **Given** the gate CLI resolves to a path outside this checkout
- **When** the origin check runs
- **Then** it fails
- **And** it names the checkout the tooling resolved to

#### Scenario: The tooling belongs to this checkout

- **Given** the gate CLI resolves from this checkout's `scripts/src/.venv`
- **When** the origin check runs
- **Then** it reports the tooling as serving this checkout
- **And** it exits zero

#### Scenario: A stale PATH names another environment

- **Given** another checkout's console script is earlier on PATH
- **When** a provenance check runs through this project environment
- **Then** the project environment still answers with this checkout
- **And** the pre-push ratchet binds the base tree it measures

#### Scenario: The gates run from the shell registry

- **Given** the gate suite is run through the shell registry
- **When** a gate that uses the gate tooling runs
- **Then** the tooling it uses is this checkout's
