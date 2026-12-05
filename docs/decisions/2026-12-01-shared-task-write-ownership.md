---
title: "Who owns a task write that two writers must share"
date: 2026-12-01
status: superseded
superseded-by: 2026-12-02-the-repository-transaction-owns-the-task-write
tags: [mvi, concurrency, tasks, architecture]
issue: "#3280"
---

# Who owns a task write that two writers must share

Investigation outcome for #3280, the follow-up to the #3266 audit and its #3279 fixes. This
ADR records the decision the investigation leads to; the change it proposes is deliberately
**not** implemented here — it is carved out into a separate, narrowly scoped follow-up issue.

## Context

Epic #3225 chose to retain the in-repo MVI and adopt borrowing only where a demonstrated
local problem warranted it (`2026-11-27-mvi-architecture-direction.md`, settling #3235).

The #3266 audit found three lost-update sites and #3279 fixed each with a per-writer
`Mutex`:

| Writer | Lock | Bound as | Covers |
|---|---|---|---|
| `UpdateTaskUseCase.invoke(id, transform)` | private `Mutex` | `factory` | task row read-modify-write (title draft, description flush, entity edits) |
| `TaskEntitySlot` tag paths (`setTags`/`removeTag`/`restoreTag`) | private `tagWriteLock` | slot instance | task tag set — delta **and** replacement writers |
| `ProposalDispatch` tag paths (`AddTags`/`RemoveTags`/`SetTaskTags`) | private `tagWriteLock` | `factory` | AI proposal writes of the task tag set |

All three locks are instance-private, and all three DI bindings are factories, so every
injection point got its own lock. That is the granularity the defects actually needed — one
writer, one critical section — but it is keyed by **writer**, not by **resource**. The audit
closed #3266 with the cross-writer half of the boundary explicitly open, and #3280 was created
to decide who owns a lock that more than one writer must share.

## Idea

The investigation walked the four refined questions of #3280 and ended on a split verdict.

### 1. What the MVI runtime owns — and does not

`MviViewModel.onIntent` is a dispatch entry point, and the runtime (`:mvi`) intentionally owns
no write ordering: no intent execution policy, no queue, no scheduler. It owns the state flow
(`updateState`/`setState` CAS — atomic **state** read-modify-write only), the single-consumer
`EventBus`, the error funnel and the VM-owned scope cancellation.

That is still the right default. Per-VM Intent dispatch ordering cannot protect a write that a
*second, independently created* ViewModel performs — the second VM has its own dispatch loop and
its own scope, so a policy inside the first VM's loop is not a policy the second VM can see. The
runtime therefore keeps its no-ordering line, recorded in
`2026-11-27-concurrency-policies-are-per-writer-locks.md`.

The four ownership mechanisms the investigation compared — a per-writer local mutex, a shared
resource-keyed mutex, an MVI intent execution policy, and a combination of the two — were weighed
against the requirements. The first two answer cross-writer ordering on the domain side, the third
cannot order a dispatch loop it does not own, and the fourth was not needed for the demonstrated
pairs. The dispatch-to-execution mapping the investigation was asked to record is: an intent enters
`MviViewModel.onIntent`, execution is the ViewModel's own coroutine work, and cancellation is the
VM-owned scope — and none of the three carries a cross-ViewModel ordering guarantee, which is why the
boundary moved below the runtime.

### 2. The concrete cross-writer boundaries that are open

| # | Writer pair | Same resource, same process, different lock objects? |
|---|---|---|
| 1 | Task detail user tag write (`TaskEntitySlot.tagWriteLock`) ↔ task detail / proposal AI tag write (`ProposalDispatch.tagWriteLock`) | **Yes.** Even inside one `TaskDetailCoordinator` the slot and the dispatch are different writer objects with different `Mutex`es; the slot writes through `TaskRepository.setTags`, the dispatch through the same singleton repository. A user remove racing an AI add is a lost-update class |
| 2 | Task detail task-row write (`UpdateTaskUseCase` of coordinator instance A) ↔ project detail task write (`UpdateTaskUseCase` of `ProjectDetailViewModel`) | **Yes.** Both resolve the task row whole via read-modify-write; both are factory-scoped, so the two ViewModels hold different `Mutex`es for the same `TaskId` |
| 3 | Task detail coordinator instance A ↔ task detail coordinator instance B, same `TaskId` | **Yes.** Two live instances (two nav entries / deep links onto one task) each hold their own use case and slot locks |
| 4 | Note editor write ↔ proposal-card write | **Yes.** Recorded in `2026-11-30-the-note-editor-closes-by-writing.md`: the card writes the note row outside the editor's writer lock; the human owner resolved the residual on 2026-12-01 in favour of editor-wins policy rather than a shared lock |

Series writes make the fourth corner concrete: `UpdateTaskSeriesUseCase` is a second instance with
a second lock, so a series write and an occurrence write of the same row are not ordered either — and
the coordinating key has to be the task row the write actually rewrites, which is what Decision 4
fixes.

### 3. Where the shared owner already is

The interesting finding: the task-row read-modify-write lives **in the write path that performs
it**, not in the repository singleton by construction. `UpdateTaskUseCase.invoke` reads the task row
through the shared repository, applies the transform and writes it back inside its own writer-scoped
`Mutex`; the tag writes perform their own transactional read-modify-write in `TaskRepositoryImpl`.
The task repository is a `single` in the domain module — the same instance the proposal dispatch, the
project detail ViewModel and the task detail slots all resolve — but a singleton does not by itself
serialize operations performed by independently scoped writer critical sections around it. Whether a
compensating boundary should move to a shared owner is therefore a decision about where the keyed
boundary is placed (the writer seam the task detail, proposal-dispatch and project-detail write paths
cross), not a mechanical relocation into the repository.

Whether that boundary could instead be a repository-level atomic read-modify-write — read, transform and
write inside one `UnitOfWork` write transaction — was evaluated as the alternative. Room serialises write
transactions over a single write connection, so an RMW whose read falls inside the transaction it writes back
is serialised per row without any in-memory lock; what the present design lacks is precisely that the reads
sit outside the transaction that performs the writes. Bringing the read inside the transaction would therefore
serialise same-row whole-entity RMWs at the database level while the transaction keeps the row-and-outbox commit
atomic. The shared keyed lock is retained for the demonstrated cross-writer pairs because some writers compute
their read outside the repository write path (tag deltas) and because the decision records *where* the boundary
is placed rather than performing a mechanical relocation.

### 4. Database transactions are complementary, not a substitute

`UnitOfWork` (`RoomUnitOfWork` → Room `withWriteTransaction`) already makes the row write and
the sync-outbox write commit together or not at all (`2026-10-05-who-owns-a-row-and-the-patch-that-describes-it.md`).
That is atomicity of *commit*, not serialisation of a *read-modify-write*. With no version/CAS
column (deferred in `2026-09-27-write-layer-soundness.md`, ledger #8), a transaction cannot order
two independent read-then-write sequences; the in-memory lock stays necessary. The transaction
therefore complements the lock rather than replacing it.

## Decision

1. **Keep the MVI runtime free of cross-entity write ordering.** No intent execution policy, no
   global or per-VM queue. This decision is reaffirmed by the investigation; the runtime already
   refused the abstraction and #3280 does not reopen that question.
2. **Keep the per-writer local `Mutex`es for the single-writer invariants #3279 fixed.** They are
   the right granularity for one writer owning one resource.
3. **Adopt a shared, resource-keyed write boundary for writer pairs that share a task write.**
   A reusable keyed lock is **justified**: there are today at least two production call paths that
   must coordinate on the same task key (task tag writes from the user slot and from the AI proposal
   path; task-row writes from the task detail and from the project detail; series writes that rewrite
   member task rows) and the per-writer locks demonstrably do not order them. The abstraction is
   **not** a generic lock framework and **not** an MVI policy; it is the smallest shared owner for one
   resource key.
4. **Proposal for the follow-up implementation:** a keyed mutex owner (`KeyedMutex<TaskId>`-shaped,
   or a keyed `Mutex` registry) resolved from the shared core/domain DI as a singleton — reached by
   the task detail write paths, the proposal dispatch and the project-detail task writes — that
   coordinates task-row read-modify-write on the task key. Series writes are coordinated through
   that same key: a series update that rewrites member task rows acquires the task-keyed lock of
   every member row it rewrites, in ascending task-key order, before it reads and writes those rows,
   so that a series write and an occurrence write that target one task row are ordered. The unified
   contract is therefore keyed on the task row rather than on the series operation as a whole: an
   occurrence write takes the task-keyed lock of its row, and a series write takes the task-keyed
   locks of the member rows it rewrites, in ascending task-key order. The keyed owner was evaluated
   for registry lifecycle, cleanup safety, cancellation and exception behaviour and lock ordering
   before the follow-up; the conclusions of that evaluation, and the failure scenarios considered, are
   recorded in this decision and constrain the implementation. No global mutex, no serialization of
   independent operations, no lock in `:mvi`, no cross-process/device claim.

   **Recorded evaluation of the keyed owner.** The investigation closed the open questions of #3280
   against this candidate design:

   - registry lifecycle — the owner is a singleton resolved from the shared core/domain DI, so the
     keyed lock set lives and dies with the owner rather than with a per-task instance;
   - cleanup safety — no lock is removed while a writer may still be waiting on it: a waiter holds
     its reservation, and an owner drops an entry only once its waiters have released;
   - cancellation and exception behaviour — a cancelled waiter releases its reservation without
     blocking the remaining writers for the same key, and a failed critical section releases the lock
     (a coroutine `Mutex` is not poisoned by a propagated exception);
   - lock ordering — an occurrence write holds one task key at a time, and a series write acquires
     the member task keys in ascending order before it reads or writes any member, so task-write locks
     cannot deadlock against each other through ordering;
   - granularity — the boundary stays per task key, so independent task keys remain independently
     writable and no unrelated task is serialized behind another.

## Rationale

- The runtime's no-ordering line is correct and stays; the gap is at the seam between two writers
  that share a resource, not in the dispatch loop.
- A keyed boundary at the task-write level is smaller than a framework and answers the actual
  seam: it replaces per-writer-instance compensating locks with per-resource mutual exclusion
  where more than one writer exists, while single writers keep their local lock.
- The investigation found the shared owner candidate already present (the task repository
  singleton) and the DB transaction already present (row + outbox atomicity) — the missing piece was
  the logical, cross-writer ordering, which only an in-process keyed lock can give today (until the
  deferred version column lands).

## Consequences

- The #3279 locks remain as the single-writer critical sections; cross-writer pairs move under the
  shared keyed boundary in the follow-up.
- The follow-up must pick the minimal API (task-id key type) and keep the owner as a singleton; the
  registry cleanup, cancellation semantics, lock ordering and granularity recorded in Decision 4
  constrain the implementation rather than deferring those questions.
- Known limits carried forward unchanged: in-memory only, single process (Android / JVM Desktop);
  not cross-process, cross-device or database-transaction protection; the version-column problem
  stays deferred.

## Links

- #3225 (epic), #3266 (audit), #3279 (fixes), #3280 (this investigation), #3235 (MVI direction).
- `docs/decisions/2026-11-27-concurrency-policies-are-per-writer-locks.md` — the per-writer decision this one extends.
- `docs/decisions/2026-11-27-mvi-architecture-direction.md` — the retained-MVI decision.
- `docs/decisions/2026-11-30-the-note-editor-closes-by-writing.md` — the note-writer/resolver policy that predates this one.
- `docs/decisions/2026-09-27-write-layer-soundness.md` — deferred version column.
- `docs/decisions/2026-10-05-who-owns-a-row-and-the-patch-that-describes-it.md` — the unit of work.
- Code: `UpdateTaskUseCase`, `TaskEntitySlot`, `ProposalDispatch`, `TaskDetailDraftWriter`,
  `TaskRepositoryImpl` (`single<TaskRepository>`), `UnitOfWork`.

## Sequence of the relevant call paths

Across an MVI dispatch the execution chain is intent → `MviViewModel.onIntent` → the ViewModel's
own coroutine work → the domain writer; the runtime owns dispatch, execution and cancellation within
a ViewModel and none of the three orders a write that another ViewModel performs.

```
TaskDetailCoordinator (VM instance A)                    ProjectDetailViewModel (VM instance B)
  │  slot writes task row ──MutexA──►                       │  move-task writes task row ──MutexB──►
  │  slot writes tag set ──tagLockA──►                      │
  │        │                                                │
  │        └──► TaskRepository (single) ◄─── same row, same tag set
  │
ProposalDispatch (factory instance C) ──tagLockC──► TaskRepository.setTags(taskId, …)
  │   (AI confirm; user slot may write concurrently on the same taskId)
```
