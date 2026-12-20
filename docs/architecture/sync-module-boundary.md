# The sync module boundary

> **Reference, not a procedure.** This is the design the extraction of the sync core
> is built against. It describes the boundary as it is decided here; the code still
> lives in `:shared`, and it moves when the extraction issues move it. A document that
> has to be re-read after every refactor is in the wrong place — procedures belong in
> `.agents/skills/`.
>
> Issue #3747. The decision this document records is in
> `docs/decisions/2026-12-18-the-sync-core-is-two-modules.md`.

## What this file is

The sync implementation is not reusable yet. The engine, the Supabase transport,
the Room persistence, the Sing document mapping and the Koin wiring are interleaved
in `:shared`, and the pieces that could be lifted out are held in place by types
that belong to the application:

- `SyncDocumentWriter` imports seven Sing feature repositories and models;
- `SyncContract` imports those same models to derive its field lists, and owns
  the Sing document and capability sets;
- `SyncRunner` and `SyncRepositoryImpl` depend on `AuthRepository`, and the scope
  of a sync run is the **active Sing profile**;
- `SyncApiClient` mixes four unrelated concerns behind one interface;
- `SyncState` mixes the engine's cursor with the user's preferences.

This document decides where each of those goes, what the boundary looks like from
the outside, and which gates keep it there. **No production code moves in this
issue.** The document is the plan; the moves are separate issues, each of which
must keep the build green on its own.

## The audited state

Fifty-two files hold the sync implementation today:

| Where | Files | Lines |
|---|---|---|
| `:shared` — `core/sync/**` | 43 | ~6 900 |
| `:core-domain` — `core/sync/**` | 4 (`DocType`, `Hlc`, `SyncTrigger`, `SyncableEntity`) | ~200 |
| `:core-database` — `core/sync/**` | 5 (`RemoteConfig`, `SyncDeadLetter`, `SyncOutbox`, `SyncShadow`, `SyncStateEntity`) | ~600 |

Three of them are the reason the core cannot be lifted out as it stands:

| Class | What it reaches for |
|---|---|
| `SyncDocumentWriter` | seven feature repositories and models (`Note`, `Task`, `Project`, `Tag`, `TagGroup`, `TimeEntry`, `ProfileDocument`) |
| `SyncContract` | the same models, to derive the wire and server field lists from their serial descriptors |
| `SyncRepositoryImpl` / `SyncRunner` | `AuthRepository`, and the active profile for the scope |

## The target

Two new modules, and no more:

| Module | Holds | Depends on |
|---|---|---|
| `:sync-contract` | value types, protocol DTOs and ports. No application types, no framework types. | nothing but the Kotlin standard library and `kotlinx.serialization` |
| `:sync-engine` | the orchestration and the algorithms: phases, patch building, merge, the run loop. | `:sync-contract` |

Neither a `:sync-room` nor a `:sync-supabase` module is proposed. The persistence
adapter is `:core-database` (it already owns the tables), and the transport is not
yet a module of its own: the Supabase client is one implementation of one port,
and a module that holds one implementation is a module that holds a decision.

### The dependency diagram

Every production module of the repository, and the direction each dependency is
allowed to take. An arrow points **from** the dependent **to** the dependency.

```
            ┌──────────────────────────────────────────────┐
            │                 :shared                      │  the Sing composition root
            │  (documents, handlers, settings, UI, DI)     │
            └───┬───────────┬───────────────┬──────────┬───┘
                │           │               │          │
                │           │               │          └──► :core-database ──► Room
                │           │               │
                │           │               └────────────► :core-domain
                │           │
                │           └────────────────────────────► :mvi
                │
                └────────────────────────────────────────► :sync-engine ──► :sync-contract
                                                                   │
                                 :core-database ────────────────────┘

  allowed direction          forbidden direction
  ─────────────────          ──────────────────
  :shared        → :core-*    :core-*       → :shared
  :shared        → :sync-*    :sync-*       → :core-domain
  :sync-engine   → :sync-contract           :sync-*       → :core-database
  :core-database → :core-domain             :sync-*       → Room / Compose / Koin
  :sync-contract → (nothing)                 :sync-contract → :shared
```

The rules the diagram encodes:

1. **No cycle.** `:sync-contract` and `:sync-engine` sit below `:shared` and
   beside `:core-domain`; nothing in the reusable core points back up.
2. **No framework in the reusable core.** No Room, no Compose, no Koin, no
   Supabase SDK, no `AuthRepository`, no Sing feature package below the line.
3. **One database.** `:core-database` keeps the one `AppDatabase` and the tables
   it already has. The extraction adds no second database and no migration.
4. **The application owns the composition.** `:shared` wires the ports to the
   implementations, and it is the only module that knows what a Sing profile is.

## The public contracts (`:sync-contract`)

### The generic document

The engine must not know what a task is. It receives a document as an opaque
value and a descriptor of what may be done with it:

```kotlin
data class SyncDocument(
    val documentType: String,   // the stable string key — NOT Sing's DocType
    val documentId: String,
    val fields: Map<String, SyncValue>,
)

data class DocumentDescriptor(
    val documentType: String,
    val knownFields: Set<String>,    // every field the type has
    val writableFields: Set<String>, // the fields a device may write (server-owned fields excluded)
)
```

Two rules make this work:

- **The type key is a stable string.** Sing's `DocType` registry stays in `:shared`
  and keeps its own enum-to-key mapping. The engine compares string keys and
  never sees the enum, so a new Sing document type is an application change and
  not a library change.
- **The field lists are derived by the host, not by the engine.** `SyncContract`
  already derives the wire and server field lists from the models' serial
  descriptors. That derivation stays in `:shared`; the engine receives the two
  sets of names and nothing else.

`SyncValue` is the engine's own value type — the pieces of a field that the
engine has to reason about (a string, a number, a boolean, a list of strings,
absent). It is deliberately not `JsonElement`: the engine must not be coupled
to the wire format, and a format change must not reach the library's API.

### The scope

`SyncScope` (owner + profile) and `SyncIdentity` (the flat form that fits in a
primary key) move to `:sync-contract`. They are value types with no framework
in them, and both halves are validated on construction.

**The engine never chooses a scope.** It is given one at construction and it
carries it; it reads no profile repository and it has no account id parameter on
any of its methods. The server identity stays derived from the authenticated
session — the transport is authenticated, and the engine cannot ask the
transport to act as somebody else, because there is no argument in which to say
so. The empty profile id's account-scope meaning is resolved at the **Sing
adapter boundary**: the application resolves the active profile to a scope and
hands the engine an opaque one.

### The ports

| Port | Replaces | Called by |
|---|---|---|
| `SyncTransport` | the push and pull half of `SyncApiClient` | the engine |
| `SyncConnectionProbe` | `SyncApiClient.testConnection` | the engine, the app |
| `SyncProfileSnapshotSource` | `SyncApiClient.getProfileSnapshot` | the app |
| `SyncRemoteConfigSource` | `SyncApiClient.getRemoteConfig` | the app |
| `SyncDeviceRegistry` | the device half of `DeviceRegistry` and `DeviceRegistrationService` | the app |
| `SyncStorage` | the outbox, shadow and dead-letter DAOs | the engine |
| `SyncCursorStore` | the cursor half of `SyncStateRepository` | the engine |
| `SyncSeedSource` | `SeedContributor` and `SeedPlanner` | the app |
| `SyncDocumentCodec` | the wire format of a document | the engine, through the transport |

`SyncApiClient` today is five of these in one interface. Splitting it is what lets
the engine depend on a transport without depending on a device registry, and it is
the difference between "the engine is reusable" and "the engine is reusable by
another application that happens to have a device registry".

### The protocol DTOs and the patch types

`SyncEvent`, `DeltaPatch`, `BatchPushRequest`, `BatchPushResponse`,
`SyncEventsPage`, `SyncStatus`, `HlcTimestamp` and the HLC clock move to
`:sync-contract`. They are the wire's own vocabulary, they carry no application
type, and the transport and the engine both need them.

The **schema** of those DTOs is a separate matter: the JSON protocol is what
the product speaks today, and the Protobuf contract is what it will speak
(#3753, #3754, #3755). The migration is not part of the extraction — see
"What this issue does not do".

## The engine (`:sync-engine`)

The engine holds the algorithms and nothing else:

- the phases — push, pull, and the order they run in;
- the patch builder — which fields a patch carries, given the descriptor and the
  shadow;
- the merge — how a remote document and a local one are combined;
- the run loop — the runner and the coordinator, including the single-flight
  behaviour and the periodic trigger.

The engine owns no clock, no database and no transport: the clock comes from
`kotlin.time.Clock`, the storage from the `SyncStorage` port, the transport from
the `SyncTransport` port. Every one of them is a parameter, so the engine's own
tests need no device, no database and no server — they need fakes, and the
repository has fakes for exactly that.

## The persistence adapter (`:core-database`)

`:core-database` keeps the tables it already has and implements the storage port
against them:

| Table | Entity | What the port exposes |
|---|---|---|
| `sync_outbox` | `SyncOutboxEntity` | `OutboxRecord` — a pending patch, its scope, its attempts and its backoff |
| `sync_shadow` | `SyncShadowEntity` | `ShadowRecord` — the confirmed state and the in-flight state of one document |
| `sync_dead_letter` | `SyncDeadLetterEntity` | `DeadLetterRecord` — a patch that exhausted its attempts |
| `sync_state` | `SyncStateEntity` | the cursor (see the state split below) |

The Room types do not cross the port. The library's records are plain values in
`:sync-contract`, and the adapter maps them to the entities — which is what
keeps Room out of the reusable core and what makes the storage port testable
without a database.

### The transaction boundary

**The enqueue and the shadow update are one transaction, and they stay that way.**
The invariant is: a local mutation cannot leave an in-flight shadow without its
outbox row, or an outbox row without the shadow that describes it.

The port therefore exposes one operation, not two:

```kotlin
suspend fun enqueueWithShadow(record: OutboxRecord, shadow: ShadowRecord): Result<Unit>
```

and the adapter implements it with a single `withTransaction` over the one
`AppDatabase`. The library never sees two writes, so it cannot get the pair out
of step, and the atomicity is a property of the adapter rather than a convention
the callers have to remember.

The pull side keeps its own ordering: a remote document is applied and the cursor
is advanced in the same transaction, so a crash between the two cannot replay a
page that was already applied.

**No schema migration.** The tables, their columns, their indices and their
primary keys are what they are today; the extraction moves the code that reads
and writes them and changes no DDL.

## The application stays (`:shared`)

These stay in the application, and the reason is the same in every case: they
know what a Sing document is.

| Class | Why it stays |
|---|---|
| `SyncDocumentWriter` | it reads and writes the seven Sing feature models; the mapping is the application's |
| `SyncContract` | it owns the Sing document and capability sets and derives the field lists from the Sing models |
| `SyncBootstrapper` | it seeds the application from the server's snapshot |
| `SeedContributor` and `SeedPlanner` | the application's seed contributors are Sing features |
| `DocType` | the Sing document registry |
| `HandlerRegistry` and the per-type handlers | the handlers are per Sing document type |
| `SyncWorkScheduler`, the UI, the settings screens | application surfaces |
| `SyncDiModule` | the composition root's wiring |
| `DeviceRegistry` and `DeviceRegistrationService` | the device is the application's device |

## The state split

`SyncState` today holds two different kinds of fact, and the split is by owner,
not by table:

| Fact | Owner | Port |
|---|---|---|
| the LSN cursor — where the pull left off | the engine | `SyncCursorStore` |
| the delivery state of an in-flight patch | the engine | `SyncStorage` (the outbox's claim token) |
| auto-sync on or off | the application | `SyncPrefs` |
| the scheduled interval | the application | `SyncPrefs` |
| the enabled triggers | the application | `SyncPrefs` |
| the attachments setting | the application | `SyncPrefs` |
| the time of the last successful sync | the application — it is shown to the user | `SyncPrefs` |

The cursor is engine state because the engine advances it and nothing else does;
the preferences are application state because the user sets them and the engine
never writes them. `SyncStateRepository` is split accordingly: the LSN moves to
`SyncCursorStore` (backed by the same `sync_state` table), the rest stays in
`SyncPrefs`.

## The file-by-file disposition

Every current sync file, and where it goes. Nothing is deleted: the rows say
where the class ends up.

Legend: **C** = `:sync-contract`, **E** = `:sync-engine`, **D** = persistence
adapter (`:core-database`), **T** = transport adapter (`:shared`, implementing a
port), **A** = stays in the application (`:shared`).

### `:core-domain` (4 files)

| File | Goes to | Note |
|---|---|---|
| `core/sync/Hlc.kt` | C | the HLC value types and the clock interface — pure |
| `core/sync/DocType.kt` | A | the Sing document registry; it names Sing types |
| `core/sync/SyncableEntity.kt` | A | the application's row contract; the engine's document is a different thing |
| `core/sync/SyncTrigger.kt` | A | the application's trigger vocabulary |

### `:core-database` (5 files)

| File | Goes to | Note |
|---|---|---|
| `core/sync/SyncOutbox.kt` | D | the entity and DAO stay; the adapter implements `SyncStorage` |
| `core/sync/SyncShadow.kt` | D | the entity and DAO stay; the shadow is the engine's `ShadowRecord` on the wire |
| `core/sync/SyncDeadLetter.kt` | D | the entity and DAO stay |
| `core/sync/SyncStateEntity.kt` | D | the entity and DAO stay; the cursor is read through `SyncCursorStore` |
| `core/sync/RemoteConfig.kt` | A | the remote configuration is the application's |

### `:shared` (43 files)

| File | Goes to | Note |
|---|---|---|
| `Hlc.kt` | C | with the core-domain copy |
| `HlcFactory.kt` | C | the factory; the node id is injected, not read |
| `HlcStore.kt` | C | the port, plus the app's implementation |
| `SyncStatus.kt` | C | the wire's status vocabulary |
| `SyncWire.kt` | C | the wire DTOs: `SyncEvent`, `DeltaPatch`, the batch types |
| `SyncProtocol.kt` | C | the protocol DTOs and their version numbers |
| `SyncRpc.kt` | C | the RPC request and response shapes |
| `SyncRpcFailure.kt` | C | the failure vocabulary |
| `SyncFormEvent.kt` | C | the form of an event on the wire |
| `SyncIdentity.kt` | C | `SyncScope`, `SyncIdentity` |
| `SyncOutbox.kt` | C | `OutboxRecord` — the library's record, not the entity |
| `SyncShadow.kt` | C | `ShadowRecord` |
| `SyncDeadLetter.kt` | C | `DeadLetterRecord` |
| `SyncStateEntity.kt` | C | the cursor record |
| `SyncApi.kt` | C | split into the ports of the table above |
| `SyncEngine.kt` | E | the phases and the enqueue path |
| `PushPhase.kt` | E | the push phase |
| `PullPhase.kt` | E | the pull phase |
| `PullEventHandler.kt` | E | the application of one event; the per-type part stays in the app |
| `SyncPatchBuilder.kt` | E | the patch algorithm |
| `DocumentMerge.kt` | E | the merge algorithm |
| `SyncRunner.kt` | E | the run loop; the `AuthRepository` dependency goes to the app adapter |
| `SyncCoordinator.kt` | E | the single-flight coordinator |
| `SyncRepository.kt` | E | the engine's facade; the app keeps an app-facing repository |
| `SyncRepositoryImpl.kt` | E | the implementation, minus the `AuthRepository` |
| `SyncStateRepository.kt` | E | split: the cursor becomes `SyncCursorStore` |
| `SyncPrefs.kt` | A | the application's preferences — they stay where they are |
| `SyncContract.kt` | A | it names the Sing models; the engine sees the derived lists |
| `SyncDocumentWriter.kt` | A | the Sing document mapping |
| `SyncBootstrapper.kt` | A | the application's bootstrap |
| `HandlerRegistry.kt` | A | the per-type handler registry |
| `SeedContributor.kt` | A | the application's seed contributors |
| `SeedPlanner.kt` | A | the application's seed plan |
| `SyncPeriodicTrigger.kt` | E | the trigger port; the app's implementation stays in the app |
| `DelayLoopSyncPeriodicTrigger.kt` | A | the application's scheduler |
| `SyncPhaseReporter.kt` | E | the engine's progress reporting; the app's UI listens to it |
| `DeviceIdProvider.kt` | A | the application's device |
| `DeviceRegistry.kt` | A | the application's device registry |
| `DeviceRegistrationService.kt` | A | the application's registration |
| `RemoteConfig.kt` | A | the remote configuration is the application's |
| `RemoteConfigRepositoryImpl.kt` | A | the remote configuration's storage |
| `ConnectionResult.kt` | C | the result of the connection probe |
| `OutboxService.kt` | E | the outbox algorithm; the writes go through `SyncStorage` |
| `PostgrestSyncRpc.kt` | T | the Supabase transport implementation |
| `SupabaseSyncApiClient.kt` | T | the transport implementation of the ports |
| `SyncAuthBridge.kt` | A | the application's session |
| `AttachmentSyncStage.kt` | A | the application's attachments |
| `SqlBindChunk.kt` | T | the transport's SQL binding |
| `work/SyncWorkScheduler.kt` | A | the application's work scheduler |

## The gates

The boundary is a claim, and a claim nobody checks is a comment. These are the
checks that keep it true, and where each of them lives:

| Gate | Lives in | What it proves |
|---|---|---|
| `:sync-contract:verifyDependencyBoundary` | the new module | the contract reaches no Room, no Compose, no Koin, no Supabase SDK and no feature package |
| `:sync-engine:verifyDependencyBoundary` | the new module | the engine reaches `:sync-contract` and nothing of the application |
| `:sync-contract:checkKotlinAbi` | the new module | the public API of the contract is the one the API dump records — a change to it is a decision |
| the module-graph test in `:shared/src/jvmTest/.../arch/` | the architecture suite | no cycle: `:sync-contract` and `:sync-engine` do not point back at `:shared`, `:core-domain` or `:core-database` |
| the sync allowlist gate | `scripts/check-sync-allowlist-regenerated.py` | the server's field allowlist still matches the derived field lists — it stays until the migration proves it can go |
| the sync suite in `:shared` | the existing tests | the behaviour is unchanged by the move; the tests move with the code |

The boundary checks are the `:mvi` pattern, not a new invention: `:mvi` already
has `verifyDependencyBoundary` and `checkKotlinAbi`, and the sync modules would
carry the same two shapes.

The engine's own tests live in `:sync-engine/src/commonTest` and need no
device, no database and no server — that is the point of the ports, and it is
what makes the core testable at the speed the core deserves.

## What this issue does not do

- **No production code moves.** This document is the plan; the moves are
  separate issues, each of which keeps the build green on its own.
- **No JSON-to-Protobuf migration is bundled in.** The transport keeps speaking
  JSON until the Protobuf contract lands (#3755) and the migration is done as its
  own change.
- **No second database, and no migration merely for the extraction.**
- **No second sync engine, and no second DI framework.**
- **No change to the server identity rule**: the identity comes from the session,
  and the engine has no argument in which to say otherwise.
