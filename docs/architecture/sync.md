# Sync

> **Reference, not a procedure.** This describes the current state of sync. It goes
> stale whenever the code changes, so a change to it updates this file in the same commit.
> A document that has to be re-read after every refactor is in the wrong place —
> procedures belong in `.agents/skills/`.
>
> Moved out of the skill `singularity-todo-sync` on 2026-10-15; the reason is recorded in
> `docs/decisions/2026-10-15-reference-skills-become-documents.md`.

## Overview

Offline-first sync using Hybrid Logical Clock (HLC) timestamps + a Room-backed outbox + conflict resolution on merge. Supabase is the backend (PostgREST + Auth).

```
UI/UseCase → SyncableEntity.mutate() → HLC timestamp → SyncOutbox.enqueue()
                                                              ↓
                                    SyncEngine.poll() ←── timer (60s)
                                                              ↓
                                    SyncApi.push() ──→ Supabase PostgREST
                                                              ↓
                                    SyncApi.pull() ←── Supabase PostgREST
                                                              ↓
                                    ConflictResolver.checksumEquals() → applyRemoteWins (LWW) → Room upsert
```

## Hybrid Logical Clock (HLC)

Located: `shared/src/commonMain/.../core/sync/Hlc.kt`, `HlcFactory.kt`.

HLC = physical clock + logical counter. Guarantees causal ordering without synchronized clocks.

```kotlin
interface HlcClock {
    fun tick(millis: Long, nodeId: String): HlcTimestamp
    fun parse(ts: String): HlcTimestamp
    fun now(): HlcTimestamp  // tick with current System.currentTimeMillis()
    fun compare(a: HlcTimestamp, b: HlcTimestamp): HlcComparison
}
```

**HlcFactory** (`HlcFactory.kt`) creates HLC timestamps using `nodeId = deviceId` from `SettingsRepository.userId`. Persists the last HLC via `HlcStore` so it survives restarts.

**Important**: `HlcFactory` is constructed with `runBlocking { settings.userId.first() }` — this is a performance issue. It should be replaced with a lazy `nodeId: String` passed at construction time.

## SyncableEntity contract

Every entity that syncs implements `SyncableEntity`:

```kotlin
interface SyncableEntity<K> {
    val id: K
    val hlc: String?           // serialized HlcTimestamp, null = never synced
    val syncStatus: SyncStatus
    val serverVersion: Long    // monotonic server-side version
    val syncError: String?
    val lastSyncedAt: Long?    // epoch millis
    val deviceId: String?     // originating device

    /** Returns a copy with a new HLC timestamp for the given mutation. */
    fun mutate(counter: Long, deviceId: String): SyncableEntity<K>
}
```

**Adding a new sync entity** requires:

1. Add the 6 sync columns (`hlc`, `syncStatus`, `serverVersion`, `syncError`, `lastSyncedAt`, `deviceId`) — or use `@Embedded SyncColumns` (R6 refactoring).
2. Implement `SyncableEntity` with `mutate()`.
3. Add to `SyncEngine`'s entity list.
4. Add a `SyncOutbox` DAO entry for the entity.
5. Add tests in `SyncProtocolTest` + `ConflictResolverTest`.

## SyncOutbox

Room-backed queue of pending mutations. Located: `core/sync/SyncOutbox.kt`.

```kotlin
class SyncOutbox(
    private val taskOutboxDao: TaskOutboxDao,
    private val noteOutboxDao: NoteOutboxDao,
    ...
) {
    suspend fun enqueue(entity: SyncableEntity<*>, operation: SyncOperation): Unit
    suspend fun dequeue(limit: Int): List<OutboxItem>
    suspend fun markPushed(id: String, serverVersion: Long, hlc: String)
    suspend fun markFailed(id: String, error: String)
}
```

`SyncOperation`: `CREATE`, `UPDATE`, `DELETE`.

## Conflict resolution: per-field LWW against a shadow

There is no `ConflictResolver` class, and adding one is the mistake this section
exists to prevent. Resolution happens in **two halves that cannot both live in a
client**: what to *send* is decided locally, and what to *keep* is decided by the
server.

**Locally — `core/sync/SyncPatchBuilder.kt`.** A patch is a field-level *diff*
against the last state the server is known to hold, not a snapshot:

```kotlin
class SyncPatchBuilder(shadowDao: SyncShadowDao, hlcFactory: HlcFactory, idGenerator: IdGenerator) {
    suspend fun build(entity: SyncableEntity, scope: SyncScope, nowMillis: Long): DeltaPatch
}
```

The base is `sync_shadow` (`core/sync/SyncShadow.kt`), which holds **two** states:
`confirmed_json` (what the server has) and `in_flight_json` (what a queued patch
will bring it to), plus the `in_flight_patch_id` that says which patch owns the
marker. Diffing against the in-flight state is what stops a queued patch's fields
from being re-sent; the marker is what stops a stale response from promoting a
superseded patch's state.

**On the server — `sync_apply_ops`.** One `UPDATE` per table, comparing the
incoming HLC against the stored one *per field*. There is no row-level decision to
make on the client, which is why a client cannot get it wrong: it sends operations
and the server merges them in a single statement where reading a field's clock and
writing its value come from the same row version.

**A patch with no clock is refused before it is sent.** Omitting the key is not
neutral — the server reads an absent `hlc` as a legacy snapshot client, expands
the absent `doc` into zero operations and refuses it as `field_not_writable`.

**For collection properties** (e.g., task tags): the server's allowlist decides
which fields are writable at all; `field_not_writable` is reported back and
**not** written to the ledger, so the client does not advance its shadow past a
value the server never took.

## SyncEngine orchestration

Located: `core/sync/SyncEngine.kt`.

Polls the outbox every 60s, pushes to Supabase, pulls remote changes, resolves conflicts:

```kotlin
class SyncEngine(
    private val outbox: SyncOutbox,
    private val api: SyncApiClient,
    private val hlc: HlcFactory,
    private val settings: SettingsRepository,
) {
    suspend fun syncOnce() {
        pushPending()
        pullRemote()
    }

    private suspend fun pushPending() {
        val items = outbox.dequeue(50)
        for (item in items) {
            val result = api.push(item)
            outbox.markPushed(item.id, result.serverVersion, result.hlc)
        }
    }

    private suspend fun pullRemote() {
        val remote = api.pull(since = lastSyncedAt)
        for (remoteEntity in remote) {
            val local = dao.findById(remoteEntity.id)
            val merged = conflictResolver.resolve(local, remoteEntity)
            dao.upsert(merged)
        }
    }
}
```

## Account-wide profile lifecycle

Profiles do not travel as documents. A profile is the namespace a document cursor belongs
to, so a deleted profile has no active document scope from which another device could
learn that it is gone. Lifecycle therefore has its own protocol:

```
profile mutation -> account lifecycle outbox -> profile_lifecycle_upsert/delete
                                                         |
                 profile metadata + durable tombstone <--+
                                                         |
                 profile_lifecycle_since(account cursor) -> apply locally -> advance cursor
```

`sync_profiles` is the server's authoritative current-state row, keyed by
`(owner_id, id)`. It carries `deleted_at` and `profile_lifecycle_lsn`; a global sequence
supplies the position and a unique index keeps it unique within the account. Repeating a
delete returns the existing tombstone rather than appending another event. Tombstones are
retained indefinitely in this version.

The migration backfills the rows the server already holds. A profile that exists only on one
device is unknown to the server until that device touches it: a rename or update pushes it,
and a delete creates its tombstone row directly, so the removal still reaches the other
devices. Nothing waits for a full re-seed.

Lifecycle mutations take an account-scoped transaction advisory lock, then the
profile-scoped lock; this makes lifecycle LSN order follow commit order within an
account. Document batches take only the profile-scoped lock. This is the delete-versus-
push serialization point: a push that committed first is removed by the later delete;
a push that runs after delete sees `profile_deleted` and writes neither a document nor
a normal event.

On the device, `profile_lifecycle_outbox` stores operation ID, owner, profile, operation
and payload. The local mutation and the intent commit in one transaction. The account
cursor lives in `profile_lifecycle_state`; a successful tombstone is recorded in
`profile_tombstone` before the cursor advances. These tables are account-level, not
profile content: a profile reset must not clear them.

`ProfileLifecycleSync` runs before document push/pull and uses the signed-in account, not
the active profile. A remote tombstone stops its scoped document outbox, copies pending
patches to `sync_dead_letter` with `profile_deleted`, clears only that profile's content,
and selects a valid fallback. If the deleted profile was the last one, the fallback gets a
new ID; the tombstoned ID is never reused. This quarantine preserves rejected work on
a dead-letter shelf; a user-facing recovery surface remains follow-up work in #3550.

The server keeps the row whose `updatedAt` is the newer one and says so in the answer to a
mutation (`stale`). The client applies that answer: a rename the server refused is applied
from the answer, or the two devices disagree with no pull to correct them. A delivery that
failed stays queued with a backoff and does not stop the batch behind it or the account's
document sync; a feed that cannot be read does stop the document cycle, because a stale
profile's patches must not be pushed before its tombstone is known.

The local `profiles` table holds the signed-in account's profiles. Every account's default
profile is literally called `default`, so a row another account left behind is taken over by
the account the feed delivers it to — one row may not decide whether an account syncs.

## The seed composition

Located: `core/sync/SeedPlanner.kt` (the mechanics), `bootstrap/AppSeedComposition.kt`
(the product decision).

The one-time upload of the data a device already held before sign-in is two things, and
they live in two places:

- **the mechanics** — queue every document the device holds, mark the scope seeded only
  after every one of them is queued, per (owner, profile), resumable after a partial
  failure. That is `SeedPlanner`, and it knows about `SeedContributor` and nothing else.
- **the composition** — which features contribute, in which order, and which of them a
  profile is incomplete without. That is `AppSeedComposition`, and it is where the
  feature repositories are named.

The order is tasks, notes, projects, tags, tag groups — the order the receiving device
applies the documents in, so it is kept exactly as it was. All five contributors are
mandatory: a missing one is not a smaller seed but a permanently incomplete profile, so
the composition refuses to be built without it. Time entries are deliberately not seeded
(#177) — the type is appliable and still not uploaded.

The declared type is checked where the documents arrive: a contributor that returns a
document of another type fails the seed before anything is queued, so the mismatched
document never reaches the outbox and the scope is not marked seeded.

## The refresh trigger

Located: `core/refresh/RefreshCoordinator.kt`, `core/refresh/RefreshableContent.kt`.

The pull-to-refresh gesture is a second way into the same sync cycle, preceded by a
bulk-archive step:

```
pull down → RefreshCoordinator.request()
              ├─ 1. archive the completed tasks  (CompletedTaskArchiver → ArchiveRepository)
              └─ 2. syncOnce()                   (the cycle above)
```

**The order is the point.** Archiving writes the archived tasks to the outbox. A push
that ran before the archive step would leave the server holding the un-archived copy,
and the next download would put every task the user had just cleared away back into the
list. Archiving first puts those rows in the outbox, so the same gesture's push carries
them.

**The two steps fail independently.** A refresh that could not reach the server still
archives — the archive is local, and the user asked for it. A refresh whose archive step
failed still synchronises — the sync is what carries everything else the user did. The
outcome carries both verdicts, and the report says which one failed.

**One run at a time.** `RefreshCoordinator` is a singleton. A request that arrives while
a refresh is running joins that run and receives *its* outcome: one archive pass, one
push, whatever the number of screens that asked. This is stricter than
`SyncCoordinator`'s coalescing, which lets a request that arrives mid-cycle queue one
follow-up cycle — there the follow-up carries the periodic sync's own work, and skipping
it would drop a scheduled cycle.

**The run outlives the screen.** The run executes in the coordinator's scope, not in the
ViewModel's: a user who walks away mid-refresh still gets the archive and the sync.

**The report belongs to the screen that asked.** Every screen has its own
`RefreshViewModel`; they all ask the same coordinator. The report is a notice
(`Notification.Toast`), not a dialog — it confirms an action the user just asked for and
must not wait for an answer.

**Known limitation — the calendar.** The calendar screen's only vertical scrollable is
the hour grid, which is scrolled programmatically to the current hour. The gesture is
therefore reachable only at the very top of the grid.

## SyncApiClient (Supabase)

Located: `Modules.kt` as `SupabaseSyncApiClient`.

Uses Supabase PostgREST (not realtime subscriptions — only REST push/pull for now).

```kotlin
interface SyncApiClient {
    suspend fun push(item: OutboxItem): PushResult
    suspend fun pull(since: Long?): List<SyncedEntity>
}

data class PushResult(
    val serverVersion: Long,
    val hlc: String,
    val accepted: Boolean,
)
```

## Sync columns as @Embedded (R6)

Use the `@Embedded SyncColumns` pattern to avoid duplicating 6 fields across 4 entities:

```kotlin
data class SyncColumns(
    @ColumnInfo("server_version") val serverVersion: Long = 0L,
    @ColumnInfo("sync_status") val syncStatus: String = "LOCAL_ONLY",
    @ColumnInfo("sync_error") val syncError: String? = null,
    @ColumnInfo("last_synced_at") val lastSyncedAt: Long? = null,
    @ColumnInfo("device_id") val deviceId: String? = null,
    @ColumnInfo("hlc") val hlc: String? = null,
)

data class TaskEntity(
    @PrimaryKey val id: String,
    ...other fields...,
    @Embedded val sync: SyncColumns = SyncColumns(),
) : SyncableEntity<TaskId> {
    override val hlc: String? get() = sync.hlc
    // ... delegate all SyncableEntity props to sync
}
```

## Testing the sync pipeline

**TwoDeviceHarness** pattern (not yet implemented — create as a skill task):

```kotlin
class TwoDeviceHarness {
    private val engineA = SyncEngine(FakeOutbox(), FakeApiClient(), ConflictResolver(), HlcFactory("device-A"))
    private val engineB = SyncEngine(FakeOutbox(), FakeApiClient(), ConflictResolver(), HlcFactory("device-B"))
    private val sharedApi = FakeSyncApiClient()  // passes items A→B and B→A

    suspend fun simulateCreateThenSync() {
        engineA.create(Task(...))   // enqueue to A's outbox
        engineA.syncOnce()           // push to sharedApi
        engineB.syncOnce()           // pull from sharedApi
        assertEquals(engineA.state, engineB.state)  // eventual consistency
    }
}
```

## Key Files

| File | Purpose |
|---|---|
| `core/sync/Hlc.kt` | HLC timestamp, tick, compare |
| `core/sync/HlcFactory.kt` | Factory creating HLC timestamps per device |
| `core/sync/SyncPatchBuilder.kt` | Field-level diff against the shadow; stamps the HLC |
| `core/sync/SyncShadow.kt` | Confirmed + in-flight state, keyed by (owner, profile, type, id) |
| `core/sync/SyncOutbox.kt` | Room-backed outbox queue |
| `core/sync/SyncEngine.kt` | Orchestration: push → pull; per-(owner, profile) state |
| `core/sync/SeedPlanner.kt` | The one-time upload itself: queue everything, mark the scope last |
| `core/sync/SeedContributor.kt` | The seam: what a feature contributes to the seed |
| `bootstrap/AppSeedComposition.kt` | Which features seed, in which order, and which are mandatory |
| `core/sync/SyncApi.kt` | Transport interface — no method takes an owner id |
| `core/sync/ProfileLifecycleApi.kt` | Account-wide lifecycle transport — upsert, delete, changes since |
| `feature/profile/ProfileLifecycleSync.kt` | Flushes lifecycle intents, applies tombstones and owns account-cycle ordering |
| `feature/profile/ProfileLifecycleJournal.kt` | Durable, account-scoped local lifecycle intent writer |
| `core/sync/SyncRpc.kt` | One-method port the transport is built over |
| `core/sync/SyncWire.kt` | Wire names and the refusals a malformed response gets |
| `core/refresh/RefreshCoordinator.kt` | The one owner of a refresh: archive first, then one sync cycle |
| `core/refresh/RefreshableContent.kt` | The gesture every screen wraps its content in |
| `core/database/Entities.kt` | TaskEntity, NoteEntity, ProjectEntity, TagEntity (with sync columns) |
| `shared/src/jvmTest/.../core/sync/HlcTest.kt` | HLC unit tests |
| `shared/src/jvmTest/.../core/sync/BuildPatchDiffTest.kt` | One-field edit yields one operation; a stale response cannot promote a superseded patch |
| `shared/src/jvmTest/.../core/sync/SyncApiClientTest.kt` | Wire parsing, 64-bit log positions, RPC failure as an AppError |
| `shared/src/jvmTest/.../core/sync/SharedSyncServer.kt` | The shared in-memory server: it merges patches per field, the way the Postgres functions do |
| `shared/src/jvmTest/.../core/sync/SyncProtocolTest.kt` | End-to-end sync protocol tests |
