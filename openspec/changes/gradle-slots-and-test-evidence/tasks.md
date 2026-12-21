## 1. Local concurrency (#3829)

- [x] Inventory local launch surfaces and verify pinned heavy semantics.
- [x] Route local CLI Gradle admission through the single stable pool, fail closed, and reconcile status.
- [x] Exercise independent worktree-like environments, nested calls, signals, failures and CI independence.
- [ ] Measure representative single and concurrent full test runs and record the basis of the slot limit. **Blocked on this host:** 18-23 GiB available RAM, 25-323 load, 6.8-66.9% CPU PSI observed across 86 samples while other worktree Gradle runs were active; no controlled full-suite comparison was started. **Still blocked on 2026-12-22:** preflight found active Gradle clients/test forks in other worktrees, 25.05 GiB available RAM, load 53.11/16 (3.32/core), CPU PSI `some avg10` 65.74% and 8 GiB swap used; no controlled invocation started.

## 2. Cache contracts (#3633, #3830)

- [x] Add the isolated pinned-wrapper cache restore, invalidation and private-keystore fixture and wire both test lanes.
- [x] Inventory repository Test tasks and determine their evidence-based cache disposition.
- [x] Preserve the fresh-execution policy and reject restored reports at the count gate.
- [x] Verify real Gradle Test-task selection inputs invalidate UP-TO-DATE and refresh the run manifest.
- [x] Verify the final launcher/cache fixtures and real Gradle build policy, then validate the specification.
