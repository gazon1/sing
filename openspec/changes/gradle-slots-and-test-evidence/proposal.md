# One local Gradle slot pool and fresh test evidence

## Why

Local agents can bypass the machine-wide Gradle slot pool through differing
scratch directories, missing tooling or direct entry points. The shared local
Build Cache topology also lacks a real task restoration regression, while
historical test evidence must distinguish restored reports from execution.

## What Changes

- Every ordinary local POSIX Gradle invocation uses one stable, bounded slot pool.
- The existing Build Cache and worktree-isolation contract has an executable
  cross-home restoration and invalidation fixture.
- Test output reuse requires a compatible evidence contract. Current repository
  test tasks require execution and the count gate rejects restored evidence.

## Impact

- Affected spec is `test-execution-integrity`.
- Affected surfaces are the Gradle launchers, home-layout contract tests,
  local/CI gate wiring, test-run manifests and test-report consumers.
- Related issues are #3829, #3830 and #3633. The design and inventory live in
  `docs/decisions/2026-12-21-gradle-slots-and-test-evidence.md`.
