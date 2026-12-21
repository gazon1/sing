# Tasks — the user sees what is stuck

## Phase 1 — the change comes back by itself

- [x] **shared/core/sync/**: a change that was set aside after its retry budget
  ran out returns to the send queue at the start of a cycle that can reach the
  server, keeping its owner and its profile, and without duplicating a change
  that is already queued.
  Test: `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncShelfReturnTest.kt`.
- [x] **shared/core/sync/**: an incoming event the device could not read is not
  returned to the send queue and stays where unreadable events are kept.
  Test: `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncShelfReturnTest.kt`,
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncEnginePullDeadLetterTest.kt`.
- [x] **shared/core/sync/**: a set-aside change that the server accepts leaves the
  queue for good, and the cycle that sent it reports it as sent.
  Test: `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncShelfReturnTest.kt`.

## Phase 2 — the user is told, in two different ways

- [ ] **shared/core/sync/**: the status tells a device that cannot reach the
  server apart from a server that did not accept a change, and a sync is not
  reported as successful while a change of the user is unsent.
  Test: `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncStatusStatesTest.kt`.
  Verified for queued and retry-exhausted changes. The terminal rejection
  path is decided: ADR
  `2026-12-21-a-terminally-rejected-change-is-kept-and-never-resent` — the
  refused change is kept on the shelf, is never sent again by itself, and the
  status keeps saying so until the user's newer edit of the same document is
  accepted. Test:
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncTerminalRejectionTest.kt`.
- [ ] **shared/feature/tasks/**, **shared/feature/notes/**: the list a document is
  shown in marks a document whose latest change is not on the server, and the
  marker reads the queue and the shelf rather than a remembered flag.
  Test: `shared/src/jvmTest/kotlin/com/singularity/todo/feature/sync/PendingSyncMarkerTest.kt`.
  Verified for queue and shelf, restart, final acceptance and the task, note
  and project lists. A terminally rejected change is marked as well, under the
  contract of ADR
  `2026-12-21-a-terminally-rejected-change-is-kept-and-never-resent`.
- [x] **shared/feature/sync/**: the sync screen shows the new states; document
  lists show the marker where the documents live.
  Test: `shared/src/jvmTest/kotlin/com/singularity/todo/feature/sync/SyncSettingsScreenStatesTest.kt`,
  `desktopApp/src/jvmTest/kotlin/com/singularity/todo/feature/flows/sync/SyncStatus01ScenarioTest.kt`.

## Phase 3 — verification

- [ ] **openspec/**: the change is verified against the final behaviour and the
  corpus is validated.
  Test: `mise exec node@26.13.0 -- openspec validate --all --json --strict`.
- [x] **shared/**: the gates that guard the sync machinery and the architecture
  pass on the head of the change.
  Test: `./gw :shared:jvmTest --tests com.singularity.todo.core.sync.SyncShelfReturnTest
  --tests com.singularity.todo.core.sync.SyncStatusStatesTest`,
  `./gw :shared:archTest`, `easement check`.
