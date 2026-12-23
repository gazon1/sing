# Design

The decision, pinned semaphore contract, entry-point and test task inventories,
resource measurements and rollout considerations live in the corresponding ADR
`2026-12-21-gradle-slots-and-test-evidence`.

The launcher owns admission for all repository POSIX CLI Gradle commands. A
stable per-user directory and named pool keep it independent of temporary and
Gradle user homes. Generic hook timeouts cannot grant admission. CI continues
to use its own concurrency policy. The existing home-layout code owns cache
and daemon isolation.

A deterministic built-in Gradle task proves cache restoration in two temporary
homes. Real test tasks continue to refuse Build Cache restoration because their
run manifests and report consumers measure execution. The count gate checks the
Gradle outcome to prevent restored XML from satisfying the execution floor.
