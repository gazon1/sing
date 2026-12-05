---
title: "The repository transaction owns the task write"
date: 2026-12-02
status: accepted
tags: [concurrency, tasks, architecture, repository]
issue: "#3331"
supersedes: 2026-12-01-shared-task-write-ownership
---

# The repository transaction owns the task write

Implements #3331. Supersedes `2026-12-01-shared-task-write-ownership`: the shared owner of a
task write is not an in-process keyed lock — it is the database transaction that performs
the write.

**On the date.** The decision was taken on 2026-12-01, and the record is dated 2026-12-02.
The supersede process requires the superseding record to carry a *strictly newer* date than
the record it supersedes (`2026-09-26-adr-supersede-process.md`), and the record it
supersedes is dated 2026-12-01 — the same day the decision was taken. The date is therefore
the day after the decision, so that the order of the two records is unambiguous.

## Context

The #3266 audit found three lost-update sites in the task write path, and #3279 fixed each
of them with a per-writer `Mutex`:

| Writer | Lock | Bound as |
|---|---|---|
| `UpdateTaskUseCase.invoke(id, transform)` | private `Mutex` | `factory` |
| `TaskEntitySlot` tag paths | private `tagWriteLock` | slot instance |
| `ProposalDispatch` tag paths | private `tagWriteLock` | `factory` |

All three locks are instance-private and all three bindings are factories, so the locks
ordered *one writer against itself* and nothing else. The #3280 investigation
(`2026-12-01-shared-task-write-ownership`) recorded the pairs that stay unordered — a user
tag write against an AI tag write, a task-row write against a project-detail write, two
live coordinators on one task — and proposed a shared, resource-keyed lock registry as the
answer.

The same investigation also recorded the alternative it did not choose:

> Room serialises write transactions over a single write connection, so an RMW whose read
> falls inside the transaction it writes back is serialised per row without any in-memory
> lock; what the present design lacks is precisely that the reads sit outside the
> transaction that performs the writes.

`#3331` asks for that alternative: the read-modify-write is atomic at the repository
boundary, and the local mutexes go away.

## Idea

Room 3.0.3's `withWriteTransaction` is `useWriterConnection { withTransaction(IMMEDIATE, block) }`.
A file-backed database has exactly one write connection, so two write transactions cannot
run at the same time: the second one waits for the first to commit, and its snapshot is
taken *after* that commit. A read issued inside the transaction therefore sees the state
the previous writer committed — the read-modify-write is serialised per row by the database
itself, with no lock object, no registry, and no key.

The transaction was already there: `UnitOfWork` (`RoomUnitOfWork`) wraps the row write and
the sync-outbox write so they commit together or not at all
(`2026-10-05-who-owns-a-row-and-the-patch-that-describes-it.md`). What was missing was
that the *read* sat outside it. Bringing the read inside the transaction turns an existing
guarantee (atomic commit) into the one the writers need (atomic read-modify-write).

## Decision

1. **The repository owns the read-modify-write of a task row.** `TaskRepository.updateWith(id, transform)`
   reads the row, applies the transform and writes the result inside one `UnitOfWork.write`.
   The caller no longer holds a snapshot: it hands over a *change*, and the change is
   applied to what the database holds at the moment of the write. `UpdateTaskUseCase` and
   Project Detail's `MoveTaskToProject` go through it, and their private `Mutex` is gone.

2. **The repository owns the read-modify-write of the tag set.** `addTags` and `removeTags`
   are explicit deltas, `setTags` is the explicit replacement, and all three share one
   writer — `TaskWriterRepositoryImpl.writeTagSet` — that reads the cross-ref set inside the
   transaction, writes the cross-refs, keeps the AI-suppression bookkeeping, realigns the
   series and enqueues the patch that describes the set. The suppression rule is a rule about
   the *delta* and the *actor*, so it belongs with the write that computes the delta rather
   than with the caller that used to read the set. `TaskEntitySlot` and `ProposalDispatch`
   lost their `tagWriteLock` and their own `getTagIds().first()` reads.

3. **The repository owns the read-modify-write of a task and the series it belongs to.**
   `TaskRepository.updateTaskOrSeries(taskId, then, decide)` reads the row **and** the
   members of the series the row belongs to inside the transaction that writes them, so a
   series write and an occurrence write of the same row are ordered by the database rather
   than by a lock one screen happened to hold.

   The operation is addressed by the **task**, not by the series: the membership is not the
   caller's to decide. The row is read inside the transaction, and the series it belongs to
   is the series it belongs to *at the moment of the write*. A detach that landed first means
   the change reaches the task alone — which is what the user meant when they edited the
   task that is no longer part of a series. Deciding on the snapshot the screen was holding
   would send the change to the members that remain and leave the edited task untouched.

   `decide` is the caller's rule — it says which rows the change reaches and what they
   become — and it runs inside the transaction, on the rows the database holds. `then` is the
   caller's own work that has to land with the write, and it runs in the same transaction.

   The decision is **bound** by what it may look at and by what it may answer. It decides
   only on the rows it was handed — the addressed task and the members of its series — and
   it does no I/O of its own; it may not return a snapshot it read elsewhere, because a
   snapshot is a fact about the past. Its answer has to include the addressed task and to
   stay inside the series. A decision that leaves the addressed row out writes something
   else and reports the write as done — the task the user edited is still there, unchanged.
   A decision that reaches rows outside the series writes rows the caller never looked at.
   Both are refused at the boundary, and the refusal rolls the write back with it: the
   repository checks the answer it was given rather than trusting it.

   One rule the repository **cannot** check is that the decision does no I/O of its own.
   The decision is the caller's code, called inside the transaction, and what it does with
   the database is not visible from the boundary — a decision that reads is a decision made
   outside the transaction, and the write it decides on may already be stale. That part is
   the caller's to keep; the repository keeps the part it can see.

   The membership of the addressed row is not the decision's to make either. The row was
   read inside the transaction, and the series it belongs to is the series it belongs to
   *now*; a decision that changes it detaches the row behind the repository's back, and
   the rows written after it are written against a membership that no longer holds. A row
   leaves its series through `detachFromSeries` and joins one through `adoptIntoSeries` —
   both are operations of their own, and both are the repository's.

4. **The repository owns the multi-row reads the decisions need.** Three decisions are
   about more than one row: the adoption of a legacy row into a series, the detach of one
   task from its series, and the merge of two series. Each gets an operation of its own
   that reads the rows the decision needs and writes the rows the decision names, in one
   transaction: `adoptIntoSeries`, `detachFromSeries`, `mergeSeries`. The *rule* stays in
   the use case and arrives as a callback — the repository owns the boundary, the caller
   owns the decision. A callback that throws rolls the write back, so a merge that
   refuses a batch leaves both series as they were.

5. **The recurrence re-plan is part of the series write, not a write after it.** A rule
   change is two writes — the rule on the rows, and the occurrences the new rule gives —
   and a series that carries one rule and the dates of another says two different things.
   `updateTaskOrSeries` therefore takes a `then` continuation that runs *inside the same
   transaction*: the re-plan is planned from the members that transaction wrote and is
   written by it, and a re-plan that fails rolls the rule change back with it. The
   continuation has **no default**: a caller that means to leave the occurrences alone
   says so out loud (`then = { }`), so the dangerous write — the one that changes the
   rule and does not re-plan — is never the easiest one to express. The
   alternative — re-planning after the series write committed — plans from a snapshot
   another writer has already replaced and writes the occurrences of a rule the series no
   longer carries. `MaterializeRecurringSeriesUseCase` reads the members and writes the
   plan inside a transaction of its own, so a caller that does not already hold the
   members gets the same guarantee.

   Whether the change is a *rule* change is decided on the rows the write was made on: the
   rules the rows carried before the write are read inside the transaction, next to the
   write they belong to. A rename or a re-tag leaves the rule alone and re-plans nothing; a
   series that had drifted is re-planned. The decision is not taken on the snapshot the
   screen was holding, because that snapshot's rule is a fact about the past.

   A rule change **without a materialiser is refused**, not half-applied. The series would
   carry the new rule and the window of the old one, and both writes would report success.
   The refusal happens inside the transaction, so the rule change rolls back with it.

   The plan is made from the **persisted** row, not from what the caller happened to
   hold: the template is the row the transaction read, the rule is that row's rule, and a
   caller-supplied rule that differs from it is refused rather than used. A template that
   is not among the members is refused as well: a plan made around a row the series does
   not hold would give the series occurrences of a row that left it. A plan made
   from a stale template is a plan of a series that no longer exists — and the window it
   writes would belong to the rule the series used to carry. The anchor stays a caller
   input, because it is a policy (which row the window starts from), not a fact about the
   series; the callers that derive it from a row read it *inside* their own transaction
   (`CompleteRecurringTaskUseCase` re-reads the occurrence and derives the rule, the
   anchor and the missed copies from that row).

   Turning a row into a series is the same boundary. `startSeries` writes the series id
   on the row that becomes the template, and it writes the row the database holds at that
   moment — not the copy the caller held when it asked. A snapshot is a snapshot another
   writer has already replaced: writing it back puts the older copy in place and the
   other writer's change is gone. The same read decides whether the row may become a
   series at all: a row that already carries a series id is another writer's series, and
   two series around one row are two stories about one piece of work, so the second one
   is refused inside the transaction rather than by the caller before it. The window is
   then planned from the row that was written.

6. **No keyed lock registry, no global mutex, no version column.** The boundary is the
   write transaction, which is a property of the database rather than an object that has to
   be registered, keyed, cleaned up and ordered. The deferred CAS column
   (`2026-09-27-write-layer-soundness.md`, ledger #8) stays deferred: the transaction
   serialises the writers without one.

7. **The fake mirrors the property, not the mechanism.** `FakeTaskRepository` holds one
   write lock over its read-modify-write operations, and exposes a `writeHook` that runs
   *inside* that critical section so a test can hold a write open where production holds a
   transaction. Its write scope is reentrant, so a nested write joins the outer one rather
   than deadlocking on the lock the outer one holds — the fake's nested write is a
   savepoint, like Room's. The series decisions it has to reproduce — the alignment of a
   batch to one series id, the refusal of a batch that carries two ids, the realignment of
   the members that disagree — live in `FakeTaskSeriesWrites` beside it, and the multi-row
   mutations — the adoption of a row into a series, the detach, the merge — live in
   `FakeTaskSeriesMutations` beside that, and the tag-set decisions — the delta computed from
   the set the task carries now, the suppression bookkeeping that follows the actor — live in
   `FakeTaskTagWrites` beside that: the fake repository has no room left to grow, and
   those decisions are about a series or about tags rather than about the repository as a whole.
   The row-level writes — the create, the whole-row update, the read-modify-write, the
   soft delete, the restore — live in `FakeTaskWrites` beside that, and the reads the
   repository answers from the store live in `FakeTaskReads` beside that: a write is a
   thing of its own and a read is a thing of its own, and the repository keeps only what
   belongs to the repository — the seam the callers see.

   A write that fails leaves nothing behind: the fake snapshots the task store when the
   outermost write begins and restores it when that write does not commit — a throw, or a
   cancellation — so a failed write in a test rolls back like the transaction it stands
   for. A fake that kept the rows of a failed write would let a test pass that production
   rolls back.

   The hook that stands for a **lost** write runs after that write committed, not inside
   it. The screen that went away is not a failed write — the row was written and the
   answer never came back — so the row has to be there when the take-back that follows
   looks for it. A hook inside the write would roll the row back with the write, and the
   take-back would find nothing to take back: the fake would answer "the row stayed"
   about a row that was never there. The hook that stands for a *failed* write is a
   different thing, and the write boundary itself is where a test provokes it.

   The nested write is a **savepoint**, not a second write: it snapshots the store when it
   starts and restores that snapshot if it fails, so a failed inner write leaves the outer
   write valid. Room says the same — a nested `withWriteTransaction` is a `SAVEPOINT` on
   the connection the outer transaction already holds, and a failure inside it rolls back
   to the savepoint rather than to the start of the outer transaction. A fake that treated
   a nested write as part of the outer rollback would swallow a failure that production
   keeps, and a test built on it would pass for the wrong reason.

8. **The writes live in a writer of their own; the repository stays the port's shape.**
   `TaskRepositoryImpl` grew a family of write operations, and they have one concern:
   *how a row lands in the database*. `TaskWriterRepositoryImpl` (data layer) holds them — the row
   write, the series batch, the realignment, the tag write, the link write, the patch,
   the series mutations — and the repository reads, observes and forwards. The
   transaction, the guard and the patch are written once, and the boundary is stated in
   one place rather than spread over a class that has to hold every write in the
   feature.

   The tag write belongs to the writer as well: `writeTagSet` reads the cross-ref set
   inside the transaction, writes the cross-refs, keeps the suppression bookkeeping,
   realigns the series and enqueues the patch. A rule about the delta and the actor
   belongs with the write that computes the delta, not with the caller that used to
   read the set — and the write is what the writer holds.

   A callback that runs inside a transaction decides; it does not reach outside. A
   callback that pushes to a remote service, sends a notification or writes a file
   cannot be undone by the rollback that follows it, so the work it does has to be
   either inside the transaction or after it — not in the middle.

   The writer's file is named `TaskWriterRepositoryImpl.kt` on purpose. The rules that
   keep a row and the patch that describes it together read the `feature` data files
   whose name ends in the `RepositoryImpl` suffix, and `EnqueueSiteIsScannedTest` fails a file
   that writes rows and enqueues patches without being one of them. A writer that
   enqueues its own patches has to live in a file the rules scan; a file the rules
   cannot see is a file the rules cannot fail. The writer implements no port — the
   port's implementation is `TaskRepositoryImpl`, and this is the write side it
   forwards to.

## Rationale

- The cross-writer pairs the #3280 investigation listed are ordered by the transaction
  itself. The task detail and the project detail write the same row through the same
  repository; the user slot and the AI dispatch write the same tag set through the same
  repository. Two coordinators on one task are two callers of one boundary.
- A keyed lock would have had to answer registry lifecycle, cleanup safety, cancellation,
  exception behaviour and lock ordering — the #3280 investigation spent a long paragraph
  answering those questions for an owner that the database already provides.
- The read has to be inside the transaction anyway for the row and its patch to commit
  together; a repository operation that reads and writes in one transaction is the same
  shape as the one that already exists, not a new layer.
- The AI-suppression rule (a tag the user took off by hand does not come back through an
  AI proposal) is a rule about the *delta* and the *actor*, so it belongs with the write
  that computes the delta rather than with the caller that used to read the set.
- The recurrence re-plan belongs to the same write as the rule change, because the two are
  one decision: "this series repeats like *that*" is not true until the rows carry the
  rule *and* the occurrences follow from it. Splitting them puts a window between the
  decision and its consequences — and that window is exactly where a second writer's rule
  change lands. The old `Mutex` in `UpdateTaskSeriesUseCase` did hold the two together,
  but only against itself: it was an instance-private lock on a `factory`-bound use case,
  so two instances raced freely. Restoring it would hide the race rather than close it.

## Consequences

- The three per-writer mutexes are gone, and with them the illusion that a lock on one
  instance of a `factory`-bound writer protects the row. The lock that remains is the
  database's, and it protects the row for every writer.
- The boundary is the *write transaction*. A reader that reads outside it — an observing
  flow, a screen that holds a snapshot — still sees the older state until the writer
  commits. That is the normal transactional behaviour, and it is what the flows are for.
- Writers that read a snapshot outside the transaction and write it back are **not**
  covered by this decision. The audit below lists the ones that remain: a writer that
  decides in SQL is safe, a writer that writes a whole row the caller holds is not a
  read-modify-write at all, and the two that did read outside the transaction — the
  detach and the merge — now have repository operations of their own.
- `FakeTaskRepository` now serialises its own writes. A test that needs two writers to
  overlap uses the `writeHook`; the real-database test
  (`TaskRepositoryAtomicWriteTest`) proves the property against Room rather than against
  the fake.
- The fake reproduces the *decisions* production makes inside its transaction, not only the
  lock: a series write aligns the batch to one series and refuses a batch that carries two
  series ids, a series write realigns the members it did not write, and a write of a row
  that is not there fails instead of inventing one. A fake that accepts what production
  refuses cannot fail the test that production would fail.
- The materialiser refuses a template that is not a member of the series, and refuses a
  rule that differs from the one the persisted row carries. Every production caller writes
  the template into the series in the same transaction before it materialises it, so the
  refusal fires for a caller that lost the row — which is what the refusal is for. The
  fake scopes its reads by the current user and stamps `create` the way production does, so
  a test that creates a row under another user id gets that row refused rather than
  stored — the same answer production gives, and the one this section lists among the
  paths the fake holds to production's rule.
- The fake is not *stronger* than production. Its detach refuses a task that is not
  there, or that belongs to another user — the same refusal production makes — so a test
  cannot pass on a fake that invents a row the database would not have.
- `startSeries` refuses a row that already carries a series id, inside the transaction.
  A caller that turns a row into a series twice is told so by the database rather than
  by a check that another writer can slip past between the check and the write.
- The writes live in `TaskWriterRepositoryImpl`; `TaskRepositoryImpl` is the port's shape again. A new
  write operation belongs in the writer, not in the repository, and the repository grows
  by one forwarding line.

### The recurrence re-plan

A recurring series is two things at once: the rows and the rule that gives them their
dates. Changing the rule is therefore two writes — the rule on the rows, and the
occurrences the new rule gives — and the second one is not a detail of the first: a series
that carries one rule and the dates of another says two different things about one job.

The re-plan is therefore inside the transaction that wrote the rule:

| Step | Where it runs |
|---|---|
| the members are read | inside the transaction that writes them |
| the rule change is applied and written | inside it |
| the window is planned | inside it, from the members the transaction wrote |
| the occurrences are created, moved and detached | inside it |
| the patches of the rows are enqueued | inside it |

A re-plan that fails takes the rule change with it: the transaction rolls back, and the
series keeps the rule it had. A rule change that is not a re-plan — a rename, a re-tag —
leaves the occurrence dates alone, because the rule the members carried before the write
is compared with the one they carry after it.

`MaterializeRecurringSeriesUseCase` keeps the same guarantee for the callers that do not
come through a series write: it reads the members and writes the plan inside a
transaction of its own, so the plan is made from the series as it stands at the moment of
the write rather than from a snapshot. A caller that already holds the members — the
series write that changed the rule — hands them over, and no read happens at all.

The result is the one the reviewer asked for: two writers that change the rule of the
same series leave one state behind, and that state belongs to the writer that committed
last — its rule *and* its dates. `RecurringSeriesWriteAtomicityTest` pins it against a
real database, in two ways: a second writer that comes in while the first one is writing
must not find a half-written series — the rule it reads is the rule the first writer's
whole write left behind, dates included — and a re-plan that fails must leave the series
as it was.

The concurrency test holds the first writer **inside** its transaction, after the rule
was written and before the re-plan ran — the point where the old design had the window.
The second writer cannot finish while the first one holds the transaction, and the state
the two leave behind belongs to the writer that committed last: its rule *and* its dates.
A window that the transaction does not cover is exactly what the removed `Mutex` used to
paper over, and only against itself — it was an instance-private lock on a `factory`-bound
use case, so two instances raced freely.

What the concurrency test observes is the **execution** of the write transaction, not its
preparation. SQLite takes the write lock when `BEGIN IMMEDIATE` is *executed*, so a driver
that watches only `prepare` reports a writer that has compiled the statement — and a
writer that is descheduled between the preparation and the execution looks exactly like a
writer that is waiting for the lock. The probe therefore wraps the statement and reports
three things: that the execution has begun, that it returned, and that it was refused. A
writer whose execution has begun and has neither returned nor been refused is waiting for
the lock — which is the state the test asserts on, and the difference between "the second
writer was held back" and "the second writer never ran".

Entering the statement is still not the same as waiting for the lock: the writer may be
descheduled between the two. The probe therefore also looks at the **stack of the thread
that entered the statement** and waits until it carries the frame of the bundled driver's
native step — the frame SQLite blocks in while the write lock is held by the other
connection. The test asserts on that frame, so "the second writer is waiting for the lock"
is a claim about the native lock and not about the driver's bookkeeping.

**That observation is the one exception to Issue #3331's "no `delay()`" criterion, and it is
taken deliberately.** Every handshake in these tests is a deterministic gate —
`probe.await()` suspends on a signal the database itself raises. This one cannot be: the
frame exists only *while* the writer is blocked inside `nativeStep`, and the driver raises
nothing from inside it. An event was tried: raising it from `executionEntered` does not
work, because that report is made *before* `step()`, so the frame is not yet in the stack,
and five tests timed out waiting for a signal that could never arrive. The only source that
could raise it is inside the bundled driver, which this repository does not own. What the
poll establishes is an observation of a thread that is already blocked, bounded by
`NATIVE_WINDOW`.

The bound is a real limitation, and the honest statement of it is this: the observation can
expire. The writer reports its execution, and can then be descheduled *before* `step()`
reaches the driver; if a loaded runner keeps it away for longer than the window, the frame is
never seen and the test fails although the guarantee holds. That is a false negative produced
by scheduling, not by a broken boundary — and it is not removable from here, because the only
place that could signal the frame is inside the bundled driver. The window is therefore sized
for the CI runner rather than for a quiet machine, and it is a bound on an observation, not a
sleep that coordinates the writers: a shorter one would report a correct writer as broken, and
a longer one costs nothing when the writer arrives.

That native path is the same on both platforms. The JVM driver
(`core-database/src/jvmMain/.../SqlDriverFactory.jvm.kt`) and the Android driver
(`core-database/src/androidMain/.../SqlDriverFactory.android.kt`) both wrap the *bundled*
driver (`androidx.sqlite.driver.bundled`), so the frame the probe waits for is the frame the
Android build blocks in as well. A JVM test of the lock wait is therefore a test of the
Android lock wait, and the difference between the two platforms is the platform's own
`SQLiteConnection` — the locking itself is the bundled library's.

### The fake's write boundary

The fake has no transaction, so it says the same thing with a lock: the read and the write
of one operation are one critical section, and a second writer waits for it. A write made
*inside* a write is a savepoint — the database joins it to the outer transaction — and the
fake joins it too: a nested write takes no lock of its own, and its failure rolls back to
the state it started from, leaving the write around it valid.

The nesting is recognised by a context element, and a context element is inherited: a
**child coroutine** of a write carries it too. A write made in such a child is not a
savepoint but a second writer that happens to run inside the first one's critical section
— it would take no lock of its own, and its failure would roll back a write it never
joined. The marker therefore carries the job of the coroutine that owns the write, and a
write that comes from another job is **refused** rather than mistaken for a savepoint.

Production does not refuse that write — it joins it. Room hands the connection to the
coroutine that inherited it (`ConnectionPoolImpl.useConnection` finds the inherited
`ConnectionElement` and reuses the connection), and the nested transaction becomes a
savepoint on it (`SAVEPOINT`, `RELEASE SAVEPOINT`, `ROLLBACK TRANSACTION TO SAVEPOINT`).
The fake is stricter on purpose: it refuses a write the caller did not make from the write
it belongs to, so that a second writer cannot slip into a critical section. A fake that
is stricter than production is the safe direction to be wrong in — it refuses a write a
test does not need, where a fake that accepted it would let the second writer through.

Who may nest is decided by the **job hierarchy**, and the rule is exact: a write joins the
write around it when it comes from the coroutine that owns it, or from a coroutine that
owner started itself. The owner is the job of the coroutine that runs the write block, and
a coroutine the owner starts is its child — the job API says that without a guess. The
hook runs in a coroutine of its own for the same reason: a write a test starts in a
**child** of the hook is a coroutine further away from the owner, and it is refused.

Everything else is refused as well, and that is where the rule earns its keep. A
non-cancellable section (`withContext(NonCancellable)`) replaces the job of the coroutine
that enters it: **inside** the section the current job is the **root** `NonCancellable` job,
which has no parent that points at the owner. When the section returns, the original job of
the coroutine is restored, and a write made then is a write of that coroutine again. A
coroutine that detached itself the same way looks exactly the same to the job API inside the
section, and the API does not link a root job to the coroutine that created it. There is no
public way to tell the two apart, so the fake does not try: it **fails closed** and refuses
the write it cannot attribute.

The callback the repository runs inside the write is the one place where a nested write is
expected — production runs that callback in the same transaction. It runs in a coroutine of
its own, one level below the owner (`insideTheWrite`), so that a coroutine the *callback*
starts is one level further away and is refused the way a coroutine further away from the
owner is.

Nothing in production depends on the refusal: the callbacks the repository runs inside the
write (`UpdateTaskSeries.updateTaskOrSeries`, `RepairRecurringSeriesUseCase.adoptIntoSeries`)
do not start coroutines of their own and do not enter a non-cancellable section, so every
nested write production makes is made from the callback itself — the one coroutine the rule
accepts.

A fake that treated the inherited marker as a pass would let a second writer in through
the callback; a fake that treated `NonCancellable` as a pass would let it in through a
detached continuation; and a fake that guessed which detached continuation was the
callback's own would let it in through a child that detaches itself.

The boundary lives in its own file next to the fake repository (`FakeWriteBoundary.kt`),
because it is a thing of its own — what a write is, who may make one, what a failed
write leaves behind — and because the fake repository is already at the size limit the
architecture gate allows.

### The boundary

A write that *decides* something — reads the row, computes what it should become, writes
the result — is atomic when the read happens inside the write. The repository owns that
boundary, and the database's write transaction is what makes it hold:

| Operation | Reads | Writes |
|---|---|---|
| `TaskRepository.updateWith(id, transform)` | the task row | the task row, its links, the series repair, the sync patch |
| `TaskRepository.addTags` / `removeTags` | the task's tag set | the cross-refs, the suppression bookkeeping, the series realignment, the patch |
| `TaskRepository.setTags` | the task's tag set | the same — a replacement rather than a delta |
| `TaskRepository.updateTaskOrSeries(taskId, then, decide)` | the task row and the members of the series it belongs to | the rows the decision names, their tags, the series repair, their patches, and — through `then` — the recurrence re-plan |
| `TaskRepository.adoptIntoSeries(taskId, seriesId, then)` | the row the id names | the row with the series id on it, its patch, and — through `then` — the materialisation of the adopted series |
| `TaskRepository.detachFromSeries(taskId, decide)` | the task and the members of its series | the rows the callback names, their patches |
| `TaskRepository.mergeSeries(seriesId, otherSeriesId, decide)` | the members of both series | the batch the callback names, its patches |
| `MaterializeRecurringSeriesUseCase` | the members of the series | the occurrences it creates, moves and detaches — planned and written in the same transaction |

Room gives the database one write connection, so two write transactions run one after the
other, and a read inside a transaction sees what the writer before it committed. That is
the whole mechanism: no lock object, no registry, no key.

A read inside a transaction has to be a **one-shot suspend query**. A `Flow` query is
observed on its own connection, outside the transaction that writes — so it cannot see
what that transaction has written, and the decision it feeds is made on a state the
transaction has already replaced. The rows a writer needs are therefore read through
one-shot DAO queries (`getTagIdsForUserOnce`, `getBlockingEdgeIdsForUserOnce`,
`getTypedDependenciesForUserOnce`) or through `freshTask`; the `Flow` variants stay
where they belong, on the observing paths.

The callers hand over a *change* rather than a snapshot:

- `UpdateTaskUseCase` — the task detail, the project detail's `MoveTaskToProject`.
- `UpdateTaskSeriesUseCase` — every series write.
- `TaskEntitySlot` — the task detail's tag paths.
- `ProposalDispatch` — the AI proposal's tag plans, and the task row of a `WriteTask` plan.

### The rules a decision may not break

The repository owns the transaction; the caller owns the rule. The rule answers with the
rows to write — and an answer that is not **bound** is a write that reports success and
changed something else. The bound is checked before a row is written, and it is checked in
one place, because two writers answer these questions: the production repository and the
fake the tests run against. A rule checked in one of them and not in the other is a rule
the tests do not hold the production code to.

The rules are structural — which rows may be written, how their membership may change, and
what they may still say about the work. What the rows say about the work is the shared-field
half of the rules (`TaskSeriesInvariants`); a decision that changes a title is a decision
about the work, not about the membership, and both operations refuse it.

| Decision | The bound |
|---|---|
| `updateTaskOrSeries` | the answer names the addressed row; every row it names belongs to the addressed row's series; the addressed row does not change its series — the membership of a series is the repository's to decide |
| `detachFromSeries` | every row it names is the addressed row or a member of its series, and no row is named twice; a row that stands alone already has nothing to leave, so the answer for it is empty; every row the answer writes leaves the series, and every row it writes keeps what it said about the work — the repeat rule goes with the series id and nothing else does |
| `mergeSeries` | the answer is the union of the two series, each row once; every row it writes belongs to the series that keeps its identity; the rows keep what belongs to the occurrence — the date, the time, the completion state; the work of the destination is the work that is kept — every row the answer writes carries the shared fields of the destination's **source row**, the one `TaskSeriesShape.sourceOf` names |

Both columns of that last row are one rule, not two. Which row of the destination says what
the work is cannot be the caller's choice: the write path realigns a batch to
`TaskSeriesShape.sourceOf` regardless of what the decision answered. A validator that let a
divergent destination keep its own rows would therefore approve a decision that the write
immediately contradicts — the merge reports success and the work is renamed to whichever row
is the latest. So a destination that already disagrees with itself is *resolved* to its own
source row rather than rejected, and the validator and the write path name the same row
because they call the same function.

**Which divergences that covers.** Resolution applies to the shared fields that *can*
disagree — the title, the project, the tags, the priority. It does not apply to the repeat
rule: recurrence agreement is what makes the rows one series at all, not a divergence a merge
may repair, so `TaskSeriesKinds.joinRefusal` refuses a destination whose members disagree
about their rule (and refuses mixing a recurring series with a series of picked dates) before
this bound is reached. A reader who takes "resolved, not rejected" to mean every divergence
would expect the newer rule to win; nothing does.

**And the write is told the source, rather than left to find it.** `sourceOf` over the
*merged* batch is not the same question as `sourceOf` over the destination, because a joined
row can carry the latest `updatedAt` — occurrence metadata, not the work. So
`writeSeriesBatch` takes the row whose shared fields the batch must carry, `mergeSeries`
passes the destination source it already chose, and the fake's `writeBatch` takes the same
parameter. The alignment is therefore the merge's own decision applied to the merged rows,
not a second selection that happens to agree most of the time.

The rules live in `TaskSeriesDecisions` (`domain/logic`), next to the two rules they sit
beside: `TaskSeriesShape` (which rows form one series) and `TaskSeriesInvariants` (whether
they say the same thing about the work).

The merge's occurrence rule is compared without a second list of field names: the row is
compared with the row the decision started from, with the work's fields taken from it on
both sides. What is left over is exactly the difference in the fields that belong to the
occurrence, and a merge that moved an occurrence to another date is refused. The shared
fields are compared the other way round — the row's own shared fields against the ones the
decision was allowed to give it — because the occurrence comparison masks them: masking is
what lets the date move be seen, and masking is also what let a merge rename the work
through the same hole.

### Which row the write realigns the series to

The write of `updateTaskOrSeries` has to name the row that says what the work is — the
work source — and align the batch to it. Two writers answer that question, so it is stated
once, in `TaskSeriesShape.workSourceOf` (`domain/logic`), and both of them call it: the
production repository and the fake. A second implementation would let the fake and the
production code drift apart on the one rule a divergence test depends on.

The other two series writes are not this question. A merge names the destination's source
row, chosen from the destination series alone, because the merge keeps the work rather than
changing it. A detach names no source at all: it writes each row with the shared fields
that row already had, and the rule that keeps it honest is
`requireDetachDecision`, which refuses a decision that changes the work of a row it
writes. A detach keeps the work as well, and it keeps it by not touching it. Only
`updateTaskOrSeries` and the generic row update (`updateWith`) write a row that may say
something new about the work, and both of them have to ask which row said it last — the
batch over the whole series, the row update over the series the row belongs to. The row
update asks it through the same rule, and its own decision is recorded in
`docs/decisions/2026-12-05-the-row-update-asks-which-row-the-work-is.md`.

The rule is two-sided, and the second half is the one that was missing:

- a row whose **shared fields changed** in this write is the row that says what the work is
  now — the write realigns the rest of the series to it;
- a write that changed **no shared field** leaves the work as it was, so the source is the
  row that said it *before* the write.

The second half is what an occurrence-only edit needs. Such an edit answers with the
addressed row alone, and it bumps that row's `updatedAt` — `updatedAt` is not a shared
field, so the work did not change, but the row that was edited is now the newest row of the
series. Choosing the source by recency over the batch would therefore let an occurrence-only
edit on a *stale* row make that row the work: the series would be realigned to the stale
row's shared fields, and the canonical title of the series would be overwritten by an edit
that was about a date.

The choice is made over the whole series, not over the batch the decision answered with. The
decision may answer with a subset — that is the normal shape of an occurrence-only edit — and
a subset cannot say which row the work is: a subset source can be a row whose shared fields
lost the race, and realigning the rest of the series to it overwrites the canonical work.

When several rows changed a shared field in the same write, they say different things
about the work, and a series may only say one of them. The canonical order settles it: the
latest `updatedAt` among the changed rows wins, and the smallest id when two share it. That
is a tie-break, not a merger of two intentions — the write that names two conflicting
titles writes the one the canonical order picks, and the series ends up saying one thing.
The rule is deterministic and independent of the order of the lists, which is what the
series needs.

The consequence for a reader of the code: `sourceOf` answers "which row of this collection
is the canonical one", and that is the right question for a merge, whose destination source
is chosen from the destination series alone. It is the wrong question for a write, because a
write makes a row newer without making it the work. `workSourceOf` is the write's question,
and it is the only one the write path asks.

### The lane that runs the concurrency tests

The guarantee this decision makes is not ordinary CRUD correctness. It is that two
independent database connections cannot interleave their read-modify-write operations, and
the tests that hold it are the ones that open two instances of the same on-disk database
and let two writers meet. Those tests are slow — the database is the thing under test —
and the pull request path runs the fast half, where they do not run at all.

So they run in a lane of their own: the `concurrency` job of `ci.yml` runs the four classes
this guarantee needs against the real database on every pull request, and the merge gate
waits for it. "The four classes the guarantee needs" is not the same as "four concurrent
tests": three of them open two instances of one database file and prove that writers do not
interleave, and `TaskRepositoryTagWriteTest` is the regression coverage for the tag rules
that write path changed — it runs one database instance and a sequence of cases. It is in
the lane because the guarantee is about the tag write too, not because it is a second
concurrency test, and a reader who took the lane as four concurrency proofs would be reading
more than it says. The `Slow tests ran` step keeps its own scope — the slow half of the
population that includes it — and the lane is the other half.

The lane names the classes one by one instead of selecting the whole `slow:data` slice: the
slice holds 78 classes, the four that hold this guarantee cost 23 s on the development host
(the compilation included), and a lane nobody waits for is a lane that stops being run.

The lane also says which of the four ran. `failOnNoDiscoveredTests` is not that check: it
looks at the *total* discovery of the selection, so a selection of four classes of which
three exist still discovers tests and the lane stays green while one of the four
guarantees quietly stopped being proved. The lane therefore reads the JUnit reports the run
produced and asks, per class, for at least one **executed** test case —
`scripts/ci/check-concurrency-classes-ran.py`.

That gate borrows *both* halves of the read from the repository's one JUnit reader,
`scripts/src/traceability/junit_xml.py`: `parse_junit_file_strict` for the cases and
`iter_result_files` for the report set, which is the direct `*.xml` children of the results
directory and nothing below them. Both halves matter — a gate that parsed canonically and
searched recursively would be green on a nested report the traceability pipeline never
reads, which is the same "evidence nobody else has" defect one level down. A class that was renamed, moved or deleted
has no case in any report; a class whose every case is `<skipped/>` names itself in the
report and proves nothing, and that is the weaker claim the first version of this step made
when it compared class names alone. A missing report directory, an empty report, a report
belonging to another class and a class with no executed case are all red.

### The fake holds the rules the production code holds

The fake writes rows the production repository writes, so it refuses the rows the
production repository refuses. Two refusals are about the row that is *written* rather than
the row that is stored: the row has to belong to the current user (production's
`assertCanWrite` looks at the row being written, not at the row that is stored), and it is
stamped with the current user on the way in. A decision that hands the fake a row owned by
somebody else would pass here and fail in production — and a fake that holds the
production code to a weaker rule is a fake whose tests prove nothing about production.

The stamping half is the one that is easy to half-do, because *refusing* an anonymous row
and *storing* it are different lines of code. Production accepts an anonymous row and
normalises it to the current user, so a fake that accepted it and kept the caller's
anonymous id would answer `success` and then hide the row from every current-user read.

Every fake write path that stores a caller-supplied row therefore stamps it **and answers
with the stamped row** — two properties, not one, and the second is the one that is easy to
miss. The list is the whole set with no exception left, and it spans both interfaces the fake
implements: `create`, `update`, `updateWith` and `createSeries` of `TaskRepository`,
`writeFixtures` of `SeedTaskWriter`, and `FakeTaskSeriesMutations.detachFromSeries` and
`FakeTaskSeriesWrites.writeBatch` for the series decisions. A path that stamped the row it stored and then returned
the row it was handed answers a different result from the same write production answers, and
a caller reads it as the truth about the task. `FakeRepositoryFidelityTest` pins both
properties on every path the reviews found short of them (`update`, `updateWith`,
`createSeries` and `writeBatch` in one round, `create` in the next), so reopening the hole
fails a test rather than a review.

`writeFixtures` belongs to `SeedTaskWriter`, not to `TaskRepository`, and **this ADR first
called it an exception with no production counterpart — which was wrong.**
`SeedTaskDaoWriter` is the counterpart, and it is strict on three counts the fake did not
hold: it runs the batch inside one `UnitOfWork.write`, so a refused row rolls the whole batch
back rather than leaving the rows before it stored; it refuses a row owned by somebody else
(`assertCanWrite`); and it stamps an accepted one. The fake stored the rows exactly as handed
over, one at a time — a fixture of another profile looked seeded while nothing in the current
profile could read it, and a rejected batch left half a fixture behind. It now stamps, and it
runs the batch inside its own write boundary so a refusal leaves nothing, which is what the
fake has instead of a transaction.

One path cannot *produce* the case that sentence is about, and the difference is a rule
rather than an omission — the path still stamps and still answers with what it wrote. The
detach's decision **may not move the owner**: `requireDetachDecision` compares
the row against the row the database holds with the shared fields masked, so a decision that
answered with an anonymous id where the store holds a user's id is refused outright. The
detach therefore cannot produce the case the other paths are about, and its stamping and its
answer are the same row. Both implementations were changed anyway — `detachFromSeries` used to
call `writeTask(row)` and discard the result, answering from the decision's list; production
and the fake now answer with the rows the write returned — because a value that is equal today
by a rule enforced elsewhere is not a value to take a copy of. `FakeRepositoryFidelityTest`
pins that the detach's answer *is* the stored row; it cannot fail against the older code,
because the older code answered the same row, and saying so is more honest than a test that
claims a falsifiability it does not have.

The rule that names the work source is held the same way: the fake and the production
writer both call `TaskSeriesShape.workSourceOf`, so the fake cannot answer a series write
differently from the real thing. Before that, each of them decided it in its own lines, and
the two copies were the two places a rule about a series could drift.

### The audit of the other task writers

Every other writer of a task row, and whether the lost-update class can reach it.

The lost update needs three things: a **read** of the row, a **decision** based on it, and a
**write** of the whole row from that read. A writer that decides in SQL (`UPDATE … WHERE …`)
has no read to go stale, so it is not in the class at all.

| Writer | Shape | Verdict |
|---|---|---|
| `updateWith` | read-modify-write of one row | **at the boundary** |
| `update` | writes the whole row the caller holds — no read, so no stale decision | **not a read-modify-write**; the caller that reads the row and writes it back is the one that needs `updateWith` |
| `setTags` / `addTags` / `removeTags` | read-modify-write of the tag set | **at the boundary** |
| `updateAll` / `updateTaskOrSeries` | read-modify-write of the members of a series | **at the boundary** for `updateTaskOrSeries`; `updateAll` writes the rows the caller holds — see *merge* below |
| `togglePinned` | reads the row inside the transaction, writes the flipped flag | **at the boundary** (it reads through the DAO inside `UnitOfWork.write`) |
| `softDelete`, `restore`, `complete`, `completeOccurrence`, `reopen`, `moveDueDate` | point `UPDATE` with the guard in SQL | **safe** — nothing is written back from a read |
| `archiveCompletedTasks` (archive) | point `UPDATE` over the completed rows; the before/after diff is read inside the same transaction | **safe** |
| `archiveSeries` (`TaskRepository.archiveSeries`) | reads the members inside the write, archives each one | **at the boundary** — the member set is read inside the transaction that archives it, so a member another writer adds is archived with the rest and a refused member fails the whole archive; the ids that come back are the ids that were written |
| `CompleteRecurringTaskUseCase` | a point `UPDATE` for the closed occurrence, a new row for the next one | **safe** — no existing row is written back from a snapshot; the rule, the anchor and the missed copies are derived from the occurrence the transaction re-read |
| `MaterializeRecurringSeriesUseCase` | reads the members, plans the window and writes it | **at the boundary** — the plan is made inside the transaction that writes it, from the series as it stands at that moment |
| `MaterializeRecurringSeriesUseCase.startSeries` | writes the row that becomes the template | **at the boundary** — the row is read inside the transaction that stamps the series id on it, and a row that already carries a series id is refused |
| `RepairRecurringSeriesUseCase` | adopts a legacy row: a candidate read outside the transaction, then the adopted row written whole | **at the boundary** — the adoption reads the row again inside the transaction that stamps the series id on it (`adoptIntoSeries`), so the row that is adopted is the row the database holds at the moment of the write, not the candidate the pass started from; the materialisation runs in the same transaction |
| `GoogleTaskApplier` | writes the row a remote document carries | **by design** — a remote change is the authority for the row it carries; it is not a local read-modify-write |
| `DetachTaskFromSeriesUseCase` | reads the task and the members **outside** the transaction, writes up to two whole rows | **at the boundary** — `detachFromSeries` reads the task and its members inside the transaction and writes the rows the decision names |
| `MergeTaskSeriesUseCase` | reads two series **outside** the transaction, writes the merged batch whole | **at the boundary** — `mergeSeries` reads both series inside the transaction and writes the batch the decision names |

#### The last one that was open

`archiveSeries` was the remaining gap under #3280, and this decision closes it rather than
recording it. It used to read `getSeries` in the use case and then archive each member with
its own write, so the *member set* was a snapshot taken outside a transaction: a member
another writer added between that read and the loop stayed active although the call returned
success, and a member whose `softDelete` failed was dropped from the returned ids instead of
failing the archive.

Both are the same snapshot class this decision closed for the detach, the merge and the
series write, so it is closed the same way — `TaskRepository.archiveSeries` reads the
members inside the write and archives them there. The archive now reports success only when
no live member is left behind, and the ids it returns are the ids it wrote. The use case
that used to delegate to it is gone: it read the members and archived them one by one
outside any transaction, and a method that only forwards to the repository is not a
decision — it is a second name for one operation. The caller asks the repository.

#### The ones that were not covered, and now are

`DetachTaskFromSeriesUseCase` reads the task and the series members, decides which rows
leave the series, and writes them one by one. The decision needs the *members*, and the
members are a set of rows — a single-row read-modify-write cannot express it, and the
series read-modify-write cannot either: the rows that leave the series carry no series id,
and a series batch refuses to carry two series ids.

`MergeTaskSeriesUseCase` reads two series and writes one batch. The read spans two series,
so it is not a read of one series either.

Both are the same shape of gap: **a repository operation that owns a multi-series read and
writes the rows it decides about.** The rule that decides *which rows leave the series* and
*which story wins* is a domain decision, so it stays in the use case; what the repository
owns is the *boundary*: it reads the rows the decision needs and writes the rows the
decision names, in one transaction, so that a concurrent write to one of those rows is
ordered by the database rather than lost.

The adoption of a legacy row is the third one: it reads a candidate outside the transaction
and writes the adopted row whole, which is a lost update of the row itself. It takes the
same shape — the row is read again inside the transaction that stamps the series id on it,
and the work that follows the adoption (the materialisation of the window) runs in that
same transaction.

The three operations therefore take the decision as a callback:

| Operation | Reads, inside the transaction | The callback | Writes, inside the same transaction |
|---|---|---|---|
| `adoptIntoSeries(taskId, seriesId, then)` | the row the id names | — (the series id is the change) | the row with the series id stamped on it, its patch, and — through `then` — the materialisation of the adopted series |
| `detachFromSeries(taskId, decide)` | the task and the members of its series | `decide(task, members): List<Task>` — which rows leave the series | the rows the callback names, their patches |
| `mergeSeries(seriesId, otherSeriesId, decide)` | the members of both series | `decide(members, others): List<Task>` — which story wins | the batch the callback names, its patches |

A callback that throws takes the whole write with it: the merge refuses to write a batch
that carries two series ids, and a refusal that throws inside the transaction leaves both
series as they were.

## Links

- #3266 (audit), #3279 (per-writer locks), #3280 (the investigation this supersedes),
  #3331 (this change).
- `docs/decisions/2026-12-01-shared-task-write-ownership.md` — the investigation and the
  keyed-lock proposal this decision replaces.
- `docs/decisions/2026-09-27-write-layer-soundness.md` — the deferred version column.
- `docs/decisions/2026-10-05-who-owns-a-row-and-the-patch-that-describes-it.md` — the unit of work.
- `docs/architecture/write-layer.md` — the write-layer model this boundary refines.
- Code: `TaskRepository` (`updateWith`, `addTags`, `removeTags`, `updateTaskOrSeries`,
  `adoptIntoSeries`, `detachFromSeries`, `mergeSeries`, `seriesMembers`), `TaskRepositoryImpl`,
  `TaskWriterRepositoryImpl`, `UpdateTaskUseCase`, `UpdateTaskSeriesUseCase`,
  `MaterializeRecurringSeriesUseCase`,
  `RepairRecurringSeriesUseCase`, `DetachTaskFromSeriesUseCase`, `MergeTaskSeriesUseCase`,
  `TaskEntitySlot`, `ProposalDispatch`, `FakeTaskRepository`, `FakeTaskReads`,
  `FakeTaskWrites`, `FakeTaskSeriesWrites`, `FakeTaskSeriesMutations`,
  `FakeTaskTagWrites`.
- Tests: `TaskRepositoryAtomicWriteTest` — the boundary against a real database;
  `TaskRepositoryMultiRowWriteTest` — the adoption, the detach and the merge against a real
  database: the rollback of a failed adoption, the refusal of a detach and of a merge, and
  the second writer that has to wait for the first one's transaction;
  `TaskRepositoryTagWriteTest` — the tag rules against a real database: the replacement, the
  delta, the AI suppression, the undo, the series realignment;
  `RecurringSeriesWriteAtomicityTest` — two writers that change the rule of one series,
  the rule and the window of a series landing as one write, and a re-plan that fails,
  against a real database; `UpdateTaskUseCaseTest`,
  `TaskEntitySlotTagRaceTest`, `ProposalDispatchTagRaceTest` — the callers that lost their
  locks.
