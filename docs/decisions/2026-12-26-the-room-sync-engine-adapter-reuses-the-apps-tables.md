---
title: "The Room sync-engine adapter reuses the app's tables and incarnation rows"
date: 2026-12-26
status: accepted
tags: [sync, storage, room, adapter, lease]
epic: "#3744"
issue: "#3750"
---

# The Room sync-engine adapter reuses the app's tables and incarnation rows

> Execution record for #3750 and #4019. #4004 brought the published Sync Engine artifacts into the
> build; this entry records the shape of the consumer adapter that implements their storage ports in
> `:core-database`, and why it needed no schema change and no new table of its own.

## Context

The Sync Engine is published as a reusable library: it owns the push and pull cycles, and the
consumer owns the storage. Its storage ports are `SyncStorage` (the scoped outbox, the shadow, the
dead-letter shelf) and `SyncCursorStore` (the position the pull resumes from, paired with the lease
of the scope incarnation it belongs to).

Sing already has all of that: `AppDatabase` owns `sync_outbox`, `sync_shadow`, `sync_dead_letter`
and `sync_state`, with the owner and profile filters, the claim tokens, the stale-settlement guards
and the migrations. What it did not have was the engine's vocabulary.

Two constraints shaped the work:

- **No schema change.** #3750 allows a schema change only with a separate finding, migration plan
  and issue. The adapter had to fit the tables that exist.
- **No duplicated contract.** The adapter implements the released `SyncStorage` and
  `SyncCursorStore`; it does not copy their types and does not define a parallel interface.

## Idea

Implement the ports over the tables, the DAOs and the transactions the app already uses, and let the
two questions the contract asks the consumer — "is this lease still live?" and "where does this
document's confirmed state belong?" — be answered by data the database already keeps.

## Decision

1. **The adapter lives in `:core-database`, next to the DAOs it calls.**
   `com.singularity.todo.core.sync.engine` holds `RoomSyncStorage`, `RoomSyncCursorStore`,
   `RoomSyncSettlement`, `SyncScopeLeaseIssuer`, `RoomSyncScopeLease`, `SyncEngineCodec` and
   `SyncDocumentScopeResolver`. The module depends inward on the published `:sync-contract`
   artifact and on nothing else new; the reusable library never learns about Room.
   `RoomSyncStorage` is the port and its scopes; `RoomSyncSettlement` is what happens to a row
   after the server has answered. The two are separate because their guards are separate: the
   port asks "which scope, which lease, which transaction" and the settlement asks "which
   ending — promoted, retried, shelved" — and a class that answered both was a class whose
   every function had a caller and no summary.
2. **The lease is the incarnation token, and nothing else.**
   The lease is a data class of the account's `sync_owner_incarnations.token` and the profile's
   `profile_incarnations.token`. An account switch rotates the owner token, a profile that is
   recreated gets a new profile token, and a deleted profile takes its incarnation row with it — so
   the rows that already answer "which incarnation is this?" answer the lease question without a new
   table and without a new column. The engine compares leases by value, so the lease has to be a
   value: two representations of one incarnation compare equal, and two incarnations do not.
   The lease is therefore not derivable from the scope: a lease built only from the scope would
   compare equal for a profile that was deleted and recreated, which is the one case the lease
   exists to catch.
   A lease speaks for the scope it was minted for and for nothing else. The account scope of the
   same owner is the one other scope it covers — it shares the owner incarnation and has no profile
   incarnation of its own. Another profile of the same owner is a different incarnation: the lease
   carries no token for it, so the fact that its row exists says nothing about whether this lease is
   valid for it, and `requireLive` refuses a scope the lease was not minted for.
3. **The lease is verified inside the write transaction.**
   Every mutation checks the lease in the same Room transaction as the write it guards. A check
   outside the transaction leaves a window in which the profile is deleted and the write lands
   anyway.
4. **The engine's payloads are enveloped, and the columns stay the app's.**
   The outbox, the shadow and the shelf already carry a payload, and the app's own sync path writes
   a different shape into it. The adapter writes a JSON envelope with a marker key
   (`syncEnginePatch`, `syncEngineFields`, `syncEngineValue`) and checks the marker on the way
   in: a column that does not carry the marker is not the adapter's payload, and the adapter reads
   it as absent rather than as something it wrote. The cost is deliberate and temporary: the two
   paths do not read each other's rows until #3751 decides which one owns the tables.
5. **The confirmed state of a pulled document is written conditionally.**
   `SyncShadowDao.confirmPulled` updates the row only when the stored `server_version` is not
   newer than the incoming one, and it touches the confirmed columns only: the in-flight marker and
   the in-flight fields are left alone, because a pull confirmation moves the confirmed state only.
   The check and the write are one statement, so a confirmation that arrives while another one is
   being written cannot read an old version and write an old version over a new one. A document the
   device never pushed has no shadow yet, so the row is inserted with `INSERT OR IGNORE` and the
   caller reads the row back to find out which of the two happened.
   These two statements live in `SyncShadowPullQueries`, a parent interface of `SyncShadowDao`, and
   not in the shadow's DAO itself: the DAO is read by the whole application, and every statement it
   declares is a promise the whole application holds. The parent interface is the shape
   `SyncLifetimeQueries` already uses.
6. **The document's scope is resolved by the consumer, not derived from the pull.**
   `SyncDocumentScopeResolver` maps a document type to the scope its confirmed state belongs to.
   An account-scoped document belongs to the account even when the pull runs in another profile, and
   the adapter never derives that from the active profile of the UI.
   The mapping answers which scope a document belongs to; the boundary of the write is the
   adapter's own, and it is drawn the same way everywhere the adapter writes: a cycle may write
   into its own scope or into the account scope of its owner, and into nothing else. A mapping that
   names another profile of the same owner is refused — the lease carries the incarnation of the
   profile the cycle runs in, and says nothing about the incarnation of the other profiles, so a
   profile deleted and recreated behind the cycle's back would otherwise be written to under a
   lease that never spoke for it.
7. **The cursor is the app's `sync_state` row, and the lease guards its commit.**
   The contract's cursor is opaque text and the app's position is a log sequence number, so the
   number is written as its decimal text. `capture` pairs the position with the lease of the live
   incarnation — including the case of a scope that has no cursor yet, because a cycle without a
   lease would make every write of the cycle look stale — and `commit` moves the position only
   while that lease is live.
8. **The adapter is not wired into the app yet.**
   #3750 is the persistence adapter, and it is explicitly not the composition: the transport, the
   auth binding, the document mapping and the DI belong to #4001, #3988 and #3751. Until #3751
   binds the engine to the app, the two adapters are two implementations of the same job and neither
   is the one the app runs. The two classes therefore carry an exemption row in the unwired-surface
   gate, scoped to the file the row names.

## Rationale

The tables the app already has answer every question the ports ask. The outbox is a scoped queue
with claim tokens, the shadow is a scoped record of what the server holds, the shelf is a scoped
dead-letter set, and `sync_state` is a scoped position. The alternative — new tables for the
engine — would have meant a schema change, a migration plan and a second copy of every scope filter
and every guard, for a component that is not yet the one the app runs.

The lease is the part that could have gone wrong in two directions. Deriving it from the scope would
have made it worthless: a deleted and recreated profile would produce an equal lease, and the guard
would pass exactly when it must fail. Adding a lease table would have been honest but would have
been a schema change for a question the incarnation rows already answer. Using the incarnation
tokens is the third option, and it has the property that matters: the token changes exactly when the
incarnation does.

The envelope is the price of not changing the schema, and it is a price worth paying for a while:
the two paths write different shapes into the same columns, and a marker key is what keeps them from
mistaking each other's rows for their own. The alternative — the app's path learning to read the
engine's payloads — would have made the composition issue decide the storage format, which is the
composition issue's job to do and not this one's.

The conditional write is what makes "an old pull cannot overwrite a newer confirmed state" a
property of the database rather than a property of the adapter's reading order. A read, a compare
and a write are three statements, and the window between them is where a delayed pull wins.

## Consequences

- `:core-database` implements the published `SyncStorage` and `SyncCursorStore` with no
  duplicated interface and no dependency of the library on Room.
- No table, column, index or migration changed: the exported schema of version 61 is the schema the
  adapter runs on, and a database written by version 60 opens, migrates and serves the adapter
  unchanged.
- The engine's rows are not readable by the app's own sync path, and the app's rows are not readable
  by the adapter. This is deliberate and temporary, and #3751 is the issue that ends it: whichever
  path wins, the envelope and the marker key go with it.
- `RoomSyncStorage` and `RoomSyncCursorStore` are referenced by tests only until #3751 binds
  them. Both carry a row in `scripts/find-unwired-surfaces-baseline.txt`, scoped to their file, so
  a same-named symbol elsewhere is still reported.
- The adapter writes the app's `sync_outbox`, `sync_shadow` and `sync_dead_letter` rows, so the
  two paths share one queue. That is safe while only one path runs, and it is the first thing
  #3751 has to look at.
- A cycle of a profile writes only into that profile's scope and into the account scope of its
  owner. The mapping of the document types and the scope of a record cannot widen that: a scope of
  another profile, or of another owner, is refused before anything is written.
- The lease of a cycle of a profile does not open the other profiles of its owner: a claim, a
  settlement, a shelving, a release and a cursor commit all name the scope they act on, and a lease
  minted for another scope is refused before the transaction writes anything.

## Links

- #4004 — the published artifacts; #3750 — the storage ports; #4019 — the inbound confirmation;
  #3751 — the composition; #3988 — the scope lease and the auth binding; #4001 — the transport.
- `docs/architecture/sync.md` — "The published Sync Engine": how the artifacts enter the build.
- `core-database/src/commonMain/kotlin/com/singularity/todo/core/sync/engine/` — the adapter.
