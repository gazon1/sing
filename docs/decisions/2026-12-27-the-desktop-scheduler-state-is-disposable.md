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
2. **The dependencies agree.** The only JDBC drivers in the repository are
   `org.xerial:sqlite-jdbc` (the desktop *test* fixture) and
   `org.postgresql:postgresql` (the integration suite). No production JVM code path
   opens a JDBC connection, so there is no separate scheduler database to hand over.
3. **The new backend is not a Room entity set.** The scheduler tables
   (`kmp_scheduler_task`, `kmp_work_meta`, `kmp_work_tag`, `kmp_work_quarantine`,
   `kmp_work_schema`, `kmp_work_execution`, `kmp_scheduler_owner`) are created with
   raw SQL *after* the application's database opens, under their own schema-version
   row, and are deliberately **not** part of the application's `@Database` entity
   list. The application's own schema, and its identity hash, do not change.

So the transition is not "old rows become new rows". It is "a schedule that used to
live in a running process now lives in a file".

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
   *improvement*, stated plainly: a wall-clock schedule that was missed while the
   application was closed now runs when the application comes back (the backend's
   own missed-run policy decides how), instead of not running at all. Work that was
   pending is not lost at the cutover — it was never stored anywhere to be lost.

3. **Work that was executing at the cutover.** It died with the process, and there is
   no checkpoint, no attempt counter and no lease to inherit: the legacy scheduler
   had none of those concepts. The new backend does not replay an external side
   effect it did not complete, and this application does not claim exactly-once
   execution for any background job — the guarantee is at-least-once, and the sync
   engine's own idempotency rules are what make that safe.

4. **Rollback / downgrade.** The scheduler tables are not Room entities, so an older
   build opens the same database file, validates the same identity hash and ignores
   the extra tables. **Downgrading the application does not break the application.**
   What it does is leave the scheduler rows behind: the old build has no scheduler
   and cannot act on them, so they are inert rather than lost, and rolling forward
   again finds them again under the backend's own schema version. The accepted
   consequence is written down rather than papered over: after a downgrade the
   pending work does not run on the old build, and a roll-forward may execute a task
   whose trigger has passed — at-least-once, and bounded by the trigger.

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

Point 4 is the one most likely to be re-litigated, because "downgrade is safe" is
usually a claim nobody wants to make. Here it is safe in the only sense that
matters: the application still opens, still reads its own data, and still works. It
is *not* safe in the sense that the pending work runs on the old build — it does
not, because the old build has no scheduler. That is a documented limitation, not a
silent one.

## Consequences

- The desktop cutover moves no data. There is no migration code to write, no
  migration test matrix to maintain, and no second schema to keep in step with the
  application's own.
- The desktop's background work gains durability it never had: a schedule survives a
  restart of the application, and a missed wall-clock boundary runs when the
  application comes back.
- The old guarantee is *not* kept as a fallback. There is no dual scheduler, no
  flag and no compatibility window — the desktop has exactly one scheduler owner.
- A downgrade leaves scheduler rows behind that the old build ignores. They are
  inert, not lost, and a later roll-forward finds them.
- The application's own Room schema and identity hash are untouched by the backend,
  and the application's migrations must remain additive for that to stay true.
- The single-owner lease is a real operational constraint: the desktop's second
  process over the same database cannot own the scheduler. The adapter reports that
  rather than pretending to schedule work it does not own.

## Links

- `docs/decisions/2026-10-06-desktop-background-work-executor.md` — the ADR that
  created the legacy in-process scheduler, and the guarantee it did not make
- `shared/src/jvmMain/kotlin/com/singularity/todo/core/work/KmpWorkManagerBackgroundWorkScheduler.kt`
- `shared/src/jvmMain/kotlin/com/singularity/todo/core/di/PlatformModule.jvm.kt`
- `docs/architecture/background-sync-scheduling.md` — the application's scheduling
  policy and the boundary between sync semantics and background execution policy
- gazon1/kmpworkmanager — `SchedulerSchema` (the scheduler-owned tables and their
  version row) and the `kmpworkmanager-jvm-durable` release
- Issues: #4028 (this audit), #3930 (the backend integration), #4010 (the
  application-owned sync job), #4029 (the deletion of the legacy scheduler)
