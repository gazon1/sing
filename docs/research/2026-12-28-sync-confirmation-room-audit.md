# Room pull confirmation audit

Baseline `origin/dev` is `8b443689a8de8747f590430bc9a2ed34e8db88bc` and the
published `sync-contract` and `sync-engine` coordinates use tag `v1.0.0`.
The contract requires a durable confirmation after apply or supersession and
before the cursor advances. [Sync Engine contract](https://github.com/gazon1/sync-engine/blob/v1.0.0/docs/spec/sync-contract.md)

## Room write boundary

`RoomSyncStorage.confirmPulledDocument` opens a Room writer transaction on
the existing `AppDatabase`. `requireLive` checks the lease's exact scope and
the stored owner and profile incarnations inside that transaction. The
document resolver may select the leased profile or the account namespace of
the same owner. The account namespace uses an empty profile ID. Profile
deletion and insertion change the incarnation rows in the same database.
The account token is rotated on owner lifecycle changes.

The conditional `UPDATE` binds the four shadow primary-key columns
`(owner_id, profile_id, entity_type, entity_id)` and changes only
`confirmed_json` and `server_version` when the stored version is lower or
equal. The version predicate executes in the update statement. The current
in-flight marker and fields stay in the row. The writer lock serializes a
local mutation with the confirmation transaction. A first confirmation inserts
an empty in-flight state. The Room cursor store opens a separate writer
transaction and checks the leased incarnation again before updating
`sync_state.last_lsn`.

## Statement counts from the code

The table counts DAO statements in the confirmation path. The benchmark
captures SQLite transaction control, invalidation and application writes
during the full pull phase.

| Successful lease check | Existing eligible shadow | Newer shadow | Missing shadow |
|---|---:|---:|---:|
| Regular profile to itself | 7 → 4 | 8 → 5 | 9 → 6 |
| Regular profile to its account | 5 → 4 | 6 → 5 | 7 → 6 |
| Account to itself, or device default profile to itself | 3 → 2 | 4 → 3 | 5 → 4 |

A regular profile lease reads the owner token, profile existence and profile
incarnation. The checks and shadow write share the same writer transaction.
The table compares the original path to the path after removing the repeated
checks of the same profile and owner incarnation. The scope admission check
still limits the resolved target to the leased profile or its account. Both
targets are covered by the authoritative validation already performed.

After a zero-row update, a keyed read distinguishes a newer version from a
missing shadow. A conditional upsert could distinguish these outcomes with
one SQLite write if its return value differentiates a suppressed update
from insertion. The fallback after an ignored insert assumes a second writer
could insert within the writer transaction. Proving whether Room takes the
writer lock up front on both platforms is part of the performance audit.

Each confirmation adds one transaction containing the shadow update. Room
also runs an invalidation transaction after most writes in the measured
pipeline. Batching would change which confirmations are durable at each point
between Apply and the cursor commit. The measured work is concentrated in
per-document writes and Room invalidation. A conditional upsert needs its own
equivalence checks for newer rows, missing rows and preserved in-flight fields.

## Wire revision compatibility

A disposable Supabase/PostgREST run with a signed account token accepted a
create and two updates and returned versions `[1, 1, 2]`. The pull delivered
all three document states without `serverVersion` in `data`. The old counter
started at 0, although the create reported 1. A newer pulled document could
therefore leave the confirmed shadow at an earlier state.

The [revision migration](../decisions/2026-12-29-sync-document-revisions-travel-with-the-event.md)
starts new rows at one and writes the resulting revision into each event's
snapshot. Clients resume from their existing cursor and receive fresh versioned
snapshots of old rows. `PostgrestAuthorizationIntegrationTest` compares the
JSON and Protobuf feeds, preserves cached results, and runs the released Push
and Pull phases against Room through a confirmation failure and replay. The
[consumer adapter acceptance](https://github.com/gazon1/sing/issues/3752)
and production composition switch have their own criteria.

## Reproduce the evidence

```bash
./gw :shared:jvmTest -Ptest.tags=slow --tests '*RoomSync*' -Pcoverage.enabled=false
./gw :integration-tests:syncDatabaseTest -Pcoverage.enabled=false
```

The JVM pull measurement compares 1, 50 and 100 Note events on file-backed
Room with confirmation storage enabled and with the confirmation interaction
omitted in the measurement baseline. It records SQLite statement executions,
writer lock acquisition time, transaction duration and pull duration with
and without a concurrent local writer. The page arrives in process so the
timing measures the client pull pipeline and its storage, independent of
network latency. The restart test closes and reopens the local database
between Apply and confirmation.

## Measured pull cost

The JVM run uses the project's JDK 21 toolchain on x86-64 Linux, an AMD Ryzen
7 5700G, and the bundled SQLite driver. Each event writes a distinct Note with
a short title and no preexisting shadow. The contended runs enqueue one local
edit per inbound event through a separate Room connection pool on the same
file. The two paths use the same published Pull phase, page and cursor store.

Each pair is one warmed observation of the original confirmation path from
`16071c4739f27d37ace6a32e469a35e0f7bcede6`. Counts include SQLite transaction control
and Room invalidation. SQL statements inside a confirmation transaction
are classified using the guarded shadow update. Timing values are rounded to
milliseconds. BEGIN time includes SQLite lock acquisition and call overhead.
The trace ends after Pull and the concurrent writer finish. Room can finish
an asynchronous invalidation refresh after that point, so the totals include
only the statements observed and transactions completed by the trace cutoff.

| Page | Local edits | SQL statements | Transactions | BEGIN time (ms) | Transaction duration (ms) | Pull duration (ms) |
|---:|:---:|---:|---:|---:|---:|---:|
| 1 | No | 34 → 55 | 3 → 5 | 0.06 → 0.08 | 2.0 → 2.6 | 37.9 → 26.0 |
| 1 | Yes | 34 → 55 | 3 → 5 | 1.15 → 0.08 | 3.7 → 8.7 | 21.6 → 19.3 |
| 50 | No | 555 → 1,617 | 95 → 199 | 2.01 → 1.99 | 57.8 → 64.9 | 136.7 → 124.1 |
| 50 | Yes | 573 → 1,620 | 101 → 200 | 55.17 → 47.45 | 27.0 → 48.4 | 111.0 → 137.3 |
| 100 | No | 1,126 → 3,226 | 202 → 402 | 1.63 → 2.87 | 31.8 → 58.3 | 60.0 → 102.2 |
| 100 | Yes | 1,120 → 3,217 | 200 → 399 | 19.78 → 48.33 | 23.7 → 59.3 | 63.0 → 163.7 |

The trace identifies 1, 50 and 100 confirmation transactions respectively,
with 16 SQL statements per new shadow inside that transaction. For the
100-event contended page, confirmation transactions accounted for 27.5 ms
after acquisition. Invalidation transactions rose from 99 to 198 in this
sample. Pull latency and the total SQL counts vary with contention and
scheduling. The statements inside the confirmation transaction provide the
stable comparison.

After removing the duplicate lease reads, the same measurement produced
these before/after confirmation counts and timings.

| Page | Local edits | SQL statements | Transactions | BEGIN time (ms) | Transaction duration (ms) | Pull duration (ms) |
|---:|:---:|---:|---:|---:|---:|---:|
| 1 | No | 34 → 52 | 3 → 5 | 0.09 → 0.08 | 3.00 → 6.49 | 22.87 → 19.82 |
| 1 | Yes | 34 → 52 | 3 → 5 | 0.09 → 0.11 | 4.22 → 4.61 | 22.87 → 27.35 |
| 50 | No | 576 → 1,464 | 102 → 198 | 2.94 → 2.37 | 55.17 → 68.24 | 146.95 → 141.25 |
| 50 | Yes | 576 → 1,476 | 102 → 202 | 24.80 → 43.26 | 21.27 → 38.56 | 62.85 → 111.89 |
| 100 | No | 1,126 → 2,926 | 202 → 402 | 1.48 → 2.98 | 27.52 → 60.10 | 51.80 → 106.88 |
| 100 | Yes | 1,126 → 2,926 | 202 → 402 | 39.34 → 40.88 | 19.47 → 31.98 | 73.17 → 97.54 |

New-shadow confirmations used 13 statements per document. The captured SQL
contains three lease reads, the guarded `UPDATE`, the keyed `SELECT` and
`INSERT OR IGNORE`. Room adds seven internal statements for savepoints,
affected-row counts and the inserted row ID. The live Room query plan selects
`sqlite_autoindex_sync_shadow_1` using all four primary-key columns and then
checks the version predicate. There is no need for a version index on this
lookup. For the contended 100-event page, confirmation took 14 ms inside the
writer transactions in this run. The confirmation transactions executed 300
fewer statements for that page after removing the duplicate lease reads.

## Pre-cutover coverage map

| Legacy scenarios | Consumer proof and cutover follow-up |
|---|---|
| Enqueue rollback, claims, marker ownership and late settlement | `RoomSyncStorageTest` and `AndroidRoomSyncAdapterTest` cover Room transactions. Retain the retry, exhausted retry budget, abandoned claim and restart carriers in `SyncEnginePushTest`, `SyncOutboxExhaustionTest` and `SyncOutboxRestartTest` for the post-cutover suite. |
| Same document in different scopes, account-level profiles, profile deletion and owner switch | `RoomLeaseLivenessTest`, `RoomSyncConfirmPulledDocumentLeaseTest`, `RoomSyncCursorStoreTest` and `AppSyncEventApplierScopeIsolationTest` exercise the application boundaries. Retain `SyncCoordinatorAccountSwitchBarrierTest`, `SyncEngineOutboxOwnershipTest`, `PushPhaseProfileDeletedTest` and `ProfileSnapshotBoundaryTest` as post-cutover carriers. |
| Crash before Apply, after Apply or before cursor commit, dirty page and unreadable event | `RoomSyncPullContractTest` closes and reopens the database after the note write and before confirmation. Retain `SyncEngineStorageFailureTest`, `PullCursorHoldsAtUnreadableEventTest`, `SyncEnginePullDeadLetterTest`, `SyncShelfReturnTest`, `SyncPatchBuilderUnknownFieldTest` and `PullPhaseProfileTombstoneTest` for application data and recovery semantics. |
| Request identity, mixed outcomes, malformed responses and transport replay | `AccountBoundSyncSessionSourceTest` uses account-switch barriers. `KtorSyncSessionRpcTest` checks the bearer header. `SupabaseSyncTransportTest` covers malformed patch identities, cancellation and fatal failures. `PostgrestAuthorizationIntegrationTest` exercises JWT-backed writes and uses the released Push phase and Room to retry after losing a response. |
| Migration history and legacy database contents | `RoomSyncStorageMigrationTest`, the JVM Room migration suite and `AndroidDatabaseUpgradeTest` retain their schema and populated-upgrade checks. |
| Device registration, capabilities, snapshots, app preferences and periodic scheduling | Retain the application guarantees in `SyncEngineDeviceRegistrationTest`, `SyncCapabilitiesDeviceRegistryTest`, `ProfileSnapshotBoundaryTest`, `SyncStateMigrationTest` and `DelayLoopSyncPeriodicTriggerTest`. |
| Production DI, navigation and app synchronization triggers | Retain `SyncEngineCompositionTest`, `SyncBootstrapperDispatchTest`, `SyncCoordinatorCoalescingTest`, `SyncTriggerCodecTest` and `SyncRunnerTest` for the production runtime switch. |

The current SQL RPC emits accepted, lost and terminal per-patch results.
`RetryableFailure` is the adapter's forward-compatible mapping for an
unrecognized per-patch error, exercised with a supplied response in
`SupabaseSyncTransportTest`. The live response-loss case exercises
`DeliveryUnknown` through the released engine and the database idempotency
cache.
