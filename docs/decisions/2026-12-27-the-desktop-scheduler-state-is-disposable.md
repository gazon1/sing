---
title: "The desktop scheduler had no state to migrate"
date: 2026-12-27
status: accepted
tags: [work, desktop, sync, database]
---

## Context

The desktop background work scheduler is about to change its storage. Today it is
`JvmBackgroundWorkScheduler` — a `MutableMap<String, Job>` of in-process coroutine
loops, guarded by a lock, plus a set of ids that are running right now. After this
change it is the published Room-backed KMP WorkManager backend
(`com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm-durable`), which keeps the
schedule in tables it creates inside the application's own Room database.

The audit that precedes the cutover (#4028) asks a sharper question than "can we
switch": **is there anything in the old scheduler's storage that the new scheduler
must inherit, and what happens to work that was pending when the switch happened?**

The audit's premise is that the old JVM implementation had a persistence arrangement
of its own. The evidence says otherwise, and the evidence is of three kinds:

1. **The implementation wrote nothing.** The legacy scheduler kept the schedule in
   process memory. There was no `DataSource`, no JDBC connection, no SQLite file and
   no scheduler table anywhere in the desktop code path.
2. **The dependencies agree.** The repository carries two JDBC drivers:
   `org.xerial:sqlite-jdbc` (a desktop *runtime* dependency that predates this work
   by years and that no code reaches — the desktop opens SQLite through the bundled
   native driver, `createSqlDriver()`) and `org.postgresql:postgresql` (the
   integration suite). Neither is a scheduler store, and the published backend this
   change adopts brings no JDBC driver of its own: the POM of
   `kmpworkmanager-jvm-durable:v4.2.1` depends on the WorkManager core, the Room
   durable backend and the Kotlin runtime, and on nothing else. No production JVM
   code path opens a JDBC connection, so there is no separate scheduler database to
   hand over.
3. **The new backend is not a Room entity set.** The scheduler tables
   (`kmp_scheduler_task`, `kmp_work_meta`, `kmp_work_tag`, `kmp_work_quarantine`,
   `kmp_work_schema`, `kmp_work_execution`, `kmp_scheduler_owner`) are created with
   raw SQL *after* the application's database opens, under their own schema-version
   row, and are deliberately **not** part of the application's `@Database` entity
   list. The application's own schema, and its identity hash, do not change.

So the transition is not "old rows become new rows". It is "a schedule that used to
live in a running process now lives in a file".

## The exact release, and the exact schema it writes

The audit is about a *published* release, not about a branch, so the release is named
here with everything a reader needs to check the claim:

| What | Value |
|---|---|
| Release | `gazon1/kmpworkmanager` **v4.2.1** (published 2026-12-26) |
| Commit behind the tag | `f39076a8365212e6f0b8c790d7eb9efdbad73e5f` |
| Coordinate | `com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm-durable:v4.2.1` |
| Declared in | `shared`'s `jvmMain` source set only (`shared/build.gradle.kts`) |
| Scheduler schema version | **4** — `SchedulerSchema.CURRENT_VERSION` |

The backend creates seven tables of its own, under its own version row, and none of
them is a Room entity of the application:

| Table | What it holds |
|---|---|
| `kmp_scheduler_task` | the registrations: `work_id`, `payload_json`, `due_at_ms`, `status`, `claim_owner`, `lease_expires_at_ms`, `version` |
| `kmp_work_meta` | the state of a piece of work: `worker_key`, `payload_version`, `state`, `attempt`, `last_error`, `terminal`, `completed_step_index`, the follow-up and deferred columns |
| `kmp_work_tag` | the tags of a registration |
| `kmp_work_execution` | one row per attempt: `attempt`, `status`, `started_at_ms`, `finished_at_ms`, `message` |
| `kmp_work_quarantine` | the work the engine refuses to run, with the reason |
| `kmp_work_schema` | the schema version row of the scheduler itself |
| `kmp_scheduler_owner` | the single-owner lease: `owner_id`, `lease_expires_at_ms` |

Source: `SchedulerSchema.kt` and `RoomSchedulerEngine.kt` of the release above.

## Idea

Prove the old state is disposable at the supported upgrade boundary and cut over
without a migration — rather than building a migration for state that never existed,
and rather than keeping the old scheduler alive in parallel in the hope that
something is in it.

The tempting middle ground is to keep the legacy scheduler bound behind a flag and
let both schedulers run for a release. That is the *worst* of the three options here:
it gives the desktop two owners of the same jobs (the thing #4029 is about), it makes
the duplicate-trigger question unanswerable, and it buys nothing — there is no state
in the old scheduler to preserve.

## Decision

**Strategy A — no data migration is required.** The legacy JVM scheduler's state is
disposable, because it was never persisted.

1. **Nothing to migrate.** The legacy scheduler's entire durable footprint is empty.
   There is no schema to read, no row to copy and no identity to preserve. The
   cutover moves no data.

2. **Pending work at the cutover.** A legacy pending schedule was a coroutine inside
   a live process; it did not survive the process, and nothing re-armed it after a
   restart. The user-visible consequence of the cutover is therefore an
   *improvement*, stated precisely, because two different things are easy to confuse
   here:

   - **The schedule survives.** The chain is a row in the application's own database,
     so a restart finds it armed and the chain continues where it left off.
   - **The missed run is caught up, not replayed.** The desktop has no operating
     system behind it that could wake the process at the boundary, so nothing runs
     *at* the instant that was missed. The adapter arms one-shot registrations, and
     the backend claims a registration whose due has passed — the claim is
     `due_at_ms <= now` — so the registration that was due is executed *late*, when
     the application is running again, and it is executed **once**: the successor of
     the generation that fired is the next boundary after that moment, so the
     boundaries that were missed in between are not replayed one after another. (The
     library's own missed-run policy governs the periodic triggers it schedules
     itself; this adapter arms none, so it has no part in this.)

   Neither half promises more than that. A closed application runs nothing at all,
   and the catch-up run happens only if the application is started again; what is
   guaranteed is that the schedule is still there to catch up with. Work that was
   pending is not lost at the cutover — it was never stored anywhere to be lost.

3. **Work that was executing at the cutover.** It died with the process, and there is
   no checkpoint, no attempt counter and no lease to inherit: the legacy scheduler
   had none of those concepts. The new backend does not replay an external side
   effect it did not complete, and this application does not claim exactly-once
   execution for any background job — the guarantee is at-least-once, and the sync
   engine's own idempotency rules are what make that safe.

4. **Rollback / downgrade.** The scheduler tables are not Room entities, so a build
   whose Room schema is the one this cutover leaves untouched opens the same database
   file, validates the same identity hash and ignores the extra tables.
   **Downgrading the application does not break the application.** What it does is
   leave the scheduler rows behind: the old build has no scheduler and cannot act on
   them, so they are inert rather than lost, and rolling forward again finds them
   again under the backend's own schema version. The accepted consequence is written
   down rather than papered over: after a downgrade the pending work does not run on
   the old build, and a roll-forward may execute a task whose trigger has passed —
   at-least-once, and bounded by the trigger.

   The scope of that promise is the schema of the application, and it is the schema of
   the application that this cutover does not touch: the exported schemas under
   `core-database/schemas/` are unchanged by it, so the identity hash of the file is
   the one the released build wrote. A build with a *different* Room schema version is
   refused by Room's own identity-hash rule — a rule of Room's that every schema change
   of the application carries, scheduler or not.

5. **The application's migrations must stay additive.** The backend's contract
   prohibits a destructive all-tables Room migration, and so does this application:
   there is no `fallbackToDestructiveMigration` anywhere in it, and its migrations are
   `AutoMigration`s over its own entities. A destructive migration would drop the
   scheduler tables together with the application's data, which is the one way this
   cutover could lose work.

6. **One owner of the database.** The durable backend claims a single-owner lease on
   the database it is given. The desktop runs a second process over the same file (the
   tool server), and that process must be able to start while the application owns
   the scheduler. The adapter therefore treats a refused ownership as "no backend
   yet": it reports the failure and keeps working without a scheduler instead of
   claiming work it does not own.

7. **The ownership is released at shutdown, not left to expire.** The lease is
   released by closing the scheduler, and the close is part of the production
   shutdown: the desktop entry point installs a shutdown hook that closes the
   scheduler on the way out of the process. A lease that were only left to expire
   would keep the database unusable for the lease duration (eight seconds) after
   every restart, and a desktop that restarts inside that window would find a
   database it does not own and schedule nothing while looking healthy. A process
   that is killed outright leaves the lease to expire — the lease is the fence, and
   the fence is what makes the crash recoverable.

8. **An unknown state is not an empty state.** The adapter asks the backend what is
   armed before it changes anything, and a query that *fails* is the answer
   "unknown", not the answer "nothing is armed". A failed query arms nothing,
   cancels nothing and is reported (`background_job.query_failed`); a registration
   that was refused is reported (`background_job.arm_failed`) and the chain it was
   to replace stays armed. A decision made on an unknown state is how two chains
   end up running the same job, so no decision is made on one.

9. **Which chain is current is durable, and it is in the id.** Replacing a schedule
   is two operations — arming the new chain and cancelling the old one — and the
   backend has no transaction that spans them. A process that dies between them
   leaves *both* chains armed, and the process that comes back remembers neither:
   the tag the adapter remembers per process is gone with the process, so the stale
   chain looks current and arms its own successor again. The chains are therefore
   told apart by a **generation**, which is part of the registration's own id —
   `bg-<jobId>@<tag>@<generation>@<parentDue>` — and therefore in the backend's own
   tables. The current chain of a job is the chain with the highest generation among
   its registrations, and a chain that is not the current one may not arm a
   successor, whatever any process remembers about the schedule.

   The id is the only durable primitive the library exposes: its query answers with
   ids and states and carries no payload, no tags and no key-value store, so a
   generation that is not in the id is not durable. The order of the two operations
   is the other half of it: the new chain is armed **first** and the old one is
   cancelled **afterwards**, so a crash in between leaves a stale chain that the next
   start cancels, rather than a job with no schedule at all. A registration that
   carries no generation — an immediate run, or a registration of a build that
   predates the generation — is never a chain and arms nothing; the old state is
   disposable, and this is where that decision is paid off.

10. **The network contract is not part of this cutover, and it is not met.**
    `BackgroundJob.requiresNetwork` is part of the application's own contract, and the
    desktop adapter does not honour it: the published backend has no network capability
    (`NETWORK_CONSTRAINTS` is absent from the capabilities of
    `kmpworkmanager-jvm-durable:v4.2.1`, and a request that asks for it is refused as
    unsupported), and the application has no JVM port that reports whether the machine is
    online. A DNS lookup, an HTTP ping and the presence of a network interface are not
    evidence of connectivity, so none of them is used here. What the desktop does today is
    fail the job when the request cannot be made and retry it — which is not the same as
    refusing to start. The gap is named and carried by #4074, which owns the decision
    about the port that would close it. This decision settles the *storage* of the
    desktop's scheduler; it does not settle the network contract, and it is not evidence
    for it.

## The state-by-state disposition

The audit asks for every category of scheduler state to have an explicit disposition.
The categories are the audit's own list, the left column is the old implementation
(`JvmBackgroundWorkScheduler`, deleted in `596b018`; its ADR is
`2026-10-06-desktop-background-work-executor.md`), and the right column is the
published backend of v4.2.1.

| State category | In the old implementation | In the new backend | Disposition |
|---|---|---|---|
| Pending / enqueued work | A live coroutine in `scheduled: MutableMap<String, Job>` — process memory, gone with the process | A row in `kmp_scheduler_task` (`status = ENQUEUED`) and its state in `kmp_work_meta` | **Nothing to migrate** — there was no durable copy. The new build finds the rows it armed earlier in the same file; it arms new rows when the application asks for a schedule, and it cancels the chains a newer generation replaced |
| Stable work ids | The job id was the map key; a registration had no id of its own | `work_id` = `bg-<jobId>@<tag>@<generation>@<parentDue>`, the primary key of the task row; the generation tells the chains of a job apart, and a successor's id is fixed by the due of the generation that armed it | **No identity to preserve.** The ids are derived, not inherited; a retry keeps the same id and moves `attempt` instead |
| Due times, recurrence anchors, triggers | `delay(interval)` inside the loop; a wall-clock boundary recomputed after each run — nothing stored | `due_at_ms` in the task row, the trigger and the boundary in `payload_json`, the phase in the id | **Nothing to migrate.** The old anchor had no stored origin, so it could not be carried over; the new one keeps the boundary in the row and in the payload, and the successor's boundary is derived from that boundary and the clock — not re-derived from the clock at start-up |
| Attempts, retry metadata, terminal states | None. A throw killed the loop, an outcome was logged and reported; there was no attempt counter, no back-off and no terminal marker | `kmp_work_meta.attempt` / `last_error` / `terminal`, the `kmp_work_execution` rows, and the adapter's `Constraints(maxRetries = 0, backoffDelayMs = 30 s)` — no implicit budget: a failure that no retry can fix ends its registration with the first attempt, and a failure that may pass carries a cap of four attempts of its own (ADR `2027-01-02-a-failure-that-cannot-be-fixed-ends-the-desktop-work-item.md`) | **Nothing to migrate; the semantics are new.** The old scheduler had no retry budget, so no budget can be weakened by the cutover |
| Claimed / running work, lease, owner | `inFlight: MutableSet<String>` — ids in memory, released when the coroutine ended | `kmp_scheduler_task.status` / `claim_owner` / `lease_expires_at_ms`, and `kmp_scheduler_owner` for the database's single owner | **Nothing to migrate.** A run in flight at the cutover died with the process; there is no lease to inherit. A claimed row is recovered by letting its lease expire (fencing), never by replaying a side effect |
| Chain progress / checkpoints | None — a loop had no steps | `kmp_work_meta.completed_step_index`, `current_execution_id`, the deferred columns | **Nothing to migrate.** The desktop's jobs are single-step; the checkpoint machinery belongs to the library's own chains and stays unused here |
| Follow-up / coalescing, replacement | A duplicate `runNow` during a run was **dropped**; a `schedule` of an armed job kept the armed loop; there was no replacement at all | The adapter asks the backend for `ExistingPolicy.KEEP` — for a successor, for a `schedule` and for an immediate run alike. A request that arrives while the work is pending or running is coalesced into it: no follow-up execution is created. The library's *one follow-up* policy (`follow_up_pending`, `follow_up_payload_json`) exists in the schema, but the adapter does not ask for it. A different schedule for the same job replaces the armed chain: the new chain is armed first, the old one is cancelled afterwards | **Strengthened, not migrated.** The old scheduler threw a duplicate request away; the new one satisfies it with the work that is already there. The promise is the port's — `BackgroundWorkScheduler` — and not the backend's policy names: a request that arrives during a run is answered by that run, and `KEEP` is what says so |
| Worker names, payload, version | The catalogue's job id, resolved in memory; no payload and no version | `worker_key` + `payload_json` (`JobSchedulePayload`) + `payload_version`; the worker is resolved through the same `BackgroundJobCatalog` as on Android | **Nothing to migrate; compatibility by construction.** The payload carries its own version, and a worker key the catalogue does not know is quarantined by the backend, not executed |
| Profile / scope identity | The scheduler never knew a profile: the sync job asked the coordinator for the active scope at run time | The same — a registration carries the job id and the schedule, never a profile, an account or a user id | **Cannot be changed by the transition.** There is no persisted scope to retarget: the scope is resolved by `SyncCoordinator` when the job runs, and the payload has no field for one |

Sources: the old implementation is
`shared/src/jvmMain/kotlin/com/singularity/todo/core/work/JvmBackgroundWorkScheduler.kt`
at `596b018^`; the new side is `SchedulerSchema.kt` (the DDL of every table above),
`RoomSchedulerEngine.kt` (ownership, claiming, recovery) and `DurableWorkExecutor.kt`
(attempts and executions) of v4.2.1, together with
`shared/src/jvmMain/kotlin/com/singularity/todo/core/work/KmpWorkManagerBackgroundWorkScheduler.kt`,
`SchedulerPlan.kt` and `JobSchedulePayloadCodec.kt`.

## The upgrade test matrix

The audit asks for a deterministic matrix from the actually released state to the new
one. "Actually released" is the state that matters, and it is a state with *no*
scheduler tables: the last released desktop build wrote nothing. So the matrix is
over the pre-states a real machine can be in when the new build starts.

| # | The database the new build opens | What the new build does | Evidence |
|---|---|---|---|
| 1 | A file written by the last released desktop build: the application's own tables, no `kmp_*` table | The backend creates its seven tables and its schema row (version 4) in the same file. The application's schema and its identity hash do not change, so the application's own migrations are untouched | `KmpWorkManagerBackgroundWorkSchedulerTest.theArmedScheduleSurvivesTheSchedulerThatArmedIt`; `DesktopSchedulerDatabaseCompatibilityTest.theSchedulerTablesDoNotDisturbTheApplicationSchemaOrItsData` — the version and the identity hash of the file are the same after the scheduler wrote its tables, and the application opens the file again and reads its own data; the exported application schemas under `core-database/schemas/` are unchanged by this change, and the released desktop tags (`v0.3.0`, `v0.3.1`, `v0.4.0`) all carry that very schema version |
| 2 | No file at all (a first start) | The same as row 1, from empty | The same test, on a fresh file |
| 3 | A file with scheduler tables but no `kmp_work_schema` row — not reachable from any released build, only from a hand-edited file | The backend **fails closed** (`StorageUnavailableException`): it does not recreate over durable work | The library's own contract (`SchedulerSchema.initialize`), which the adapter reports as `background_job.backend_unavailable` rather than swallowing |
| 4 | A file the new build has written, then the application is downgraded to the old build | A build whose Room schema is unchanged by this cutover opens the same file, validates its own identity hash and ignores the extra tables: the application still opens and still works. The pending work does **not** run on the old build — it has no scheduler | Decision point 4; `DesktopSchedulerDatabaseCompatibilityTest.theSchedulerTablesDoNotDisturbTheApplicationSchemaOrItsData` — the extra tables are not the application's own and the application opens the file and reads its data over them |
| 5 | A file the new build has written, then the application is rolled forward again | The backend finds its schema row at version 4, adopts nothing, and finds the armed chain still there | `KmpWorkManagerBackgroundWorkSchedulerTest.theArmedScheduleSurvivesTheSchedulerThatArmedIt` |
| 6 | The same file, opened by a second process (the desktop runs the tool server beside the GUI) | The second engine is **refused** the ownership lease (`DurableOwnershipException`), reports it, and schedules nothing. The first owner keeps the scheduler | `KmpWorkManagerBackgroundWorkSchedulerTest.aSecondSchedulerOverTheSameDatabaseIsRefusedTheOwnership` |
| 7 | A file carrying the *library's own* legacy table `scheduled_tasks` (the JDBC db-scheduler of the library, task name `kmp-work`) | The library adopts those rows in its own format. Sing never had that table — its old scheduler was in-process — so the adoption path is a no-op here | `SchedulerSchema.migrateFrom` of v4.2.1; the absence of `scheduled_tasks` in the application's own schema exports |
| 8 | A file the new build has written, then the application is closed normally | The scheduler is closed on the way out, the ownership lease is released, and the next start takes the ownership at once instead of waiting for the lease to expire | `KmpWorkManagerBackgroundWorkSchedulerTest.theSchedulerReleasesTheOwnershipOnClose`; `installBackgroundSchedulerShutdownHook` in the desktop entry point |
| 9 | A file the new build has written, then the process is killed outright | The lease is left to expire (eight seconds), the next start is refused the ownership while the lease is valid, and takes it once the lease has expired — the fence is what makes the crash recoverable, and the window is bounded and expected | `KmpWorkManagerBackgroundWorkSchedulerTest.aSecondSchedulerOverTheSameDatabaseIsRefusedTheOwnership`; `KmpWorkManagerBackgroundWorkSchedulerTest.aNewOwnerTakesOverAfterTheOwnerCrashed` |

### What the matrix proves, and what it cannot

The rows are pre-states, and each one is answered by a test that opens a real file with
the real backend over it — not by an assertion about the library's contract. The two
rows that are about the *file* rather than about the scheduler are answered by
`DesktopSchedulerDatabaseCompatibilityTest`, which plants the exported schema of the
application in a file, lets the application open it, lets the scheduler write its tables
into it, and reads the file back: the version of the file, the identity hash Room wrote
in it, the rows of the application, and the tables of the scheduler. The application's own
migration is in the picture as well — a file of an older release is migrated by the
application's own chain, and the scheduler's tables land in the migrated file without
being part of that chain.

The schema the test plants is the schema of the *released* desktop build, and that is a
fact about the tags rather than an assumption: `v0.3.0`, `v0.3.1` and `v0.4.0` all carry
`SCHEMA_VERSION = 61`, which is the version the head declares and the one this cutover
leaves untouched. The file of the last release is therefore the file of that schema, and
the exported schema under `core-database/schemas/` is what Room itself wrote for it.

What no test does is execute a *released* desktop build against such a file. The suite
has no old binary to run, and building one would be a project of its own. The two facts
that stand in for it are the ones above: the exported schemas of the application are
unchanged by this cutover — so the identity hash of the file is the one the released
build wrote — and a build that knows only the application's schema opens a file that
carries the scheduler's tables and reads its own data over them, which is what the test
shows. That a released build's own migrations are unaffected follows from the schemas
being unchanged.

## Rationale

The audit exists to prevent a silent loss of work at an upgrade. A migration would
have been the wrong instrument for that: it would have read a store that holds
nothing, copied nothing, and then claimed a guarantee — "no pending work is lost" —
that was never at risk in the first place. Evidence beats ceremony here, and the
evidence is conclusive: three independent kinds of it (the implementation, the
dependency graph, the new backend's own schema ownership) all say the same thing.

The decision that actually needed making was the other one: what the desktop
guarantees *after* the cutover. A schedule that lives in the application's own
database survives a restart; a schedule that lived in a coroutine did not. The
honest way to present that is as a change in the guarantee — not as a silent
upgrade, and not as a migration of state that never existed.

What the cutover does not buy is an operating system. The schedule survives the
restart; the run that was missed while the application was closed is caught up when
the application runs again — never at the instant it was missed, and never once per
missed boundary.

Point 4 is the one most likely to be re-litigated, because "downgrade is safe" is
usually a claim nobody wants to make. Here it is safe in the only sense that
matters: the application still opens, still reads its own data, and still works. It
is *not* safe in the sense that the pending work runs on the old build — it does
not, because the old build has no scheduler. That is a documented limitation, not a
silent one.

## Consequences

- The desktop cutover moves no data. There is no migration code to write, and no
  second schema to keep in step with the application's own. The test matrix above is
  a matrix of *pre-states*, not of migration steps: it says what the new build does
  with each file it can meet.
- The desktop's background work gains durability it never had: a schedule survives a
  restart of the application, and a boundary that was missed while the application
  was closed is caught up by one late run when the application comes back — not at
  the instant it was missed, and not once per missed boundary.
- The old guarantee is *not* kept as a fallback. There is no dual scheduler, no
  flag and no compatibility window — the desktop has exactly one scheduler owner.
- A downgrade leaves scheduler rows behind that the old build ignores. They are
  inert, not lost, and a later roll-forward finds them.
- The application's own Room schema and identity hash are untouched by the backend,
  and the application's migrations must remain additive for that to stay true.
- The single-owner lease is a real operational constraint: the desktop's second
  process over the same database cannot own the scheduler. The adapter reports that
  rather than pretending to schedule work it does not own.
- The release this decision names — `kmpworkmanager-jvm-durable:v4.2.1`, commit
  `f39076a` — is the contract the desktop is written against. A later release may
  change the scheduler schema version, the ownership lease or the follow-up
  semantics; each of those is a decision that has to be made again, against the
  release that carries it.

## Links

- `docs/decisions/2026-10-06-desktop-background-work-executor.md` — the ADR that
  created the legacy in-process scheduler, and the guarantee it did not make
- `shared/src/jvmMain/kotlin/com/singularity/todo/core/work/KmpWorkManagerBackgroundWorkScheduler.kt`
- `shared/src/jvmMain/kotlin/com/singularity/todo/core/di/PlatformModule.jvm.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/work/KmpWorkManagerBackgroundWorkSchedulerTest.kt`
  — the evidence the matrix above points at: the real backend over the application's
  own database, not a fake
- `docs/architecture/background-sync-scheduling.md` — the application's scheduling
  policy and the boundary between sync semantics and background execution policy
- `docs/decisions/2026-12-28-the-immediate-push-and-the-periodic-sync-are-two-jobs.md`
  — the worker identity of the desktop's sync work: the immediate push and the polling
  are two jobs, so that cancelling one leaves the other alone
- gazon1/kmpworkmanager **v4.2.1** (`f39076a`) — `SchedulerSchema` (the
  scheduler-owned tables and their version row), `RoomSchedulerEngine` (ownership,
  claiming, recovery) and the `kmpworkmanager-jvm-durable` artifact
- Issues: #4028 (this audit), #3930 (the backend integration), #4010 (the
  application-owned sync job), #4029 (the deletion of the legacy scheduler)
