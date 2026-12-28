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
| Regular profile to itself | 7 | 8 | 9 |
| Regular profile to its account | 5 | 6 | 7 |
| Account to itself, or device default profile to itself | 3 | 4 | 5 |

A regular profile lease reads the owner token, profile existence and profile
incarnation. The check against the resolved target repeats those reads for
the same profile, or repeats the owner read for account-scoped documents.
Those repeated reads use the same writer transaction as the first check.
The scope admission check and the single authoritative incarnation validation
are required. The repeated in-transaction reads are candidates for removal.

After a zero-row update, a keyed read distinguishes a newer version from a
missing shadow. A conditional upsert could distinguish these outcomes with
one SQLite write if its return value differentiates a suppressed update
from insertion. The fallback after an ignored insert assumes a second writer
could insert within the writer transaction. Proving whether Room takes the
writer lock up front on both platforms is part of the performance audit.

Each confirmation currently adds one writer transaction. Batching would
change the durable interval between Apply, confirmation and cursor commit.
Transaction duration, end-to-end Pull latency and contention for
representative page sizes still require traces from the real Room pipeline.

## Wire version gap

A disposable Supabase/PostgREST run with a signed account token accepted a
create and two updates and returned versions `[1, 1, 2]`. The pull delivered
all three document states without `serverVersion` in `data`. The SQL parity
test independently checks the create's stored version 0 and the latest
stored version 2. `SyncEngineWireMapper.toEngineEvent` uses
`data.serverVersion` when present and otherwise uses 0.

`RoomSyncSettlement.settleAccepted` persists the positive push response
version into the same shadow guarded by the pull confirmation. A real later
update can therefore leave the application's document current while the
confirmation returns `Superseded` and leaves an older confirmed shadow.
The pre-cutover proof needs a comparable version for push and pull, with
defined behavior for replay of existing versionless events. That is a
separate protocol change from the Room adapter and SQL parity work. The
existing push-version issue records the historical form of this discrepancy.
[Push version history](https://github.com/gazon1/sing/issues/207)

## Reproduce the evidence

```bash
./gw :shared:jvmTest -Ptest.tags=slow --tests '*RoomSync*' -Pcoverage.enabled=false
bash scripts/test-sync-database.sh
```

The JVM pull measurement compares 1, 50 and 100 Note events on file-backed
Room with confirmation storage enabled and with the confirmation interaction
omitted in the measurement baseline. It records SQLite statement executions,
writer lock acquisition time, transaction duration and pull duration with
and without a concurrent local writer. The page arrives in process so the
timing measures the client pull pipeline and its storage, independent of
network latency. The restart test closes and reopens the local database
between Apply and confirmation.

## Pre-cutover coverage map

| Legacy scenarios | Consumer proof and cutover follow-up |
|---|---|
| Enqueue rollback, claims, marker ownership and late settlement | `RoomSyncStorageTest` and the Android adapter exercise cover Room transactions. Legacy retry, backoff, abandoned claims and outbox restart scenarios remain in the legacy suites pending equivalence against the released engine. |
| Same document in different scopes, account-level profiles, profile deletion and owner switch | `RoomLeaseLivenessTest`, `RoomSyncConfirmPulledDocumentLeaseTest`, `RoomSyncCursorStoreTest` and `AppSyncEventApplierScopeIsolationTest` exercise the application boundaries. Re-run account-switch, ownership-transfer and profile lifecycle carriers through the new composition during cutover. |
| Crash before Apply, after Apply or before cursor commit, dirty page and unreadable event | `RoomSyncPullContractTest` closes and reopens the database after the note write and before confirmation. The released pull policy has its own classification tests. Legacy replay, shelf recovery, unknown-field and profile tombstone carriers remain in the post-cutover suite for application data semantics. |
| Request identity, mixed outcomes, malformed responses and transport replay | `AccountBoundSyncSessionSourceTest` uses account-switch barriers. `KtorSyncSessionRpcTest` checks the bearer header. `SupabaseSyncTransportTest` covers malformed patch identities. `PostgrestAuthorizationIntegrationTest` exercises real JWT-backed writes and idempotent resubmission. The full engine retry and accounting path still needs a consumer test. |
| Migration history and legacy database contents | `RoomSyncStorageMigrationTest`, the JVM Room migration suite and `AndroidDatabaseUpgradeTest` retain their schema and populated-upgrade checks. |
| Device registration, capabilities, snapshots, app preferences and periodic scheduling | Keep the existing application suites. Those features remain outside the published storage and transport ports. Re-run the legacy carrier suites after wiring the replacement runtime. |
| Production DI, navigation and app synchronization triggers | Post-cutover composition and carrier checks belong with the runtime switch. |
