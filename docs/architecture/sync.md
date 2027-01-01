# Sync

> **Reference, not a procedure.** This describes the current state of sync. It goes
> stale whenever the code changes, so a change to it updates this file in the same commit.
> A document that has to be re-read after every refactor is in the wrong place —
> procedures belong in `.agents/skills/`.
>
> Moved out of the skill `singularity-todo-sync` on 2026-10-15; the reason is recorded in
> `docs/decisions/2026-10-15-reference-skills-become-documents.md`.
>
> The protocol of recovery — when the cursor may move, how a client catches up on a
> document type it gained late, how the profile snapshot and the event feed are
> reconciled, and how the server makes the snapshot boundary a real commit watermark —
> is specified in
> [`specs/017-sync-recovery-and-consistent-snapshots/spec.md`](../../specs/017-sync-recovery-and-consistent-snapshots/spec.md).
> That specification is the source of truth for those rules; this file describes the
> current state of the code.

## Overview

The [reliable synchronization specification](../../specs/017-reliable-calendar-sync/spec.md) explains the guarantees in user terms; this reference describes their current implementation.

This file describes sync as it is today. The reusable boundary it is
moving towards — two modules, a contract and an engine — is written down in
`docs/architecture/sync-module-boundary.md` (ADR
`2026-12-18-the-sync-core-is-two-modules.md`); nothing in the code has moved
yet.

The reusable core itself is NOT code of this repository: it is consumed as a
published artifact (`com.github.gazon1.sync-engine`, through JitPack). The
coordinates, the pinned version and the procedure that moves the version are
in [The published Sync Engine](#the-published-sync-engine) below.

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

The two `SyncApi` calls go over one of two wires — JSON to PostgREST, or
Protobuf to the binary ingress, which then calls the same Postgres functions.
The wire is picked per request; see "The two transports" below.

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

**A client writes only the fields it knows.** The diff is taken against the
server's row, and the server's row can carry a field this build's model has never
heard of — a newer client wrote it. The symmetric diff would read that as a
removal and say so with an `unset`, and the server would take it: its allowlist
is the *newest* client's contract, so the field is writable there, and the value
would be deleted by a client that never intended to touch it. So the operations of
a patch are restricted to the fields this client knows and may write
(`SyncContract.SERVER_FIELDS`): a field the contract does not name is not unset,
and a known field the user cleared still is. Absence is not a deletion — only an
explicit removal of a known field is. ADR
`2026-12-18-a-client-writes-only-the-fields-it-knows`.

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

## The two transports: JSON and Protobuf

The sync protocol speaks **two wires** and **one application path**. The JSON
wire is the one the app has always spoken (PostgREST, JSON in and JSON out);
the Protobuf wire is the one the binary ingress speaks (bytes in and bytes
out). Both reach the same SQL functions, so the merge, the idempotency cache,
the validation and the row-level policies are the server's - once.

The claim is the important part: the second wire is a second **wire**, not a
second **implementation**. A second implementation would be a second merge, and
two merges drift.

### The pieces

| Piece | Where | What it is |
|---|---|---|
| The contract | `proto/sync/v1/sync.proto`, module `:sync-proto` | The schema (one version, `sync.v1`), the Kotlin the Wire generator writes from it, and the mapping between the contract's value type and JSON. |
| The shared arguments | `shared/src/commonMain/.../core/sync/SyncRpcPayload.kt` | The builders and readers of the RPC arguments. BOTH transports use them, so the server reads one request shape. |
| The client | `shared/src/commonMain/.../core/sync/binary/ProtobufSyncApiClient.kt` | `SyncApiClient` over the Protobuf wire. Same protocol model, same refusals, same `toAppError()` as the JSON client. |
| The ingress | module `:sync-ingress` | A small Ktor service that decodes the contract's bytes, calls the SAME Postgres functions, and answers with the contract's bytes. |
| The proof | module `:integration-tests` | The PostgreSQL suite: the same patch over both wires, against a real database. |

### The rules the second wire lives by

- **One set of arguments.** The Protobuf request is decoded into the protocol's
  own model (`BatchPushRequest`) and turned into JSON by the SAME builder the
  JSON transport uses. The database receives byte-identical arguments on both
  wires - that is what makes the merge, the idempotency cache and the policies
  see what they have always seen.
- **The caller's own credentials.** The ingress forwards the `Authorization`
  header **verbatim** to PostgREST, together with the anon key. There is no
  service-role key anywhere in it: `auth.uid()` stays the caller, the grants
  stay the caller's, and the row-level policies keep their meaning. No ingress
  API takes an owner id - a user id is a claim, and a claim is something the
  caller can write.
- **A refusal is an answer.** A refused batch is carried in the Protobuf answer
  and turned into the very same `AppError` the JSON client throws. The queued
  work stays queued on both wires.
- **Nothing is logged.** The ingress logs no payload, no header and no token.
  The transport counts operations (`transport/operation/outcome`) and nothing
  else.
- **Every answer is a code.** The ingress answers with codes from one closed
  list - `sync.unauthorized`, `sync.body_too_large`,
  `sync.unreadable_request`, `sync.unknown_document_type`,
  `sync.malformed_operation`, `sync.patch_without_clock`,
  `sync.malformed_value`, `sync.malformed_answer`, `sync.backend_refused`,
  `sync.backend_failed`, `sync.refused` - and with nothing else. The text of
  an exception stays in the ingress: it says whatever the failure happened to
  say - a document type, a field name, a patch id - and a code the ingress
  does not know is answered with the generic one, so a new refusal cannot
  start describing the inside of the server.
- **The door is bounded.** The ingress reads at most 4 MiB of a request body:
  a bigger one is answered with 413, is never decoded, and never reaches the
  database. Its upstream has finite timeouts, so a database that goes quiet
  ends the call instead of holding the request, its threads and the client's
  connection for as long as it likes. See ADR
  `2026-12-19-the-ingress-bounds-the-request-and-the-upstream.md`.
- **The wire is chosen per request.** The app asks, before every sync call,
  whether the current project has a binary ingress. It has one: the ingress
  address sits beside the project URL and the anon key in the project's own
  configuration. An address means Protobuf; no address means JSON, exactly as
  before. Nothing else in the app knows which wire was used.
- **The address may carry the token only over HTTPS.** The binary wire sends
  the caller's own bearer token to the ingress, so an address that speaks
  plain HTTP to somebody else's host would hand the user's session to whoever
  is on the wire. HTTPS is therefore required, and plain HTTP is allowed only
  on a loopback address - the one case where the request cannot leave the
  machine. The rule is enforced where the address is stored AND immediately
  before the request goes out, so an address stored by an older build cannot
  start carrying tokens now. An address that fails it is refused; it does not
  fall back to the JSON wire, because a silent downgrade would hide a broken
  configuration behind a wire that happens to work.
  The address is a BASE address - the path of an operation is appended to it -
  so an address that carries a query or a fragment is refused too: the path
  would be swallowed by the query, and every request would go to a URL that
  is not an endpoint. A path prefix is allowed.
- **The address is the rollback.** There is no second switch next to it:
  clearing the ingress address puts the project back on JSON immediately. See
  ADR `2026-12-18-the-app-syncs-over-the-binary-wire.md`.
- **The device registry stays on JSON.** It is a registry API with its own
  contract, and the ingress proxies the document contract only.
- **The server is not touched.** The ingress calls the same Postgres
  functions with the same arguments as the JSON transport. The merge, the
  idempotency cache and the policies stay in the database, once.

### What is left to do

The end state of this feature is ONE wire: the JSON client is deleted and the
app speaks Protobuf only. That step is not taken yet, and the reason is not
caution but arithmetic - the binary ingress is not deployed anywhere yet, so
deleting the JSON client would leave every user without sync.

Instead of a checklist, the removal has a gate: `scripts/check-sync-json-removal.py`
reads `config/sync-rollout-state.json` and fails the build if the JSON sync
client is gone while the Protobuf traffic share is below 0.99, the Protobuf
failure rate is above 0.01, or the support window for the old clients has not
ended. A missing number is a failed number. The gate runs in CI and in the
local check suite, so the removal happens when the numbers say so, and not
when somebody remembers.

The transport metrics (`SyncTransportMetrics`) record which wire was used and
how it ended, so those numbers can be collected at all. #3764 owns the usage
metrics and the support window; the gate above only holds the removal until
they are measured.

### How it is proven

- `:sync-ingress`'s `SyncTransportContractTest` is transport-NEUTRAL: it drives
  the same scenario through the JSON client and through the Protobuf client (the
  latter through the real ingress codec) and compares both the answers and the
  arguments that reached the database.
- `:integration-tests`'s `PostgresSyncTransportIntegrationTest` is the same claim
  against a real PostgreSQL with this repository's sync schema applied: the same
  document, the same event, the same cursor, ONE idempotency cache across the
  wires, and the same owner isolation. The suite needs a DSN
  (`-Psync.postgres.dsn=...`) and is NOT wired into `check`: it fails without a
  database rather than skipping, because a silent green is the one thing it
  must not be.

See ADR `2026-12-18-the-sync-protobuf-contract-speaks-documents-as-values.md`,
ADR `2026-12-18-the-binary-sync-ingress-is-a-kotlin-service.md` and ADR
`2026-12-18-the-protobuf-transport-is-a-second-wire.md`.

## Capabilities-aware sync and the device registry

The protocol grows document types over time, and devices of one account update
independently. `DocType.Profile` is the first type added after release, so
compatibility is expressed as an explicit capability set rather than a single
protocol version:

- `SyncContract.LEGACY_CAPABILITIES` is the six pre-profile types; it is written
  explicitly and is **not** `DocType.entries`. `CURRENT_CAPABILITIES` adds
  `Profile`. `wireCapabilityKeys()` serialises them as a sorted JSON array.
- `SupabaseSyncApiClient.getEventsSincePage()` sends `p_capabilities` and reads
  `{events, nextLsn, hasMore}`. Old clients keep calling `sync_events_since`
  without the parameter and get the old array response filtered to legacy types;
  that legacy call also records an account-level observation in
  `sync_legacy_clients`.
- The server window is the first `limit` events regardless of type. Events this
  client does not support advance `nextLsn` instead of pinning the cursor, and
  `hasMore` says whether any window remains. A supported event that stalls the
  pull still holds the cursor before it.
- Corrupt documents are recorded diagnostically in the inbound shelf. The
  write and trim are atomic and redelivery increments the count of the original
  row. Both Corrupt and Unsupported stop the pull before the event, even after
  successful diagnostic storage. Subsequent events and the successful-sync mark
  wait until the blocking event can be applied (#3793).
- Because a legacy client's cursor can pass profile events it never received,
  the new client fetches `sync_profile_snapshot()` once per process before the
  feed. The owner-scoped snapshot includes live profile documents and tombstones,
  is applied idempotently through the profile pull handler, and a failure leaves
  the cursor unchanged for the next retry. This is profile recovery, not an
  acknowledgement protocol. The snapshot also states the `boundaryLsn` it was
  taken at (the account's newest event when it was read); the profile events at
  or below that boundary are superseded by the snapshot and are not applied on
  top of it. A server that states no boundary supersedes nothing.
- The boundary is a **commit watermark**, and the server has to make that true:
  `sync_events.lsn` comes from a sequence, and a sequence orders calls, not
  commits. `sync_batch_apply()` and `sync_profile_snapshot()` therefore take
  the same transaction advisory lock, keyed by the account
  (`sync_owner_lock_key()`), before they touch anything. The snapshot then
  either waits for a write in flight — and sees it — or the write waits for the
  snapshot, and its event lands above the boundary. Either way no event is
  skipped as "covered by the snapshot" while the snapshot does not carry it.
  The lock is per account, so two accounts never wait for each other. See ADR
  `2026-12-18-the-owner-lock-serializes-sync-writes-and-the-profile-snapshot.md`.
- All six profile-scoped remote document upserts check the document's target
  profile inside the repository's write transaction. Time-entry upsert
  failures propagate to the pull handler, so the cursor cannot advance over a
  refused document.
- Account erase deletes `sync_state` by owner, alongside outbox, shadow and
  shelf metadata. Claiming a local account deletes the previous owner's
  state and preserves the authenticated account's existing cursor and
  settings. Profile deletion and account-wide erase atomicity have their own
  remaining work (#3713 and #3743).
- `sync_devices` is the account's device registry, keyed by
  `(owner_id, device_id)`. Its RPCs derive `owner_id` from `auth.uid()`:
  `sync_register_device` upserts the installation's name, platform, app version,
  protocol version, capabilities and `last_seen_at`; `sync_list_devices` returns
  server-computed `active`/`needsUpdate`/`missingCapabilities` plus the separate
  aggregate `legacyObservation`; `sync_delete_device` removes only the caller's
  device entry and never touches documents, sync history, local data, sign-in
  state or authorization sessions (session revocation is a separate mechanism).
  Another installation's registration or capabilities handshake never clears the
  account-level legacy observation; it expires only by the freshness window.
- The installation UUID comes from `DeviceIdProvider.getOrInitStableDeviceId()`
  (the persisted `sync_device_id` in `DataStoreSessionStore`); the HLC node id
  still adds a per-process suffix. `DeviceRegistrationService` runs inside
  `SyncEngine.syncOnce()`, throttled to five minutes, and a registry failure is
  reported without stopping push/pull.
- Freshness is the single 30-day window in `SyncContract.DEVICE_ACTIVE_WINDOW_DAYS`
  and the matching SQL `sync_device_active_window()`. The UI shows activity and
  compatibility separately in the Sync settings tab's Devices section.

See ADR `2026-12-17-capabilities-device-registry-and-legacy-clients`.

## The protocol version the server enforces

The client sends a `protocolVersion` on every patch, and the server reads it
before it applies anything: `sync_protocol_policy()` states the versions the
server accepts (`minProtocolVersion`..`maxProtocolVersion`) and the version it
emits (`currentProtocolVersion`).

- The gate runs over the **whole batch** before any of it is applied. A batch
  holding one incompatible patch is refused as a whole — the supported patches in
  it are not applied either, so a cycle cannot be half-applied.
- The version a patch speaks has **three states**, not two. A patch that says
  nothing about its version is a legacy patch and gets the oldest accepted
  version. A patch that says a whole number is checked against the accepted
  range. A patch that says something the server cannot read — `"abc"`, `-1`,
  `1.5`, `null`, `true`, `{}` — is refused: it is a request the server cannot
  understand, not an old client. A version that does not fit an integer is
  refused too, and it never makes the server raise.
- The refusal is machine-readable: `rejected`, `error`
  (`unsupported_protocol_version`), the version the batch spoke, the accepted
  range, and `updateRequired`. A version the server could not read is left out
  of the refusal rather than guessed at. The client turns the refusal into the
  app-level failure `sync.protocol_unsupported`, which is not a transient one.
- The client's queued work **stays queued** when the batch is refused. The edit
  is the user's, the fix is a newer build rather than another attempt, and
  deleting or dead-lettering the row would lose it or bury it.
- A patch id that was **already applied** is answered from the idempotency table
  and mutates nothing, so its version does not gate the batch: a client retrying
  an old patch after the policy moved on gets its original answer.
- The events the server emits carry the server's own protocol version. There is
  one version, not two: `EVENT_SCHEMA_VERSION`, a second constant for the same
  number, was never used and is gone.

The device registry is **not** the gate: it is compatibility information for the
settings screen, and a device that never registered can still push.

See ADR `2026-12-18-the-server-enforces-the-protocol-version.md`.

## The cursor holds at an event this build cannot read

The cursor decides whether an event is ever seen again, so it has to be right
about *who else could send it*. An event written by a newer client — a protocol
version this build does not speak, or a payload it cannot decode — will not be
sent again by anybody: the client that wrote it believes it succeeded. The
server keeps the event, so the only party that can still apply it is a build
that can read it.

So the cursor **holds** there:

| Outcome | Meaning | Cursor |
|---|---|---|
| `Applied` | the row was written | advances |
| `Skipped` | unusable, but the sender repairs and re-pushes it | advances |
| `Failed` | a transient write failure — a retry may help | holds |
| `Unsupported` | this build cannot read the protocol or type | holds |
| `Corrupt` | absent or malformed document, recorded on the diagnostic shelf | holds |

An `Unsupported` or `Corrupt` event stops the pull: the events after it are newer than it,
and applying them over a hole would leave a state no ordering of the feed could
explain. The pull fails with the code `sync.unsupported_event` — a standing
condition about the server (this app is too old; an app update ends it), as
against `sync.pull_stalled`, which is a per-event failure that may clear on its
own. The next pull is offered the same event again, and a build that can read
it applies it then.

The server's capability filter is unaffected: rows the server filtered out for
this client still advance `nextLsn`, so a client that never receives a type it
does not know is not pinned by them.

## Catch-up for a type the client gained late

The server filters the feed by capability, so a client that did not know a type
never received that type's events, and its cursor moved past them. How it
catches up depends on the type, and the answer is declared per type in
`SyncContract.CATCH_UP` — in code, because a rule that lives only in a document
is a rule the next document type ships without:

| Type | Catch-up |
|---|---|
| `task`, `note`, `project`, `tag`, `tag_group`, `time_entry` | `AlwaysReceived` — they existed before capabilities, so every build that understands them has received their events from the beginning |
| `profile` | `ServerSnapshot` — the account's profile documents, with tombstones |

It is a table and not a framework: there is one snapshot shape today, and a
second type that needs a snapshot of its own is what would make a shared
mechanism worth building. A type added from now on brings its own recovery.

See ADR `2026-12-18-the-pull-cursor-holds-at-an-event-this-build-cannot-read`.

## The server refuses to resurrect a deleted profile

A profile's deletion travels as a document in the **account scope** (ADR
`2026-12-16-the-profile-deletion-travels-as-a-document-at-account-scope`), so the
tombstone is the profile's own row in `sync_profiles` with `deleted_at` set, and a
device working in another profile still learns about it.

Recording the tombstone is not the same as honouring it. `sync_batch_apply` reads the
tombstone **before it applies anything**: the profile a patch is about is the patch's
entity for a `profile` patch and the patch's scope for every other type, and the row
`(owner_id, id = that profile, profile_id = '')` is read from `sync_profiles`.

- A patch that targets a deleted profile is **refused**: `ok: false`,
  `conflict: true`, `error: 'profile_deleted'`, counted in `failed`. The refusal is
  per patch, so one dead namespace does not hold up the patches for the namespaces
  that are alive.
- A patch whose every operation is a **real deletion** is still let through: the
  rows of a deleted profile are cleaned up by their own deletions, and refusing
  those would leave content under a namespace nobody can reach. A real deletion
  names the field `deletedAt`, **sets a value**, and the value is **a date the
  server can read**: the server turns the operation's value into the row's typed
  `deleted_at`, and `sync_to_millis` returns NULL for a value it cannot read — an
  operation with no value at all, an empty string, a string that is not a date. Such
  an operation deletes nothing: an operation with no value writes an empty tombstone
  over the one the server holds, and a value that is not a date leaves a row with no
  tombstone at all — a **live row in a dead namespace**, which is the resurrection
  itself. A patch with no operations at all is not a cleanup either — it deletes
  nothing. The value is read with `sync_to_millis`, the same function that fills the
  column, so one parser of a timestamp answers for both.
- On the client `profile_deleted` is a **terminal error** — it is in
  `SyncProtocol.TERMINAL_ERRORS`, so `PatchResult.isRetriable` is false for it.
  `PushPhase` reads the code before the retriable branch and moves the patch to the
  dead-letter store, filed as a **terminal rejection** under the `reject:` key — a
  plain-keyed shelf row is returnable, and a returned patch would be refused again for
  as long as the profile stays gone. The move is **ordered**: the dead-letter row is
  written first, then the in-flight shadow is released under the **row's** scope, and
  only then is the outbox row deleted. The three stores are moved in **one
  transaction**, so the change is never in neither of them; the order is what a reader
  of a failure reasons about, and it keeps the move safe where the stores are not one
  transaction — nothing is given up before the patch is in a durable place. A shelf
  write that fails leaves the queue row and the in-flight marker untouched, and the
  next cycle shelves the patch again (the shelf's insert is keyed by the patch id, so
  the repeat lands on the same row rather than a second one).
  A patch may therefore be on both sides for a while — the queue and the shelf hold
  it at the same time. That duplication is acceptable: it is the price of not
  throwing the work away, and the next cycle settles it. What is not acceptable is
  the patch being lost, or one patch id holding two rows on the shelf — the shelf's
  key is the patch id, so a patch has exactly one row there.
  The work is visible to a human and is never offered to the server again.
  The shelf keeps what a recovery surface will need: the patch id, the owner, the
  reason the server refused, and the payload — the patch itself, with the profile it
  belongs to. No replay is implemented here; putting a shelved patch back is
  follow-up work (#3550).
- The shelved patch keeps the profile it was queued under. The shelf row carries the
  profile of the outbox row it was shelved from in its own `profile_id` column, so the
  shelf never holds a patch that has lost the profile it belongs to — even when the
  payload itself says nothing about its scope, as a patch queued before the scope was
  a field of the patch does. The payload is the patch as it was queued.

**The account's writes are serialized.** `sync_batch_apply` takes the owner advisory
lock that `sync_profile_snapshot` takes, and holds it until its transaction ends.
The refusal needs it: the tombstone read is an answer about the account's state,
and an answer taken while another write of that account is still running is not an
answer about the account. With the lock, a deletion of a profile and a write into
its namespace are ordered against each other, and the snapshot's `boundaryLsn` stays
a commit watermark. The lock is taken after the authentication and the format
checks, which are about the request, and before the tombstone read, the idempotency
read and the first write, which are about the account. It was given to the function
by ADR `2026-12-18-the-owner-lock-serializes-sync-writes-and-the-profile-snapshot`
and dropped again when the compatibility migration re-created the function; the
tombstone migration restores it.

The guarantee is server-side on purpose: a rule that depended on every device having
already learned about the deletion would not be a guarantee at all.

**The snapshot tells the truth about the tombstone.** The tombstone of a profile is
the server's own column, `sync_profiles.deleted_at`. The document's own `deletedAt`
is the client's statement about it, and the two can disagree — the document is
merged per field, so a client that wrote an empty `deletedAt`, or one that is not a
date at all, leaves the document saying something the column does not say. The
snapshot answers from the column: when `deleted_at` is set, the snapshot says so, in
the server's own rendering of the instant, whatever the document says. That
rendering is a **UTC ISO-8601 instant** (`YYYY-MM-DDTHH:MM:SS.mmmZ`), and it is
the contract: the snapshot does not echo the string the document happened to carry.
The client reads `deletedAt` as an instant and asks only whether it is there, so
the rendering is a representation and not a value — and the client must not come to
depend on the shape of it. A live profile is unchanged — the snapshot adds nothing to
it. Without this, a document that hid the tombstone made the snapshot hand the
client a deleted profile as a live one, and the client writes such a profile back.

See ADR `2026-12-21-the-server-refuses-to-resurrect-a-deleted-profile`.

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

**Server-side SQL tests.** The client cannot check the server's half of the
protocol, so it is checked against a real PostgreSQL:

- `infra/supabase/tests/2026-12-18-sync-cursor-hold-replay-regression.sql` —
  the server delivers an event the client cannot read (it does not filter by
  protocol version), and the client's refusal consumes nothing: the next pull
  from the same cursor is offered the same event again, and the row stays in
  `sync_events`.
- `infra/supabase/tests/2026-12-18-sync-profile-snapshot-boundary-regression.sql`
  — the profile snapshot names the boundary it was taken at (`boundaryLsn`),
  carries the tombstones, and the capability filter removes nothing from the
  server. It also reproduces the race the boundary has to survive: a write that
  took a smaller LSN and is still in flight, a snapshot read between two
  commits, and the write that waits for the snapshot instead. The concurrency
  is real — independent connections and transactions through `dblink` — so the
  test fails without the lock.
- `infra/supabase/tests/2026-12-21-profile-tombstone-refusal-regression.sql` —
  the refusal itself, the cleanup rule (a cleanup is a `set` of `deletedAt` that
  carries a date the server can read — an empty or an unreadable value is refused
  and writes no row), the snapshot's own tombstone (a document that hides it does not
  hide it), the owner lock and the ACL. It applies
  the whole chain of the sync migrations — the compatibility migration included,
  because the lock is proved against the chain as it stands — and it asserts the
  state of the tables, not only the counters of the answer. Its concurrency
  scenarios are real: independent connections and transactions through `dblink`,
  and the waiting is read out of `pg_locks` and `pg_stat_activity` rather than
  inferred from a delay. Without the lock the second write of an account answers
  at once, and the file fails there.

The cursor-hold test runs in one transaction and rolls it back; the boundary
test applies the migrations committed (other connections must see the schema)
and cleans up its own accounts. The commands are in
`docs/architecture/local-stack.md`.

## The published Sync Engine

> The Sync Engine is not code of this repository. It is a separately maintained and
> published Kotlin Multiplatform library — [gazon1/sync-engine](https://github.com/gazon1/sync-engine)
> — that this application consumes as an ordinary Gradle dependency, the way it
> consumes any other library. There is no copy of it here, no composite build that
> builds it from a checkout, and no module of this repository that shadows its names.
>
> Issue #4004 introduced the dependency. Issues #3750 and #4019 are its first
> consumers inside the application.

### What is consumed, and from where

Two artifacts are published, and they are published as a pair:

| Coordinate | Holds | Consumed by |
|---|---|---|
| `com.github.gazon1.sync-engine:sync-contract` | the vocabulary and the ports | `:core-database` |
| `com.github.gazon1.sync-engine:sync-engine` | the orchestration | `:shared` |

They are distributed through [JitPack](https://jitpack.io/), which builds the
library's Git tags on demand. The repository that publishes them is added to
the build in the narrow form — `exclusiveContent` for the one group — so that
the build cannot resolve an artifact from an arbitrary GitHub repository:

```kotlin
// settings.gradle.kts
exclusiveContent {
    forRepository {
        maven {
            name = "JitPack"
            url = uri("https://jitpack.io")
        }
    }
    filter {
        includeGroup("com.github.gazon1.sync-engine")
    }
}
```

The dependency direction is the one the sync-core ADR asks for:

```text
:shared ───────────────> :sync-engine ──> :sync-contract
   │
   └──> :core-database ────────────────> :sync-contract
```

`:core-database` implements the contract's storage ports, so it declares the
CONTRACT with `api` — the contract's types are part of its public API, and a
consumer that holds a `SyncStorage` has to be able to implement it. `:shared` is
the composition root of the application and owns the runtime, so it declares the
ENGINE with `implementation`: the engine's types are the composition root's
business, and neither application shell has a use for them.

The modules of this repository that are named `:sync-proto`, `:sync-ingress`
and `:integration-tests` are NOT the published library and are not aliases of
it. They are the application's own Protobuf contract, the binary ingress
service and the PostgreSQL proof of the transport. The name `:sync-contract`
is reserved for the published contract of the reusable library — see ADR
`2026-12-18-the-sync-core-is-two-modules.md`.

### The version

One number, in one place: the `sync-engine` entry of the `[versions]` table of
`gradle/libs.versions.toml`. Both library aliases read it with `version.ref`, so
there is no second copy of the number to drift.

The version is the release TAG, `v` included — JitPack publishes the
coordinate under the tag, and `1.0.0` without the `v` names a coordinate that
does not exist.

The API of the library is **pre-stable**. A published version is a distribution
coordinate, not a promise of API stability: the versions below `1.0.0` carry no
compatibility guarantee, and the `1.0.0` version number alone does not declare
the API stable. A bump is therefore a change that has to be read, not a
routine dependency update.

#### The bump procedure

1. **Read the release notes of the tag.** The upstream CHANGELOG lists what
   changed, and the upstream README names the coordinate of the latest release.
   A bump is a change of the contract the application compiles against, so the
   diff of the contract's public API is part of the change, not an
   afterthought.
2. **Check that the release builds.** JitPack publishes the build log of a
   release at
   `https://jitpack.io/com/github/gazon1/sync-engine/<tag>/build.log`, and the
   state of the builds is at `https://jitpack.io/api/builds/com.github.gazon1.sync-engine`.
   A tag whose build failed is not a coordinate to pin.
3. **Change the one number** in `gradle/libs.versions.toml`:

   ```toml
   sync-engine = "v1.0.0"   # -> "v1.0.1"
   ```

4. **Run the resolution gate**:

   ```bash
   python3 scripts/check-sync-engine-resolution.py
   ```

   It resolves the JVM and the Android runtime graph of `:core-database` and of
   `:shared`, and it fails when the contract or the engine does not resolve, when
   the wrong platform variant was selected, or when the transitive contract
   dependency is missing.
5. **Compile both targets**: `./gw :core-database:compileKotlinJvm
   :shared:compileKotlinJvm` and the Android variants.
6. **Update this file** when the version, the coordinates or the reasons change.

#### What happens when the coordinate is wrong

The build fails; it does not fall back to anything local. There is nothing to
fall back to: this repository carries no copy of the library, no module named
after it, and no composite build that would produce one. A coordinate that does
not exist fails the resolution of the graph that names it, and the gate above
fails on the report of a graph that does not resolve.

The two failure modes are different, and both are failures:

| What is wrong | What happens |
|---|---|
| the version names a tag that was never published | the graph does not resolve; the build stops |
| the version names a tag whose JitPack build failed | the graph resolves to nothing usable; the build stops |
| the alias carries a version of its own | the resolution gate fails — there is a second source of truth about one number |

### The gate

`scripts/check-sync-engine-resolution.py` is the consumer-resolution check. It
reads the runtime graphs the build produces and proves that the contract and
the engine resolve on both targets, that the contract reaches the application
through the engine, and that every coordinate carries the pinned version. The
version it checks is read from the catalogue, so the check cannot hold a second
copy of the number it checks.

It runs in the local loop (`hk.pkl`) and in CI (`.github/pkl/workflows/ci.pkl`,
which generates `.github/workflows/ci.yml`).

### The Room adapter in `:core-database`

The engine's storage ports are implemented by the application, not by the library. The adapter
lives in `com.singularity.todo.core.sync.engine` inside `:core-database`, next to the DAOs it calls:

| Port | Implementation | Backed by |
|---|---|---|
| `SyncStorage` | `RoomSyncStorage` | `sync_outbox`, `sync_shadow`, `sync_dead_letter` |
| `SyncCursorStore` | `RoomSyncCursorStore` | `sync_state` |

Three things about that adapter are worth knowing before reading the code:

- **The lease is the incarnation token.** A scope lease is the account's `sync_owner_incarnations`
  token together with the profile's `profile_incarnations` token. It is a value, so two
  representations of one incarnation compare equal, and it is verified inside the write transaction
  it guards. A lease built only from the scope would compare equal for a profile that was deleted
  and recreated — the one case the lease exists to catch.
- **The engine's payloads are enveloped.** The adapter writes a JSON envelope with a marker key
  (`syncEnginePatch`, `syncEngineFields`, `syncEngineValue`) into the columns the app's own sync
  path also writes, and it reads a column without the marker as absent rather than as its own
  payload. The two paths therefore do not read each other's rows until #3751 decides which one owns
  the tables.
- **A pulled document is confirmed conditionally.** The confirmed state is written only when the
  stored `server_version` is not newer than the incoming one, and the write touches the confirmed
  columns only — the in-flight marker and the in-flight fields survive. The compare and the write
  are one statement, so a delayed pull cannot overwrite a newer confirmed state.

No table, column, index or migration changed for this: the exported schema of version 61 is the
schema the adapter runs on. The adapter is deliberately not wired into the application yet — the
transport, the auth binding and the composition belong to #4001, #3988 and #3751 — so the two
classes carry an exemption row in `scripts/find-unwired-surfaces-baseline.txt`, scoped to their
file. ADR `2026-12-26-the-room-sync-engine-adapter-reuses-the-apps-tables.md` has the full
rationale.

### The Supabase transport adapter in `:shared`

The engine's transport port is implemented by the application, because the library may
not know what a server is. The adapter lives in `com.singularity.todo.core.sync.engine`
inside `:shared` and speaks the wire the application has always spoken:

| Piece | What it is |
|---|---|
| `SupabaseSyncTransport` | the engine's `SyncTransport`: push and pull over two RPCs |
| `SyncEngineWireMapper` | the translation between the contract's types and the application's own |
| `SyncEngineValues` | the translation between the contract's value algebra and JSON |
| `SyncSessionRpc` | the RPC seam that takes the token as an argument instead of reading it |
| `SyncSessionSource` | the seam that answers "which session belongs to this lease" |

Four decisions are worth knowing before reading the code:

- **The wire stays the application's wire.** The push is `sync_batch_apply` with the
  application's own `p_patches` payload, and the pull is `sync_events_since` with the
  application's own page. The request builders and the readers are the same functions
  the app's own sync path uses, so the two paths cannot drift into two dialects of the
  same protocol.
- **Every patch settles on its own outcome.** The answer is read patch by patch:
  `ok` is an acceptance, `ok` together with `lost` is a lost race (a conflict, not an
  acceptance), a code in `SyncProtocol.TERMINAL_ERRORS` is a terminal rejection, and any
  other code is a retryable failure. A refused batch is a failure, not a batch of zero
  results: the transport throws, and the engine turns that into a delivery-unknown
  outcome per patch, which is the truth about a request whose answer never came.
- **The request is bound to the session the lease speaks for.** The transport asks the
  `SyncSessionSource` for the session of the lease and sends that session's token — it
  never reads the current session at the moment of the request. A lease that is stale,
  and a session that belongs to another account, are both refusals, and a refusal is a
  request that never went out.
- **The cursor is the log position.** The engine carries the cursor text unchanged; the
  adapter reads it as the decimal LSN the server understands. A page that advances
  nothing carries no cursor — the engine validates the page and holds the cursor at the
  last safe checkpoint, which keeps the position and offers the events again.

The profile snapshot, the device registry, the connectivity probe and the remote config
are **not** part of this transport: they are the application's own surfaces, and the
engine's port has no room for them.

The adapter is not in the production graph yet — the composition root is #3751 — so the
composition is what reaches it today.

One defect was fixed on the way, because the adapter could not be correct without it:
`SyncWire.toPatchResult()` did not read the server's `lost` flag, so a lost race arrived
as a plain acceptance. The flag is now read, and the mapper turns `ok` + `lost` into a
conflict.

### The session of a lease, and the credentials a request carries

The transport's port asks one question: *which session belongs to this lease?* The answer is
`AccountBoundSyncSessionSource`, and it is the place where the account switch is made harmless.

| Piece | What it is |
|---|---|
| `AccountBoundSyncSessionSource` | captures the session of a lease: read, validate, compare |
| `LeaseLiveness` | the narrow door: "is this lease still the live lease of its scope" |
| `RoomLeaseLiveness` | the answer, from the incarnation rows the database already keeps |
| `KtorSyncSessionRpc` | the RPC over PostgREST, with the captured token as a header |

The capture has three steps, in this order:

1. **the session is read once, without suspending.** The app publishes the session as one value,
   and a value read whole cannot be seen half-applied;
2. **the lease is validated.** `RoomLeaseLiveness` asks `SyncScopeLeaseIssuer`, which compares the
   lease with the account's and the profile's incarnation rows — the rows an account switch, a
   recreated profile and a deleted profile each move;
3. **the accounts are compared.** The session's user id and the lease's owner id have to be the
   same account, or nothing is captured.

The order is what makes a switch safe, and there are only two outcomes:

- **A switch before the capture** is seen by the read or by the validation, and the capture returns
  nothing. A refusal is a request that never went out.
- **A switch after the capture** leaves the captured token in the request, and the request is the
  old account's — which is what the lease says it is. It is never re-authenticated as the new
  account.

There is no third outcome because the credentials are resolved once and never again.

The wire itself is spoken over the project's own HTTP client rather than through the Supabase SDK:
the SDK's `rpc` takes no token and puts the bearer of its **current** session on every request,
which is the answer to "whoever is signed in now" and not to "the account of this lease".
`KtorSyncSessionRpc` posts to `{project}/rest/v1/rpc/{function}` with the `apikey` header and the
captured bearer token, so no plugin can replace it. The RPC names and the payload builders are the
application's own, so the two sync paths speak one protocol. ADR
`2026-12-27-the-request-carries-the-token-the-lease-was-captured-with.md` has the full rationale.

No lock is held across the network: the capture is atomic with respect to the account switch because
the credentials are resolved once, and holding a lock across a request would block the sign-out of
the very account the request belongs to.

### The composition root, and the app's own answers

The published engine is put together in one place, and that place is the application:
`SyncEngineComposition` in `com.singularity.todo.core.sync.engine` inside `:shared`. It builds the
storage, the cursor store, the transport, the applier, the two phases and the engine,
and it is the only place that meets them — a second composition would be a second
engine, and two engines writing one outbox is the one thing the cutover must never do.

The four ports the library cannot answer for itself are answered by the application, in
the application's vocabulary:

| Port | Answer | What it knows |
|---|---|---|
| `SyncScopeProvider` | `AppSyncScopeProvider` | the signed-in account and the active profile |
| `SyncEventApplier` | `AppSyncEventApplier` | the document types and the app's write path |
| `SyncDiagnostics` | `AppSyncDiagnostics` | the app's log |
| `WallClock`, `MonotonicClock` | `AppWallClock`, `AppMonotonicClock` | the app's clocks |

Four things about them are worth knowing before reading the code:

- **The scope is asked for, the lease is captured.** The engine asks the scope more
  than once per cycle — three times in v1.0.0 — and compares the later answers with
  the first, so a profile that changes under a running cycle ends that cycle instead
  of being adopted by it. The application answers honestly every time it is asked,
  and the guarantee it owns is that every write of the cycle carries the scope the
  cycle was started with: the write path never resolves the active profile for
  itself. The lease is the other half of the capture: it is minted once by the cursor
  store, together with the cursor, and it is never re-minted.
- **A delete is bound to the scope of its event.** The lease and the namespace of a
  delete are two different questions: the lease says that the incarnation of the scope
  is still live, and it says nothing about *which* namespace a delete lands in. The
  repositories resolve the owner of a row themselves, and the owner they resolve is
  the profile the device works in *now*. The ordinary documents are saved by their own
  guard - the repositories delete with the current user id in the where clause and
  refuse a delete that matched no row - but a **profile** document has none: a profile
  is deleted by its id, and the content of the profile goes with it. So the delete of a
  pulled document carries the scope of the event, the write path compares the namespace
  that scope names with the namespace it writes into, and a delete that would land in
  another one is refused: nothing is deleted, the outcome is a `RetryableFailure`, and
  the event is offered again in the cycle of the scope it belongs to. The legacy
  runtime's own delete path is untouched by this: it reads its scope from the coroutine
  context it installs and has none to hand over.
- **A delete that arrived announces nothing.** The namespace-bound delete is the
  apply of the server's own event, and not the user's action: the server already
  holds the delete, so a patch queued on the way in would travel back as an echo of
  it under a new identity - the account would see a deletion that nobody asked for,
  and every delivery of the event would make another one. So the namespace-bound
  delete changes the local state of the namespace it names and queues nothing: no
  outbox patch for an ordinary document, and no tombstone for a profile. The user's
  own delete is a different operation - it announces itself to the server, atomically
  with the change of the row - and it still does. The legacy runtime's own delete
  path is untouched by this.
- **A profile's row has to confirm its owner.** A profile is a namespace of an
  account, and the delete of one names the account it belongs to. The row is found by
  its id, and an id says nothing about whose profile it is - so the row itself has to
  confirm the account: the owner of the row must be exactly the account the delete
  names. A row whose owner is not known (`user_id` is null) confirms nothing, and
  such a row is refused as well, because an unknown owner is not a confirmation of the
  one the delete names. The refusal happens before the wipe, so the profile and its
  content stay where they are.
- **The check reads the identity of the device live.** The comparison above asks a
  question about *now*: does this device write into the namespace of the scope, at the
  moment the event is applied? The cached identity cannot answer it - the app's
  `scopedUserId` and `CurrentUser.userId` are `StateFlow`s that are seeded at
  construction and corrected by a collector that runs asynchronously, so right after a
  profile or account switch they still report the *previous* identity, up to one
  dispatch late. That lag is harmless for a write driven by a UI action and it is not
  harmless inside a sync cycle: a stale read would let the delete of an old scope go
  ahead while the device has already moved on. So the check reads the live
  derivations - `liveScopedUserId` for an ordinary document, `liveLocalUserId` for an
  account-scoped one - which answer with the truth at the moment they are read. A live
  read is not an atomic one: the identity lives in the process, not in the database, so
  no flow reading makes the check and the mutation one thing. That is why the
  namespace-bound mutation below stays the guarantee, and the check stays what it is -
  the early refusal of a delete this device has no business making.
- **The namespace of a delete is in the mutation, and not only in the check.** The check
  above compares the scope with the identity of the device, and a comparison is a
  *reading*: between it and the mutation, the profile can change - and the mutation then
  lands in the namespace the device works in *now*, which takes a row of another profile
  away while the event is reported as applied. Neither the transaction nor the lease
  closes that window: a transaction is about the database, and the identity that
  decides the namespace lives in the process; the lease says the incarnation of the
  scope is still live, which a profile switch does not have to invalidate. So the delete
  names the owner its scope resolves to - the scoped id of the profile, or the account
  for a profile document - and the row is found by that owner in the where clause: the
  delete either takes the row of the namespace it names or changes nothing, and a delete
  that matched no row is refused rather than reported as applied. The check that is left
  is the early refusal - this device does not write into that namespace at all - and it
  refuses, it never redirects.
- **The lease check and the write are one transaction.** The applier opens one Room write
  transaction, verifies the lease inside it, and writes through the app's own
  `SyncDocumentWriter` — whose nested unit of work joins the transaction that is already
  open. A lease that no longer holds leaves the state exactly as it was.
- **A failed write rolls the event back.** The write path answers with a `Result`, and a
  `Result` that leaves the transaction block as a value commits whatever the write had
  already stored — a document the user can see and the server never learns about. So a
  failed write leaves the transaction as an exception, Room rolls it back, and only then
  does the applier decide what the failure means. `Applied` means the change is
  committed; `RetryableFailure` means it is not committed at all and the event can be
  offered again. A cancellation is not a failed write: it leaves as a cancellation.
- **What this build cannot read holds the cursor.** A newer protocol version, an unknown
  document type and an unknown event kind are `Unsupported`; a payload that is not a
  document is `Corrupt`. The server still holds the change and nobody will send it
  again, so advancing the cursor would lose it.
- **The write path is behind a narrow port.** `PulledDocumentSink` is the app's write path
  reduced to what an applier needs, so that a test of the applier does not have to build
  seven repositories to find out what the applier decided.

The facade is the other half of the composition: `SingSyncFacade` is the only thing
feature code may talk to, and it answers in the app's words — whether a cycle found a
scope, was absorbed by a running cycle, or ran, and the summaries the app already
speaks. The library's types stop at the facade, so a feature screen never learns the
vocabulary of a published artifact the app does not own. The composition publishes the
facade and nothing else — the engine behind it is a private detail of the composition
root, so the library cannot be reached around the facade. The summaries the facade
answers with are the engine's counts in the app's words: `accepted`, `retried` and
`deadLettered` become `succeeded`, `failed` and `discarded`. The push summary of the
facade is a type of its own - `SingPushSummary` - because the legacy `PushSummary`
cannot say that a number is unknown, and the engine does not back three of the numbers
the legacy type carries: `lost` and `superseded` are facts the engine's summary does
not report at all (the engine settles a conflict and records it in the diagnostics),
and the claims it releases are not counted. Those three are `null` in the facade's
summary, because a missing metric is not a zero: a zero would say 'nothing was lost'
about a race the engine never counted, and 'nothing is pending' about records that are
still queued. The legacy `PushSummary` is left exactly as it is - the legacy runtime
speaks it, and it stays in production until the cutover. The pull summary carries the
counts of the pull and not its status, because the app's summary has no field for a
status; the status of a pull that was held or that lost its scope lives in the
diagnostics. One composition holds one
engine, one facade and one coordinator, built lazily and kept for its lifetime: the
engine's cycle ids are unique within one engine, so a second engine over one outbox
would mint the same ids and two cycles would look like one. The lazy build is safe
under a parallel first call, so callers that arrive together are answered with one
engine and one facade. The ownership is per composition: two compositions hold two
engines, and there is no global engine the app could reach around the composition
root.

The pull's status is a fact the facade deliberately does not carry, and the reason is a
checked one rather than a guess. The engine's pull result does carry a status - `COMMITTED`,
`HELD`, `SCOPE_GONE` or `FAILED` - together with a reason code, and the facade translates
the counts and leaves the status behind. The app's `PullSummary` has three count fields
and no more, and that shape is pinned by a gate (`ApplyOutcomeArmsTest` reads the
declaration and fails when a field the pull path cannot produce comes back); the legacy
runtime speaks the same type, so a status field would change a contract the legacy
runtime owns. Nothing in the app branches on the status today: the composition is not in
the production graph, so the facade's outcome has no production caller at all, and the
app's own sync path asks its legacy result whether the pull *failed* - never which state
the pull ended in. The status is not lost: the engine reports the pull as a typed
diagnostic - stage `PULL`, an outcome and a reason code - and `AppSyncDiagnostics` writes
it down. When the cutover comes, the caller that today reads `outcome.pull.isFailure` will
need the engine's `FAILED` in the app's words, because with the engine a failed pull is a
pull result that carries the status rather than an exception; that is a change of the
app's own contract, and it belongs to the cutover (#3752, #4023), where it is decided
together with the caller that reads it.

The count of released claims is a fact of the same kind, and it is checked rather than
assumed. The engine's summary carries a field for it - `releasedClaims`, "the number of
claims that were released without a settlement, for example because the cycle was
cancelled or the scope was lost" (`io.github.gazon1.syncengine.engine.PushSummary`,
v1.0.0) - and in v1.0.0 that field is **not a measurement**: every construction site of
the engine's summary sets it to zero, including the paths that lose the scope and
release the claims in the `finally` of the lease-guarded run. So the engine says "zero"
where the truth is "the claims of that batch were released without a settlement", and
the engine's API cannot say "not measured" either: the field is a non-null `Int`, and
no value of it means "the engine does not count this". The app therefore cannot tell
the two apart, and it claims neither: the app's summary carries no count of released
claims of its own (a gate pins that absence), and the facade does not count the
released claims here - a number the library does not report is not invented at the
facade, the same rule that keeps `lost` and `superseded` unknown. What the app reports
is the engine's own arithmetic and nothing more: `failed` is the engine's `retried`,
with no released claims added to it, and the count of the records that are still queued
is unknown - one of its two sources is not measured, and a number that is not exact
must not be published as one. So the facade's own push summary carries the unknown as
an unknown (`SingPushSummary.pending` is `null`), which the legacy `PushSummary`
cannot do: every count in it is an `Int`, and a zero in it is a claim. The minimal
change on the library's side - a nullable `releasedClaims`, where null means "not
measured", or a count that is true - is still not this PR's to make; the app carries
the unknown in a type of its own instead, and the legacy type stays untouched.

The composition is **not in the production graph yet**: the production entry point still
runs the app's own runtime, because the pre-cutover parity gate (#3752) has not passed.
Until the switch, the composition root carries an exemption row in
`scripts/find-unwired-surfaces-baseline.txt` — the adapters it builds are reached by it, and
the root itself is reached by nothing the app runs. ADR
`2026-12-27-the-app-composes-the-published-sync-engine.md` has the full rationale.

### Links

- #4004 — consume the published artifacts
- #3750 — implement the storage ports in `:core-database`
- #4019 — implement `confirmPulledDocument` in the Room adapter
- #4001 — implement the Supabase transport adapter in `:shared`
- #3988 — bind the transport requests to the captured lease and session
- [gazon1/sync-engine](https://github.com/gazon1/sync-engine) — the library
- ADR `2026-12-18-the-sync-core-is-two-modules.md` — the boundary this dependency crosses
- `docs/architecture/sync-module-boundary.md` — the audited state and the target graph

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
| `core/sync/SyncRpc.kt` | One-method port the transport is built over |
| `core/sync/SyncWire.kt` | Wire names and the refusals a malformed response gets |
| `core/sync/binary/RoutingSyncApiClient.kt` | Picks the wire per request: Protobuf when the project has an ingress, JSON otherwise |
| `core/sync/binary/SyncIngressProvider.kt` | Where the project's ingress address comes from |
| `scripts/check-sync-json-removal.py` | The gate: the JSON client may go only with measured numbers behind it |
| `scripts/check-sync-engine-resolution.py` | The gate: the published contract and the engine resolve on both targets |
| `core/sync/engine/RoomSyncStorage.kt` | The engine's `SyncStorage` port over the app's outbox, shadow and shelf |
| `core/sync/engine/RoomSyncSettlement.kt` | What happens to a row after the server answered: promoted, retried, shelved |
| `core/sync/engine/RoomSyncCursorStore.kt` | The engine's `SyncCursorStore` port over the app's `sync_state` position |
| `core/sync/engine/SyncScopeLeaseIssuer.kt` | Mints and verifies the lease: the owner and profile incarnation tokens |
| `core/sync/engine/RoomSyncScopeLease.kt` | The lease value the engine compares by value |
| `core/sync/engine/SyncEngineCodec.kt` | The envelope with a marker key, so the two sync paths do not read each other's rows |
| `core/sync/engine/SyncDocumentScopeResolver.kt` | Which scope a document's confirmed state belongs to |
| `core/sync/engine/SupabaseSyncTransport.kt` | The engine's `SyncTransport` over the application's own RPCs |
| `core/sync/engine/SyncEngineWireMapper.kt` | The contract's types on the application's wire, in one place |
| `core/sync/engine/SyncEngineValues.kt` | The contract's value algebra as JSON, without losing a number's text |
| `core/sync/engine/SyncSession.kt` | The session a lease speaks for, and the seam that captures it |
| `core/sync/engine/SyncSessionRpc.kt` | The RPC seam that takes the token as an argument |
| `core/sync/engine/AccountBoundSyncSessionSource.kt` | The session of a lease: read once, validated, compared with the lease's owner |
| `core/sync/engine/RoomLeaseLiveness.kt` | The liveness of a lease, answered from the incarnation rows |
| `core/sync/engine/KtorSyncSessionRpc.kt` | The RPC over PostgREST, with the captured token as a header |
| `core/sync/SyncShadowPull.kt` | The two statements a pulled document writes into the shadow |
| `shared/src/jvmTest/.../core/sync/engine/RoomSyncStorageTest.kt` | The storage port against a real Room database |
| `shared/src/jvmTest/.../core/sync/engine/RoomSyncConfirmPulledDocumentTest.kt` | The inbound confirmation: conditional write, lease, no in-flight loss |
| `shared/src/commonTest/.../core/sync/engine/SupabaseSyncTransportTest.kt` | The transport: the wire it speaks, the per-patch outcomes, the refusals |
| `shared/src/commonTest/.../core/sync/engine/AccountBoundSyncSessionSourceTest.kt` | The session of a lease: the switch, the races, and the token the client received |
| `shared/src/jvmTest/.../core/sync/engine/KtorSyncSessionRpcTest.kt` | The RPC over PostgREST: the address, the headers, the failures |
| `shared/src/jvmTest/.../core/sync/engine/RoomLeaseLivenessTest.kt` | The liveness of a lease against a real Room database |
| `core/sync/engine/SyncEngineComposition.kt` | The one place the published engine is put together |
| `core/sync/engine/AppSyncScopeProvider.kt` | The scope the engine may work on: the account and the active profile |
| `core/sync/engine/AppSyncEventApplier.kt` | The applier: the app's document types, the app's write path, the lease in the same transaction, and the rollback of a failed write |
| `core/sync/engine/AppSyncDiagnostics.kt` | The engine's typed events, written down; the app's wall and monotonic clocks |
| `core/sync/engine/SingSyncFacade.kt` | The app's face of the engine: the only thing feature code may talk to |
| `shared/src/commonTest/.../core/sync/engine/AppSyncScopeProviderTest.kt` | The scope handed to the engine: the account, the profile, and nothing at all |
| `shared/src/commonTest/.../core/sync/engine/SingSyncFacadeTest.kt` | The facade: no scope, a coalesced cycle, a cycle that ran |
| `shared/src/jvmTest/.../core/sync/engine/AppSyncEventApplierTest.kt` | The applier against a real Room database: applied, deleted, stale, refused, and the rollback of a failed write |
| `core/refresh/RefreshCoordinator.kt` | The one owner of a refresh: archive first, then one sync cycle |
| `core/refresh/RefreshableContent.kt` | The gesture every screen wraps its content in |
| `core/database/Entities.kt` | TaskEntity, NoteEntity, ProjectEntity, TagEntity (with sync columns) |
| `shared/src/jvmTest/.../core/sync/HlcTest.kt` | HLC unit tests |
| `shared/src/jvmTest/.../core/sync/BuildPatchDiffTest.kt` | One-field edit yields one operation; a stale response cannot promote a superseded patch |
| `shared/src/jvmTest/.../core/sync/SyncPatchBuilderUnknownFieldTest.kt` | A patch names only the fields this client knows; a field a newer client wrote is not unset |
| `shared/src/jvmTest/.../core/sync/SyncApiClientTest.kt` | Wire parsing, 64-bit log positions, RPC failure as an AppError |
| `shared/src/jvmTest/.../core/sync/SharedSyncServer.kt` | The shared in-memory server: it merges patches per field, the way the Postgres functions do |
| `shared/src/jvmTest/.../core/sync/SyncProtocolTest.kt` | End-to-end sync protocol tests |
