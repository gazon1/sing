# The write-pipeline audit

> Every write path that saves rows for a profile, and what each one does when
> the profile is gone. The audit behind issue #3626.

## The rule

`assertCanWrite` is the guard, and it has two halves:

- the **cross-user** half: a write may not name somebody else's scope. It is
  the half that catches accidents.
- the **stale-scope** half (`assertScopeAlive`): the scope the write lands in
  has to still exist. It is the half that catches a writer that outlived the
  profile it holds the identity of.

Both halves are a fact about the database — the profile row — read **inside the
write's own transaction**. A process-local flag or a lock would not close the
window for the second graph, the second window or the second process: the
delete and the write are two writes to one database, and the database decides
which came first.

The scope of a row is a **scoped user id**: `"{profileId}/{accountId}"`, or the
bare account id for the default profile. The guard reads the profile row that
the scoped id names.

ADR `docs/decisions/2026-12-14-a-writer-may-not-save-into-a-profile-that-is-gone.md`.

## The three verdicts

Every write path carries one of them:

| Verdict | What it means |
|---|---|
| **Guarded** | The write calls the guard inside its own transaction, so it is refused when the scope is gone. |
| **Sanctioned cross-profile** | The write names another scope on purpose, and the registry says so. It still checks that scope is alive. |
| **Safe by its shape** | The write cannot strand anything: it removes a row, it changes a row that is already there, or it writes on behalf of another account on purpose. The reason is written down at the call site. |

## The guarded paths

These call `assertCanWrite` inside their own transaction:

| Path | The scope it writes |
|---|---|
| `TaskRepositoryImpl` | the current scope |
| `TaskWriter` / `SeedTaskDaoWriter` | the current scope |
| `NotesRepositoryImpl` | the current scope |
| `ProjectsRepositoryImpl` | the current scope |
| `TagsRepositoryImpl`, `TagGroupRepositoryImpl` | the current scope |
| `SavedAgendaViewsRepositoryImpl.upsert` | the current scope |
| `ReminderRepositoryImpl.upsert` | the current scope |
| `ProjectRemindersRepositoryImpl` | the current scope |
| `GenericUserScopedRepository` | the current scope |

## The paths that name their own scope

These pass a user id *down* to a scoped DAO query (`WHERE user_id = :userId`),
which is not a cross-user write — the seven such methods are listed in
`CrossUserWriteRegistry`. What applies to them is the stale-scope half, and
each one has an answer:

| Path | What it writes | Verdict |
|---|---|---|
| `TimeTrackingRepositoryImpl.startEntry` | a **new** time entry | Guarded — the scope is checked inside the write's transaction. A new row in a profile that is gone is a row nobody reads and no sync cycle ever pushes. |
| `TimeTrackingRepositoryImpl.createManualEntry` | a **new** time entry | Guarded, for the same reason. |
| `TimeTrackingRepositoryImpl.stopEntry`, `updateNote` | a row that is already there | Safe by its shape — a row that exists in a profile that is gone was already unreachable; changing it strands nothing new, and refusing it would leave an entry open that the user has stopped. |
| `TimeTrackingRepositoryImpl.upsert` | the sync apply path | Safe by its shape — the document's owner comes from the server, and the server is the one that says which scope a document belongs to. |
| `ProposalRepositoryImpl.save` | a **new** proposal and its items | Guarded — the scope is checked inside the write's transaction. |
| `ProposalRepositoryImpl.updatePendingItem`, `claim`, `release`, `refreshStatus`, `retract` | rows that are already there | Safe by its shape — the same argument as the time entries: changing a row that is already stranded strands nothing new. |
| `ReminderRepositoryImpl.delete(id, userId)` | **removes** a row | Safe by its shape — a delete cannot strand a row. A guard here would also break the wipe of a deleted profile, which deletes rows on purpose. |
| `ReminderRepositoryImpl.delete(id)`, `deleteByTask`, `markFired` | the current scope | `markFired` changes a row that is already there (safe by its shape); the deletes remove rows. |
| `SavedAgendaViewsRepositoryImpl.duplicateForProfile` | a row in **another** profile | Sanctioned cross-profile, and the **target** scope is checked inside the write's transaction: a copy in a profile that is gone is the same stranded row the guard refuses everywhere else, reached by a different door. |
| `TaskDaoArchiveRepositoryImpl.archiveCompletedTasks` | the current scope, and the outbox | Guarded — the archive pushes rows to the server, and a profile that is gone has no server-side scope to push them into. |
| `BackupImporter` | **another account**, on purpose | Safe by its shape — restoring a backup on behalf of another account is the whole point of the feature. The layer exception is written down in the importer's own KDoc. |

## The profile repository

A profile is a namespace of the account, and since #3627 the profile's **row**
and the **document** that describes it are one step: the row is written inside
the transaction, and the document is queued in the same one — under the
**account** scope, because a profile belongs to the account and not to one of
the account's profiles.

The stale-scope half does not apply to it, and the reason is that the profile
row *is* the scope: a write that names the profile writes the scope itself,
and a scope that is gone is a scope that is not written. What applies is the
atomicity half — the row and the patch that describes it are committed
together, so a profile that is saved locally and never announced is a profile
the other devices never hear about.

The bootstrap is the one write in it that does not enqueue: the default
profile and the host's seed profiles are per-device rows — the default profile
has a **fixed id** that every device writes, and a seed is the host's own
profile — so neither travels. The arch gate records that exemption with its
reason, in `SyncedWriteEnqueuesTest`.

## The carriers

`shared/src/jvmTest/kotlin/com/singularity/todo/core/repository/StaleWriteIsRefusedTest.kt`
carries the facts the audit has to keep true:

- a stale write is **refused**: no row, and no outbox entry;
- a live profile **still writes**;
- the sanctioned cross-profile path still does what it is sanctioned for — and
  refuses when the *target* profile is gone.

It reads the profile through the real `ProfileRepositoryImpl` over the very
same database the write runs against. The guard and the row have to be facts
about one database: a guard that read a profile from somewhere else would
prove nothing about the transaction that is supposed to hold them together.

The paths it covers, and the two halves of each:

| Path | The scope is gone | The scope is alive |
|---|---|---|
| `TimeTrackingRepositoryImpl.startEntry` | refused — no entry | the entry lands |
| `TimeTrackingRepositoryImpl.createManualEntry` | refused — no entry | the entry lands |
| `ProposalRepositoryImpl.save` | refused — no proposal and no change | the proposal and its change land |
| `SavedAgendaViewsRepositoryImpl.duplicateForProfile` | refused — no row in the target | the copy lands in the target |
| `TaskDaoArchiveRepositoryImpl.archiveCompletedTasks` | refused — no row archived, nothing enqueued | the row is archived and enqueued |

## Links

- Issue #3626, #3555 (the guard itself), PR #3538 (its first landing)
- ADR `docs/decisions/2026-12-14-a-writer-may-not-save-into-a-profile-that-is-gone.md`
- ADR `docs/decisions/2026-12-14-the-delete-counts-the-queue-where-the-delete-happens.md`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/repository/UserScopedWriteExt.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/agenda/data/CrossUserWriteRegistry.kt`
