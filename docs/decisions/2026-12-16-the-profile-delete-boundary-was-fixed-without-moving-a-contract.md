---
title: "The profile-delete boundary was fixed without moving a contract"
date: 2026-12-16
status: accepted
tags: [sync, profiles, database, decision]
issue: "#3628"
---

# The profile-delete boundary was fixed without moving a contract

## Context

PR #3538 made the deletion of a profile safe: the queue is counted where the
delete happens, a writer may not save into a profile that is gone, and the
attachment files wait for the commit that made them necessary. The change was
closed without a Room migration, without a change to the sync wire format,
without a new dependency and without moving a Gradle module.

Each of those four was a deliberate choice with a real trade-off. "Nothing was
changed" is not the same as "nothing could have been changed", and the
difference is worth writing down: the next person should not have to
rediscover the price of each boundary, and nobody should read the silence as a
claim that the boundary was free.

## Idea

Record the four boundaries, what moving each of them would have bought, and
why the fix stayed inside the code.

## Decision

The profile-delete fix changed behaviour only. The schema, the schema version,
the migrations, the sync protocol, the wire format, the Supabase schema, the
dependency manifests and the module graph are all as they were.

### 1. The Room schema and the migrations

**Left alone:** the schema, the schema version, the migrations.

**What moving it would buy:** the guarantee "a write may not land in a deleted
profile" could become *structural* instead of code-level - a foreign key, a
trigger, or a materialized column in every profile-scoped table. The database
itself would refuse the write, and no writer could forget the check.

**Why it was not moved:** the link "scoped user id -> a profile that is still
there" is not materialized in the database. The `profiles` table stores `id`
and `user_id` (the owning account), while the scoped id every profile-scoped
row carries is computed in the application as `"{profileId}/{userId}"
(`ProfileAwareCurrentUser.scopedUserIdFor`). SQLite cannot answer "does a
profile exist for this derived id": it would either have to duplicate the
computation in a trigger - where a divergence from the Kotlin implementation is
a new class of bugs - or the scoped id would have to be materialized in every
profile-scoped table (dozens of tables x a migration x on-device schema
upgrades).

**The principle:** while the computation lives in code, the guarantee has to
live in code too - in the *same transaction as the write*, not in a check that
can be raced. That is what the stale-writer guard does: it reads the profile
row inside the writer's own transaction, so the delete and the write are two
writes to one database and the database decides which came first.

### 2. The wire format and the production sync protocol

**Left alone:** the production sync protocol, the wire format, the Supabase
schema. No `DocType.Profile` was added.

**What moving it would buy:** real synchronization of a profile's deletion
between devices. It does not exist today at all - see #3627: the fake server's
profile table only ever *adds*, so a profile deleted on one device is created
again by the next pull on the other one, and the production delete never talks
to the server (the real `sync_profiles` table has no tombstone).

**Why it was not moved:** the price is server-side - `DocType.Profile`, a
tombstone in the format, a Supabase migration, RLS and apply rules, and
compatibility with clients that do not know the new document type. That is a
product decision with consequences for every client, not a local defect. The PR
left it explicitly out of scope and did **not** introduce a fake guarantee in
its place - no repeated read that pretends to be atomic, no process-local flag.

**And then it was moved, deliberately, elsewhere.** This ADR records what the
boundary cost as it stood for the fix of #3538. The price of the wire format
was later paid on purpose, in its own decision and with its own issue:
`2026-12-16-the-profile-deletion-travels-as-a-document-at-account-scope.md`
(#3627) adds `DocType.Profile`, the tombstone in the format and the Supabase
migration. The two are not in tension - the boundary was not moved *by a
behaviour fix*, it was moved by the decision that owns it. What this ADR
forbids is a contract moving as a side effect of something else.

### 3. The dependencies

**Left alone:** the dependency manifests and the lockfiles.

**What moving it would buy:** a transaction DSL, or a separate library for the
test doubles, instead of hand-rolled pieces.

**Why it was not moved:** the existing machinery already carries the
guarantee. `kotlinx-coroutines.test` gives the deterministic gates the
carriers need, and the existing `UnitOfWork` port grew the one thing it was
missing - `writeWithAfterCommit` is about sixty lines in an existing port, with
no new artifact to keep in step. A new dependency is a new supply-chain and
version risk, and it collides with the repository's rule of not adding libraries
without a demonstrated need.

### 4. The Gradle modules

**Left alone:** the module graph and the module boundaries.

**What moving it would buy:** `SharedSyncServer` out of `commonMain` and into a
test source set or module - #2686, with the audit behind it in #3554. A fake
sync server sitting in a shipped module is what makes it reachable from
production code in the first place.

**Why it was not moved:** the cost is a reshuffled dependency graph and changed
public surfaces of `:shared`. Within PR #3538 it is a separate direction, and
mixing it with the profile-delete safety fixes would make the diff unreadable
and the review unfocused.

## The general principle

All four are the same decision: **do not change a contract that carries safety,
inside a task that fixes behaviour.** Each one is its own product or architecture
decision with its own price. The alternative - silently changing one of them,
or introducing a *nominal* guarantee (a repeated read that is not atomic, a flag
in the identity's owner) - is worse than leaving the hole visible. The holes
are visible: issue #3626 (the write paths the stale-writer guard does not
cover) and issue #3627 (the deletion of a profile does not travel).

## Rationale

The reason is reviewability and truthfulness. A diff that fixes behaviour and
moves a contract at the same time asks the reviewer to hold two kinds of
questions at once, and the second kind - "is this the right wire format?" -
is the one that needs a product decision nobody made. Leaving the contract
alone and naming the price keeps the change honest: the guarantee the PR claims
is the guarantee it delivers, and the guarantee it does not deliver is a
tracked issue rather than a sentence in a diff.

## Consequences

- The four boundaries are still where they were, and each of them still costs
  what it cost before. This ADR is the record of that price, not a promise to
  pay it later.
- The write paths that the stale-writer guard does not cover are still
  uncovered (#3626) - that hole is closed in the same commit, in the write
  paths themselves. A profile's deletion now travels, in the account scope
  (#3627), and that hole is closed by a protocol change of its own.
- The next person who wants a structural guarantee has the price written down:
  the scoped id has to be materialized, or the guard has to stay in code.

## Links

- Issue #3628
- PR #3538, #3555 (the guard itself), #3559 / #3527 (the post-commit attachment
  cleanup), #2686 and #3554 (the fake's place in the module graph), #3626,
  #3627
- ADR `2026-12-14-a-writer-may-not-save-into-a-profile-that-is-gone.md`
- ADR `2026-12-14-the-files-wait-for-the-commit-that-made-them-necessary.md`
- ADR `2026-12-14-the-delete-counts-the-queue-where-the-delete-happens.md`
- ADR `2026-12-14-the-profile-record-does-not-travel-yet.md`
