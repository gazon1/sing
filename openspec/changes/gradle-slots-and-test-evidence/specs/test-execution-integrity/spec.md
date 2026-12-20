## ADDED Requirements

### Requirement: REQ-31 Local Gradle invocations share one concurrency boundary

Ordinary local repository POSIX Gradle invocations SHALL acquire a slot from
one stable machine-wide per-user pool before the client starts and retain it
until the client exits. The pool SHALL be independent of worktree/scratch
paths, and nested invocations SHALL reuse the parent slot. Missing admission
tooling or a slot timeout SHALL fail without starting Gradle, unless the operator
explicitly selects the visible isolated-diagnostics opt-out. CI SHALL use its
own concurrency policy. Pool occupancy, configured limit and wait SHALL be
inspectable.

#### Scenario: Concurrent agents have different temporary directories

- **Given** multiple updated worktrees with different temporary directories
- **When** each agent invokes a local Gradle build or test
- **Then** the invocations contend for the same pool and the number of running clients stays within its measured limit
- **And** a nested invocation does not acquire an additional slot

#### Scenario: Admission tooling is missing

- **Given** a local command without the required semaphore executable
- **When** a normal Gradle invocation is requested
- **Then** it fails before Gradle starts with setup guidance

### Requirement: REQ-32 Cross-worktree cache reuse preserves Gradle state isolation

Identical declared inputs of an eligible task SHALL permit restoration from a
shared local Build Cache across private Gradle homes. Changed inputs SHALL
produce the corresponding new outputs. Disabling or emptying the cache SHALL
still allow correct execution. Daemon registries and per-version Configuration
Cache keystores SHALL be distinct and private. A bounded regression fixture
SHALL exercise these behaviors using the pinned wrapper and temporary homes.

#### Scenario: A second worktree uses the shared cache

- **Given** a task has written a cache entry for deterministic input in one temporary worktree home
- **When** a second worktree runs the same task with identical input
- **Then** Gradle restores the output from the shared cache with identical bytes
- **And** both homes have independent daemon registries and keystores
- **When** the second worktree changes the declared input or disables caching
- **Then** the task produces the correct bytes for that invocation

### Requirement: REQ-33 Restored reports do not prove test execution

Test tasks SHALL use Build Cache restoration only when their declared inputs,
outputs and evidence consumers support replay. Tasks whose results are required
as evidence of execution SHALL refuse Build Cache restoration. A report gate
receiving a Gradle outcome of `FROM-CACHE` for such a task SHALL refuse to count
its reports as executed tests, regardless of their timestamps or counts. Full
and repeated evidence lanes SHALL execute their required populations.

#### Scenario: Restored XML appears recent

- **Given** a test XML report has sufficient tests and a recent modification time
- **And** the Gradle log records that test task as `FROM-CACHE`
- **When** the executed-test count gate reads those reports and the log
- **Then** it rejects them as evidence of this execution
