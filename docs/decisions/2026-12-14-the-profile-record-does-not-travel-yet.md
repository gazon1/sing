---
title: "The profile record does not travel yet"
date: 2026-12-14
tags: [sync, profiles, testing, desktop-compose]
issue: "#2685"
superseded-by: 2026-12-16-the-profile-deletion-travels-as-a-document-at-account-scope
status: superseded
---

# The profile record does not travel yet

> **Superseded (2026-12-16):** the protocol grew `DocType.Profile`, so the
> profile travels in the feed after all — and the fake-only channel this ADR
> describes is gone. See
> [2026-12-16-the-profile-deletion-travels-as-a-document-at-account-scope](./2026-12-16-the-profile-deletion-travels-as-a-document-at-account-scope.md).

## Context

`SYNC-PROFILES-01` says a profile created on one device reaches the other
device under the same name. The carrier that proves it (#2685) has to move a
profile from device A to device B, and the protocol it moves it through has
no room for a profile: the document types the tasks, notes, projects and tags
travel as are the only ones there are, and `DocType.Profile` is not among them.

The profiles of an account are, today, the server's to hold. The real server
keeps a profile table beside the document tables, and a device reads the
account's profiles from there. The client protocol has not grown the document
type that would let a profile travel in the feed, so the feed is not the
channel a profile takes.

## Idea

Give the fake server the profile table the real server has, and let the
carrier move the profile through it.

## Decision

The fake server keeps a profile table per account
(`SharedSyncServer.registerProfile` / `profiles(account)`), and the harness
registers a profile there when the device creates one
(`TwoInstanceHarness.InstanceHandle.createProfile`). A device applies the
account's profiles after every sync round
(`InstanceHandle.applyAccountProfiles`): a profile it does not have yet is
created, and one it already has is left alone — which is what makes a second
pull not make a second copy.

This channel is a fake-only one. It is named as such in the code that uses it
(`SharedProfile`, the harness's `applyAccountProfiles`) and in the carrier, so
that nobody reads the carrier as a claim that the protocol carries a profile.
When the protocol grows `DocType.Profile`, the channel disappears and the
profile arrives in the feed like every other document.

The carrier proves what the scenario asks — the profile arrives on B once,
under the same name, with the same id — through the channel the server has
today. It does not prove that the profile travels in the feed, because it does
not travel in the feed.

## Rationale

The alternative was to add `DocType.Profile` to the protocol as part of this
issue. That is a change to the wire format, to the server's tables and to the
apply handlers on both sides — a production change to the sync code, which
the issue explicitly puts out of scope, and one that would be hard to review
inside a change whose subject is a test carrier.

The other alternative was to leave the profile out of the carrier and assert
only the parts the feed can carry. That would have left the scenario's own
subject — a profile following the account — unproven, and the cell would have
been marked reachable while proving something else.

## The limitation this channel carries: a deletion does not travel

The channel adds profiles and never removes them. That is not an oversight of
the fake — it is what the server's own table does:

- the real `sync_profiles` table has no `deleted_at` column and no tombstone
  (`infra/supabase/migrations/2026-10-07-sync_schema.sql`), so nothing
  removes a row there either;
- the client protocol has no profile deletion, and the production
  `ProfileRepositoryImpl.delete` never talks to the server — it wipes the
  profile's content locally and drops the row;
- `#2685` asks for a carrier, not for a protocol change, and the protocol
  change is out of scope there (see the "Out of scope" section of the issue).

So a profile deleted on one device is created again on the next pull of any
device of that account: the row is still on the server, and the fake's channel
faithfully hands it over. **A deletion of a profile does not travel yet**, and
the fake does not pretend that it does — it mirrors the server's table, which
is exactly where the record of a deleted profile is kept.

When the protocol grows `DocType.Profile`, the deletion travels like every
other document, the fake's table and the harness's `applyAccountProfiles` go
away, and this limitation goes with them.

## Consequences

- The carrier's profile arrival goes through a channel the production client
  does not use. The code says so at the seam, and this ADR says so at the
  decision.
- The channel carries a profile's arrival and not its deletion. A test that
  needs a deletion to travel needs the protocol to carry it first.
- `SharedSyncServer` grew a table it did not have. It is keyed by account, so
  two accounts do not see each other's profiles — the same rule the event log
  follows.
- When the protocol grows a profile document, the fake's table and the
  harness's `applyAccountProfiles` go away, and the carrier keeps asserting the
  same thing through the feed.

## Links

- Issue #2685
- ADR `2026-10-29-two-instance-desktop-sync-harness`
- `scripts/src/traceability/scenarios/sync/profiles/SYNC-PROFILES-01.yaml`
- `shared/src/commonMain/kotlin/com/singularity/todo/test/fakes/SharedSyncServer.kt`
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/test/helpers/TwoInstanceHarness.kt`
