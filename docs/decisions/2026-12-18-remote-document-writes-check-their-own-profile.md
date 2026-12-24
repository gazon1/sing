---
title: "Remote document writes check their own profile"
date: 2026-12-18
status: accepted
tags: [profiles, sync, database]
issue: '#3626'
---

# Remote document writes check their own profile

## Context

The stale-writer decision protects the ordinary command paths through
`assertCanWrite`. Remote document upserts are deliberately different: their
owner comes from the document, including a lost-race correction under an
explicit scope that may differ from the active one. These upserts previously
used a transaction but did not check that the named profile still existed.
The time-entry writer also returned `Result<Unit>` whose failure was ignored
by the document dispatcher.

## Idea

Use the same liveness half of the write guard for every remote upsert and
validate the explicit target of that write inside its transaction.

## Decision

- Task, note, project, tag, tag group and time-entry document upserts call
  `assertScopeAlive` on the document's user id before their first row write.
  `assertCanWrite` remains the guard for current-profile commands.
- The time-entry dispatcher propagates an unsuccessful repository result so the
  pull reports a refused write and does not advance its cursor over it.
- Profile documents describe the lifecycle of a namespace at account scope.
  They retain their account-scoped creation and deletion contract.

## Rationale

The target is an explicit identity, so using `assertCanWrite` would reject
valid corrections of another live scope or re-stamp the document. Its
`assertScopeAlive` half checks the correct database fact without changing
ownership. Reading the profile inside the repository transaction makes that
read serialize against a committed deletion across independent Room instances.

## Consequences

The other paths named in #3626 have these boundaries.

| Path | Boundary |
|---|---|
| Bulk task archive | `TaskDaoArchiveRepositoryImpl.archiveCompletedTasks` checks scope inside its write transaction. |
| Restore of a trashed document, soft deletes and explicit reminder deletion | Update or delete an existing owner-scoped row. The profile wipe removes these rows, so these operations cannot insert a document into an absent namespace. |
| Backup import | Intentionally restores a namespace and its documents with their recorded identities. Its profile recreation and stale in-flight pull are covered by the separate #3713 change. |
| Time entry start and manual creation | Both check the explicit user scope inside their transactions. Stop, note update and deletion affect existing rows only. The remote upsert now checks its target. |
| Proposal save | Checks explicit scope within the write transaction. Claim, release, status refresh and retraction update existing rows. |
| Saved agenda view duplication | Checks the target scope within its write transaction, including the sanctioned cross-profile case. |

A restored profile can reuse the same id, so liveness alone cannot distinguish
its old and new lifetime. Issue #3713 and the separate profile-erase change
track the remaining ordering contract.

## Links

- Issue #3626
- [Stale-writer guard](2026-12-14-a-writer-may-not-save-into-a-profile-that-is-gone.md)
- [Profile erase ends sync history](2026-12-18-profile-erase-ends-sync-history.md)
- [Reliable sync specification](../../specs/017-reliable-calendar-sync/spec.md)
