---
title: "The app composes the published sync engine, and the composition is the app's"
date: 2026-12-27
status: accepted
tags: [sync, engine, composition, adapters, facade]
epic: "#3744"
issue: "#3751"
---

# The app composes the published sync engine, and the composition is the app's

> Execution record for #3751. It fixes where the published Sync Engine is put together, which
> questions the application answers for it, and what the application keeps as its own.

## Context

The published Sync Engine is a library: it owns the cycles, the claims, the settlement, the
cursor and the outcomes, and it knows nothing about Room, about Supabase, about document
types or about who is signed in. Everything it needs from the application it asks for through
the contract's ports.

The application now has answers for most of those ports, each written by its own issue:

| Port | Answer | Issue |
|---|---|---|
| `SyncStorage` | `RoomSyncStorage` over the app's own tables | #3750 |
| `SyncCursorStore` | `RoomSyncCursorStore` over the app's `sync_state` | #3750 |
| `SyncTransport` | `SupabaseSyncTransport` over the app's own RPCs | #4001 |
| the session of a lease | `AccountBoundSyncSessionSource` | #3988 |

Four ports are still unanswered, and they are the ones the library cannot answer for
itself: which scope may the engine work on, what does an incoming event mean for this
application's documents, what does the engine's typed diagnostics say, and which clocks
does it measure with.

The answers that are missing are also the ones that must not be generic. A document type
is the application's own registry; an account is the application's own session; a
diagnostic event is the application's own log. A library that knew them would be a
library of one application.

And the parts that must not move are named in #3751 itself: the document registry and
the field allowlists, `SyncDocumentWriter` and the per-type pull handlers, the account
and profile selection, the auth integration, the device registry, the profile snapshot,
the connectivity probe, the remote config, the seed composition, the sync settings, the
scheduling policy and the Koin wiring. All of that is the application's, and all of it
stays where it is.

## Idea

The application answers the four remaining ports in its own vocabulary, and one
composition root puts the answers and the library together — once.

## Decision

1. **One composition root, and it is the app's.** `SyncEngineComposition` builds the
   storage, the cursor store, the transport, the applier, the scope provider, the
   diagnostics, the clocks, the push phase, the pull phase and the engine, and it is the
   only place that meets them. A second composition would be a second engine, and two
   engines writing one outbox is the one thing the cutover must never do.
2. **Every adapter is built once.** Each is a lazily built, kept property of the
   composition. That is not a style preference: the cursor store and the transport have
   to agree about the lease, and two instances of either would be two answers to "which
   incarnation is this".
3. **The scope is the application's own.** `AppSyncScopeProvider` translates the scope
   the app's sync path already publishes — the signed-in account and the active profile
   — into the engine's `SyncScope`. The engine asks for it more than once per
   cycle (v1.0.0 asks three times: before the cycle, at the start of the cycle's body
   and after the push) and compares the later answers with the first, so a profile that
   changes under a running cycle ends that cycle instead of being adopted by it. The
   application answers honestly every time it is asked, and the guarantee it owns is
   that every write of the cycle carries the scope the cycle was started with: the
   write path never resolves the active profile for itself. The delete is bound to the
   scope of the event as well, and it is refused rather than redirected when it would
   land in another namespace. The repositories resolve the owner of a row themselves,
   and the owner they resolve is the profile the device works in *now* - which is a
   reading, and a reading is a moment. So the namespace of the scope travels *into*
   the mutation: the delete names the owner its scope resolves to, and the row is found
   by that owner in the where clause - the delete either takes the row of the namespace
   it names or changes nothing. The lease is the
   other half of the capture: it is minted once, by the cursor store, together with the
   cursor, and it is never re-minted.
   A delete that **arrived** is not announced again: the namespace-bound delete changes
   the local state of the namespace and queues nothing - no outbox patch, and no
   tombstone for a profile - because the server already holds the delete and a patch
   queued on the way in would travel back as an echo of it under a new identity. The
   user's own delete is a different operation, and it still announces itself to the
   server, atomically with the change of the row.
   The delete of a profile additionally requires the row itself to confirm the account:
   the owner of the row must be exactly the account the delete names, and a row whose
   owner is not known confirms nothing - so it is refused, before the wipe.
4. **The applier is the application's own document registry.** `AppSyncEventApplier` knows
   the app's document types, refuses what this build cannot read, and writes through the
   app's own `SyncDocumentWriter` behind the narrow `PulledDocumentSink` port. The
   library's `ApplyOutcome` is the engine's vocabulary; the *meaning* of a failure is
   the application's: a document that does not decode is `Corrupt`, a document this
   build must not store is `Skipped`, and a write that did not happen is a
   `RetryableFailure`.
5. **The lease and the write are one transaction.** The contract asks for the lease to be
   verified in the same atomic boundary as the mutation it guards, and that is what the
   applier does: the liveness check and the write share one Room write transaction, and
   the app's nested unit of work joins it rather than opening its own. A lease that no
   longer holds leaves the state exactly as it was. A write that fails rolls that
   transaction back before the outcome is decided: the write path answers with a
   `Result`, and a `Result` that leaves the transaction block as a value would commit
   whatever the write had already stored. So the failure leaves the transaction as an
   exception, Room rolls the transaction back, and only then does the applier say what
   the failure means. An `Applied` event is therefore one that is committed, and a
   `RetryableFailure` is one that is not committed at all and can be offered again. A
   cancellation is not a failed write: it leaves as a cancellation and stays one.
6. **An event this build cannot read holds the cursor.** A newer protocol version, an
   unknown document type and an unknown event kind are all `Unsupported`, and a payload
   that is not a document is `Corrupt`. Every one of them holds the cursor at the last
   safe checkpoint: the server still holds the change, and nobody will send it again, so
   advancing would lose it.
7. **The diagnostics are observed, not interpreted.** `AppSyncDiagnostics` writes the
   engine's typed events down; the vocabulary is the engine's. `AppWallClock` and
   `AppMonotonicClock` are the app's clocks: the wall clock for the timestamps the engine
   persists, the monotonic one for the durations it measures and never persists. The
   composition builds them, so a caller of the composition cannot answer the engine's
   clock questions with the wrong clock.
8. **The facade is the app's face.** `SingSyncFacade` is the only thing feature code may
   talk to, and it answers in the app's words: `SingSyncOutcome` says whether a cycle
   found a scope, was absorbed by a running cycle, or ran — and `SingPushSummary` says
   what the push of that cycle did. The push summary of the facade is a type of its own
   rather than the legacy `PushSummary`, because the legacy type cannot say that a
   number is unknown: the engine does not back three of the numbers it carries — the
   claims it releases are not counted, and `lost` and `superseded` are not reported at
   all — so those three are `null` in the facade's summary. A missing metric is not a
   zero. The legacy `PushSummary` is left exactly as it is: the legacy runtime speaks
   it, and it stays in production until the cutover. The library's types stop at the
   facade. The composition publishes the
   facade and nothing else: the engine is a private detail of the composition root, so
   the published library's vocabulary cannot be reached around the facade. One
   composition holds one engine, one facade and one coordinator, built lazily and kept
   for the lifetime of the composition — the engine's cycle ids are unique within one
   engine, so a second engine over one outbox would mint the same ids and two cycles
   would look like one. The lazy build is safe under a parallel first call, so callers
   that arrive together are answered with one engine and one facade, not with one each.
   The ownership is per composition: two compositions hold two engines, and there is
   no global engine the app could reach around the composition root.
9. **The cutover is not done here.** The production entry point still runs the app's own
   runtime, because #3752 — the pre-cutover parity gate — has not passed. The
   composition therefore exists, is tested, and is not yet in the production graph; the
   composition root carries an exemption row in
   `scripts/find-unwired-surfaces-baseline.txt` until the switch.

## Rationale

- **Why not wire the composition into Koin now?** Because a composition in the graph that
  nothing calls is a second runtime waiting to be started: the cutover's rule is that
  exactly one production runtime owns the cycle, and a graph that holds an unused engine
  makes that rule a matter of discipline rather than of structure. The wiring and the
  switch are one step, and that step belongs after the parity gate.
- **Why does the application not freeze the scope for the length of a cycle?** Because
  the engine asks for the scope itself, and it compares the answers it gets: a scope
  that changes under a running cycle ends that cycle, and the engine says so in its
  diagnostics. An application that answered with a frozen scope would hide that
  change from the engine's own check, and the engine would keep pushing and pulling
  against a profile the user has already left. So the application answers honestly
  every time it is asked, and the guarantee it owns is that every write of the cycle
  carries the scope the cycle was started with and the lease captured with the cursor.
- **Why not reuse the app's own `PullEventHandler`?** It is the app's answer to the same
  question, but it is the answer in the *legacy* runtime's vocabulary: its outcomes are
  the app's own `ApplyOutcome`, and it reads the scope from a coroutine-context element
  the legacy pull phase installs. The published engine speaks the contract's outcomes and
  hands the scope and the lease to the applier as arguments. The two answers were kept
  apart on purpose: sharing one would have meant the legacy runtime's context leaking
  into the library's port.
- **Why is the delete of a pulled document bound to the scope of the event?** Because
  the lease and the namespace of a delete are two different questions, and only one of
  them is the lease's. The lease says that the incarnation of the scope is still the
  live one; it says nothing about which namespace the delete lands in. The repositories
  resolve the owner of a row themselves, and the owner they resolve is the profile the
  device works in *now* - so a cycle that kept running while the user moved to the
  other profile would delete in a namespace the event is not about, with a live lease
  in its hand. The ordinary documents are saved by the repositories' own guard: they
  delete with the current user id in the where clause and refuse a delete that matched
  no row. A **profile** document has no such guard - a profile is deleted by its id,
  and the content of the profile goes with it - so the binding has to be a property of
  the write path. So the delete carries the scope of the event, the write path compares
  the namespace that scope names with the namespace it writes into, and a delete that
  would land somewhere else is refused: nothing is deleted, the outcome is a
  `RetryableFailure`, and the event is offered again in the cycle of the scope it
  belongs to.
- **Which identity does that check compare against?** The live one. The app's cached
  identity (`ProfileAwareCurrentUser.scopedUserId`, `CurrentUser.userId`) is a
  `StateFlow` that is seeded at construction and corrected by a collector that runs
  asynchronously, so right after a profile or account switch it still reports the
  *previous* identity - up to one dispatch late (ADR `2026-10-04-derived-identity-flows`).
  A sync cycle is exactly where that lag matters: the check would otherwise compare the
  scope with a namespace the device has already left, and let the delete of an old
  scope go ahead. So the check reads the live derivations - `liveScopedUserId` for an
  ordinary document and `liveLocalUserId` for an account-scoped one - which answer with
  the truth at the moment they are read. That read is not an atomic one: the identity
  lives in the process and not in the database, which is the very reason the namespace
  has to travel into the mutation as well. The check stays what it is - the early
  refusal of a delete this device has no business making - and the mutation stays the
  guarantee.
- **Why does the namespace travel into the mutation, and not only into the check?**
  Because a check is a *reading*, and a reading is a moment: between the comparison of
  the scope with the identity of the device and the mutation that follows it, the
  profile can change - and then the mutation lands in the namespace the device works
  in *now*, which takes a row of another profile away while the event is reported as
  applied. Neither the transaction nor the lease closes that window: a transaction is
  about the database and the identity that decides the namespace lives in the process,
  and the lease says that the incarnation of the scope is still the live one - which a
  profile switch does not have to invalidate. So the delete names the owner its scope
  resolves to, and the row is found by that owner in the where clause: the delete
  either takes the row of the namespace it names or changes nothing, and a delete that
  matched no row is refused rather than reported as applied. The check that is left is
  the early refusal - this device does not write into that namespace at all - and it is
  a refusal, never a redirection.
- **Why is the applier behind a narrow port instead of taking the writer?** The writer
  knows about seven repositories. A test of the applier should not have to build seven of
  them to find out what the applier decided, and the port says exactly what the applier
  needs: the app's write path, narrowed.
- **Why does the facade translate the counts rather than pass them through?** Because the
  library's summaries are the library's: `accepted`, `retried`, `deadLettered` are the
  engine's words for what the engine did, and the app's own words for the same facts are
  `succeeded`, `failed`, `discarded`. A feature screen that learned the library's
  vocabulary would be coupled to a version of the library the app does not own.
- **Why does the facade have a push summary of its own?** Because the legacy
  `PushSummary` cannot carry an unknown: every count in it is an `Int`, and a zero in
  it is a claim - *nothing was lost*, *nothing is pending*. The engine does not back
  three of those claims: it does not count the claims it releases (every construction
  site of the engine's summary sets `releasedClaims` to zero, including the paths that
  release the claims in the `finally` of the lease-guarded run), and it does not report
  a lost race or a superseded patch at all - the engine settles a conflict and records
  it in the diagnostics. Publishing those as zeros would say *nothing was lost* about a
  race that was never counted, and *nothing is pending* about records that are still
  queued. So the facade's own summary carries them as `null`, and the legacy type is
  left untouched: the legacy runtime speaks it, and that runtime is still in production
  until the cutover.
- **Why does an arriving delete queue nothing?** Because the delete is the server's own
  event, and the server already holds it. A patch queued on the way in would travel
  back as an echo of it under a new identity: the account would see a deletion that
  nobody asked for, and every delivery of the event would make another one. The
  namespace-bound delete therefore changes the local state of the namespace it names
  and stops there, while the user's own delete - a different operation - announces
  itself to the server exactly as it did before, atomically with the change of the row.
  The separation is in the operation and not in a flag: the two paths are two different
  calls, and the legacy runtime's path is untouched.
- **Why does the delete of a profile need the row to confirm its owner?** Because the row
  is found by its id, and an id says nothing about whose profile it is. The delete
  names the account it belongs to, so the row has to confirm that account - exactly. A
  row whose owner is not known (`user_id` is null) confirms nothing, and an unknown
  owner is not a confirmation of the one the delete names: such a row could be the
  profile of another account whose id happens to be the same. So it is refused, and the
  refusal happens before the wipe, so the profile and its content stay.
- **Why is the monotonic clock read in milliseconds?** The platform's monotonic source
  reads in milliseconds, and the engine uses the clock for how long a stage took and
  whether a deadline has passed. The contract asks for nanoseconds; the platform's
  resolution is what the platform has, and the difference does not change a decision the
  engine makes with it.

## Consequences

- The published engine has an application behind it: an applier that knows the app's
  document types, a scope provider that knows the app's profiles, and a composition that
  knows the app's tables. The library was not changed, and the app's own runtime was not
  replaced.
- The application answers four more ports in its own vocabulary, and the answer is the
  application's own code — `SyncDocumentWriter`, `DocType`, the field allowlists, the
  session, the profile. Adding a document type means registering it in the app and
  nothing in the library.
- The production entry point is unchanged: the app still runs its own sync path, because
  #3752 has not passed. The composition is exercised by tests, not by the app.
- The next step is the cutover: bind the composition in Koin, point the facade at the
  production cycle, migrate the feature callers to the facade, and keep the app's runtime
  from running at the same time. The legacy sources stay until #4023 removes them.
- The unwired-surface gate reports the new symbols until the cutover; the exemption rows
  name this ADR as the reason.

## Links

- #3751 - keep the application's document mapping, auth, settings and DI outside the reusable core
- #3752 - the pre-cutover parity gate that has to pass before the switch
- #4023 - the removal of the legacy runtime, after the switch
- #3750 - the Room adapter of the storage ports
- #4001 - the Supabase adapter of the transport port
- #3988 - the session of a lease and the credentials a request carries
- ADR `2026-12-26-the-room-sync-engine-adapter-reuses-the-apps-tables.md` - the tables the adapter runs on
- ADR `2026-12-27-the-request-carries-the-token-the-lease-was-captured-with.md` - the credentials a request carries
- `docs/architecture/sync.md` - the section on the composition
