## 1. Local concurrency (#3829)

- [x] Inventory local launch surfaces and verify pinned heavy semantics.
- [x] Route local CLI Gradle admission through the single stable pool, fail closed, and reconcile status.
- [x] Exercise independent worktree-like environments, nested calls, signals, failures and CI independence.
- [ ] Measure representative single and concurrent full test runs and record the basis of the slot limit. **Blocked on this host:** 18-23 GiB available RAM, 25-323 load, 6.8-66.9% CPU PSI observed across 86 samples while other worktree Gradle runs were active; no controlled full-suite comparison was started.

## 2. Cache contracts (#3633, #3830)

- [x] Add the isolated pinned-wrapper cache restore, invalidation and private-keystore fixture and wire both test lanes.
- [x] Inventory repository Test tasks and determine their evidence-based cache disposition.
- [x] Preserve the fresh-execution policy and reject restored reports at the count gate.
- [x] Verify the final launcher/cache fixtures and real Gradle build policy, then validate the specification.
