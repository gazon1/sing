---
title: "The sync core is two modules: a contract and an engine"
date: 2026-12-18
status: accepted
tags: ["sync", "architecture", "modules", "kmp"]
issue: 3747
---

# The sync core is two modules: a contract and an engine

## Context

The sync code has grown where nobody chose it to grow. Today it lives in three
places at once: forty-three files under `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/`,
four value types under `:core-domain`, and five Room entities and DAOs under
`:core-database`. The classes in those files reach across the boundary in both
directions. `SyncDocumentWriter` writes seven Sing feature models and reads seven
repositories. `SyncContract` derives the wire field lists from the serial
descriptors of those same models. `SyncRepositoryImpl` and `SyncRunner` read the
`AuthRepository` and resolve the active profile themselves.

The result is that "the sync engine" is not a thing you can name. There is no
module boundary to point at, no dependency graph to check, and no seam at which a
port could be substituted. `SyncRunner` is the closest thing to an engine, and it
cannot be exercised without the whole application: it reaches for the auth session,
for the profile, for the feature repositories and for the database at once.

The question this decision answers is a shape question, not an implementation one:
what is the reusable boundary of the sync core, and what does it depend on? The
answer has to be one that survives the change of transport, of storage and of
application, because that is the whole point of extracting it.

The failure mode to avoid is the obvious one: a module that claims to be reusable
but that imports the application's models anyway, and that only "works" because the
dependency graph was never written down. The second failure mode is the opposite
one: a boundary so abstract that it cannot hold the algorithms it is supposed to
own, so the algorithms stay behind and the module is an empty interface layer.

## Idea

- The reusable core is TWO modules, not one. A contract module that holds the
  vocabulary and the ports, and an engine module that holds the algorithms.
  One module for both would have to choose between depending on the application
  (to name its types) and depending on nothing (to stay reusable); splitting the
  question in two lets each module take the side it can hold.
- The contract is expressed in GENERIC documents, not in application models. A
  document is a document type, a document id and a field map of strings. The
  application keeps its own typed models; the engine only ever sees the generic
  shape. The mapping is the application's job and stays on the application's side.
- The engine is the ONLY owner of the sync cursor and of the in-flight claim. The
  application owns the settings a person can see — auto-sync on or off, the
  interval, the triggers, the last successful sync — because those are a user
  preference, not protocol state.
- Every side effect the engine performs goes through a port, and the ports are
  declared in the contract module. The database implements the storage ports
  against the tables that already exist; there is no schema migration and there is
  no second `AppDatabase`.
- The engine never chooses who it is syncing. It receives an opaque scope, and
  the application resolves the identity from the session. An engine that resolves
  its own identity is an engine that cannot be tested and cannot be reused.

## Decision

### The two modules

| Module | Holds | May depend on |
| --- | --- | --- |
| `:sync-contract` | the value types, the protocol DTOs, the port interfaces | the Kotlin standard library and `kotlinx.serialization` — nothing else |
| `:sync-engine` | the phases, the patch builder, the merge, the run loop | `:sync-contract` only |

The dependency graph is a chain: `:shared` → `:sync-engine` → `:sync-contract`.
`:core-database` implements the storage ports and therefore depends on
`:sync-contract`; it never depends on `:sync-engine`. `:core-domain` keeps the
four files that name Sing types.

### The generic document

`SyncDocument(documentType: String, documentId: String, fields: Map<String, SyncValue>)`
and `DocumentDescriptor(documentType: String, knownFields: Set<String>, writableFields: Set<String>)`.
The field values are strings, because the wire format is string-valued and the
engine must not learn Sing's type system to move a field. `DocType` — the Sing
document registry — stays in the application.

### The ports

`SyncTransport`, `SyncConnectionProbe`, `SyncProfileSnapshotSource`,
`SyncRemoteConfigSource`, `SyncDeviceRegistry`, `SyncStorage`,
`SyncCursorStore`, `SyncSeedSource`, `SyncDocumentCodec`. Each replaces a
concrete collaborator of today's code and names the one it replaces, so that the
mapping from the current implementation to the port is checkable by reading the
table rather than by reading the whole tree.

### Atomicity

The outbox and the shadow must move together or not at all. That is ONE port call
— `enqueueWithShadow(record, shadow)` — implemented by a single
`withTransaction` in `:core-database`. A design that exposes the two writes
separately would push the transaction into the engine, and the engine does not
own the database.

### The state split

The engine owns the LSN cursor (`SyncCursorStore`) and the delivery state of an
in-flight patch (`SyncStorage`). The application owns auto-sync, the interval,
the enabled triggers, the attachments setting and the time of the last successful
sync (`SyncPrefs`) — the last one because it is shown to the user.

### What stays in `:shared`

`SyncDocumentWriter`, `SyncContract`, `SyncBootstrapper`, `SeedContributor` and
`SeedPlanner`, `DocType`, the handler registry and the per-type handlers,
`SyncWorkScheduler`, the sync UI and settings screens, `SyncDiModule`, and the
device registry and registration service. All of them name Sing things.

### The gates for the new modules

`:sync-contract` and `:sync-engine` each get `verifyDependencyBoundary` and
`checkKotlinAbi`, following the `:mvi` pattern that the reusable MVI runtime
already established. A module-graph architecture test asserts that the contract
depends on nothing but the standard library and the engine depends only on the
contract. The existing sync allowlist gate stays as it is.

### What this decision does not do

No production code is moved by this decision. It is the boundary and the
dependency graph, written down and reviewable, so that the move — when it comes —
is a mechanical, revertible sequence of commits rather than a rewrite.

## Rationale

**Two modules, because the vocabulary and the algorithms have different
dependencies.** The vocabulary — the document shape, the protocol DTOs, the ports
— depends on nothing. The algorithms — the phases, the merge — depend only on the
vocabulary. A single module would have to be either generic and thin (and the
algorithms would stay in `:shared`) or rich and application-aware (and it would
not be reusable). Splitting at that line puts the dependency graph in the shape
the reuse requires.

**Generic documents, because the engine's job is movement, not meaning.** The
engine pulls a document and pushes a document. Which fields a note has and which
of them a user may write is the application's knowledge. If the engine knew it,
the engine would name `Note` and `Task`, and the module would be a piece of the
Sing application with a library-shaped name.

**One transaction at the port, because atomicity is a property of the storage.**
The engine decides WHEN a patch and its shadow are written together; the
database decides HOW. A port method that takes both objects and promises
togetherness keeps that knowledge where the transaction lives.

**The cursor belongs to the engine, the preferences belong to the application.**
The cursor is protocol state: the engine's position in the log, meaningless
outside it. Auto-sync, the interval and the last successful sync are things a
person set or sees; they survive a protocol change and they are the
application's to keep.

**An opaque scope, because identity is not the engine's to choose.** The engine
reads the session's identity through a port and is handed a scope it does not
interpret. This is also why the "empty profile id" problem has to be solved at
the Sing adapter rather than inside the engine: the engine has no way to know
what an empty profile id means, and it must not guess.

**The gates come with the modules, not after them.** The `:mvi` module is the
proof: a reusable module in this repository passes `verifyDependencyBoundary` and
`checkKotlinAbi` from the day it is created. A new module that is reusable in
name only would fail those gates on its first day.

## Consequences

- The reusable boundary of the sync core is written down before any of it moves,
  and the dependency graph is reviewable as a document.
- The move, when it comes, is mechanical: files go to a named module, and the
  dependency graph is the thing that must stay true afterwards.
- No schema migration is needed: `:core-database` implements the storage ports
  against the tables that already exist, and there is still one `AppDatabase`.
- The generic document shape is a commitment: once the engine speaks it, changing
  it is a change to the contract, and the contract is where the fields of the
  wire are written down.
- The application keeps its typed models and its typed handlers. Nothing about
  `Note` or `Task` has to change for the engine to be reusable.
- The gates for the two new modules are named in advance, so the extraction
  cannot quietly widen its own dependencies.
- Nothing in this decision changes behaviour. The audit that produced the file
  inventory, the dependency diagram and the file-by-file disposition is in
  `docs/architecture/sync-module-boundary.md`.

## Links

- #3747 (this decision)
- `docs/architecture/sync-module-boundary.md` — the audited state, the target
  dependency graph, the public contracts and the file-by-file disposition
- `docs/architecture/sync.md` — how sync works today
- `docs/architecture/mvi-library-boundary.md` — the reusable-module pattern the
  new modules follow
- `mvi/src/commonMain/kotlin/com/singularity/todo/core/ui/` — the existing
  reusable MVI runtime, and the proof that a reusable module is possible here
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/` — the code this
  decision describes
