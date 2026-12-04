---
title: "The sync conflict policy is per field and the server arbitrates"
date: 2026-12-03
status: accepted
tags: [sync, conflict, projects, coordinator, draft]
---

# The sync conflict policy is per field and the server arbitrates

## Context

The review of the bridged-text-field flush asked a question the code answered in
two places and in neither place said so out loud: what happens when a remote sync
updates a project at the same time as a local draft write, and which fields win.

`ProjectWriteCoordinator` serializes the writes that pass through it. Its KDoc
already says that direct repository writes and sync are outside it. What was
missing is the policy that governs those writes against each other — and the
boundary of the guarantee the coordinator actually gives.

The three writes that meet here:

- **The local draft write.** `ProjectsRepositoryImpl.updateNameAndDescription`
  runs a targeted `UPDATE` of the name and the description and then
  `enqueueFresh(id)` — a re-read of the row, pushed to the sync outbox.
- **The sync push.** `SyncPatchBuilder` builds a *delta* — only the fields that
  changed against the confirmed shadow — and stamps it with the patch's HLC.
- **The sync pull.** `SyncDocumentWriter.projectDocument` merges the incoming
  document with the local row (`mergeWithLocalRow`: the document wins wherever
  it speaks) and writes the project whole.

The server is the arbiter: `sync_apply_patch` writes a field only when
`sync_hlc_newer(patch clock, stored field clock)` holds. That comparison is a
total order — physical time, then counter, then node id — so two devices with
skewed clocks still converge on the same winner.

## Idea

Two serializations, at two levels, with the conflict policy belonging to the sync
layer and the coordinator staying what it is:

- cross-device conflicts are arbitrated per field by the server, by HLC;
- the writes of one device that go through the coordinator are ordered per project,
  in process.

The two levels do not replace each other, and neither is asked to.

## Decision

**The server arbitrates, per field.** A field of a synced row is written by a
patch only if the patch's clock is newer than the clock stored for that field.
Two devices editing *different* fields of the same project therefore both win —
the patch carries only the fields that changed, so a field the other device
changed is not re-asserted by the first one.

**A local draft write touches only the fields it owns.** The draft write is a
targeted `UPDATE` of the name and the description; every other column of the row
is left as it is. Its push is a delta of the changed fields, so the draft does
not carry a stale copy of the fields it does not own.

**A pull does not re-seed a dirty draft.** A sync apply that overwrites the row
while the user has unsaved edits does not reach the editor: the draft holds the
user's text until the next write, and that write pushes the user's text over the
remote one. The user's edit therefore wins *locally*; whether it wins on the
server is the server's HLC decision, and a remote device whose clock is ahead
keeps its value for that field.

**The coordinator's boundary is process-local ordering, and nothing more.**
`ProjectWriteCoordinator` is app-scoped and process-local. It orders the writes
of one device that go through it — the project detail's draft flush, the project
editor, the update use case. It does **not** order them against a sync apply:
the pull path goes through the repository directly (`upsert`), and that write
never touches the queue. A sync apply and a draft write therefore both land in
Room, and whichever lands last wins the name and the description columns.

**The coordinator is not a defence against a concurrent write from sync**, and it
is not a repository-wide optimistic version check. There is no local
`updatedAt` comparison anywhere on this path, and adding one would be a second
arbiter next to the server's HLC — the wrong one.

## Rationale

- The question was asked because the guarantee was ambiguous, not because a data
  loss was observed. Naming the boundary is cheaper than a second serialization
  mechanism that pretends to cover more than it does.
- Routing the network operations through the UI coordinator would mix two
  serializations: a network round trip inside a per-project queue would hold the
  queue for the duration of the request, and the coordinator's guarantee (writes
  of one project, in request order) would say nothing about the server's state
  anyway. The sync layer has its own order — the HLC — and it is the right one.
- The server already arbitrates per field, and per-field arbitration is the
  product's requirement (REQ-OS-003): two people editing different fields of the
  same task must both win. A whole-row last-write-wins would contradict it.
- The local draft's unsaved edit wins locally by construction: the draft is
  never re-seeded while it is dirty. This is the same rule the project detail's
  draft already follows (`2026-12-01-the-bridged-text-field-flushes-on-demand.md`),
  extended from the screen to the row.

## Consequences

- A sync apply that lands between a draft write and the next one replaces the
  name and the description in the row with the server's values, until the draft
  writes again. The editor is unaffected — it holds the user's text — and the
  next draft write re-asserts it.
- The name and the description are the fields that can be lost this way: they are
  the only ones a draft write owns, and the only ones a sync apply rewrites
  wholesale.
- Nothing in the client decides a conflict. The server's clock does, and the
  client merges the pulled document the same way for every type: the document
  wins wherever it speaks, the row keeps what the document does not say.
- The coordinator's KDoc states this boundary, so the next reader does not have
  to find it in this file.

## Links

- `docs/decisions/2026-12-01-the-bridged-text-field-flushes-on-demand.md` — the
  draft's rules: a dirty draft is never re-seeded, and the draft write is narrow.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/projects/domain/usecase/ProjectWriteCoordinator.kt`
  — the coordinator and its boundary.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncDocumentWriter.kt`
  — the pull's merge rule.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncPatchBuilder.kt`
  — the push's delta.
- `infra/supabase/migrations/2026-10-07-sync_schema.sql` — `sync_hlc_newer` and
  `sync_apply_patch`, the server's per-field arbitration.
