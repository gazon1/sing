---
title: "A migration file is repaired where it lies, and the gate reads the grants"
date: 2026-12-16
status: accepted
tags: [sync, database, migrations, gates]
issue: "#3623"
---

# A migration file is repaired where it lies, and the gate reads the grants

## Context

`infra/supabase/migrations/2026-10-07-sync_schema.sql` grants EXECUTE on
`sync_events_since(bigint, integer)`, while the file creates the function with a third,
defaulted argument — `p_profile text default ''`, the profile filter the feed grew when
it became profile-scoped. The grant names a signature that does not exist.

A grant is resolved by signature, so the statement fails: *function
public.sync_events_since(bigint, integer) does not exist*. Applied in a loop that ignores
errors, the file carries on and the failure is one line in a log nobody reads. Applied
with `ON_ERROR_STOP`, it aborts the file — and with it the statements that follow, among
them the `sync_field_allowlist` seed. Without that seed every client write is refused
with `field_not_writable`, so the failure of one grant is the failure of the whole sync
server on a project that has just been created.

The gate that reads the migrations checked the fingerprints, the policies and the
declarations, and said nothing about the grants.

## Idea

Repair the statement in the file that carries it, and make the gate that reads the
migrations read the grants as well.

## Decision

**The migration file is repaired in place.** The two grants name the signature the file
creates. No superseding migration is added: the statement never took effect in any
database, so there is no live state to reconcile — and a superseding file would leave the
broken statement in the file that a from-scratch deploy replays.

**The schema gate reads the grants.** Every `grant` or `revoke` on a function must name
a signature the migrations create. A signature nobody creates is a statement that fails
at replay, and the gate now says so before a deploy does.

## Rationale

**Repairing in place is honest; superseding would be theatre.** The file is the only
reviewable description of the server's sync schema — that is why a gate reads it at all.
A statement in it that cannot execute is a false sentence in that description, and a
second file does not remove it: the from-scratch path replays every file in order, so
the broken statement is still reached. Fixing the sentence fixes the description.

The usual answer for a change to a live database is a new migration, and it would be the
right answer if the broken grant had ever applied. It had not: it fails wherever it is
replayed. So no database's state changes because of the repair — the repair changes the
file everything else is read against.

**The gate is where the class of defect belongs.** The signature a grant names is a
property of the file, readable without a database, and the failure is silent in exactly
the way that makes a gate worth having: it is one line in a log, and it takes the rest of
the file with it only when the deploy happens to stop on the first error.

## Consequences

- A from-scratch deploy applies the sync schema under `ON_ERROR_STOP`, and the
  `sync_field_allowlist` seed lands — 90 rows, checked against a live Postgres.
- The gate fails on a grant that names a signature nobody creates, and it fails on the
  pre-fix file: the rule is proved by the defect, not only by a passing corpus.
- The grant was redundant in a Supabase project — the image's default privileges grant
  EXECUTE on new functions to `anon` and `authenticated` — so the failing statement
  never stood between the client and the feed. The repair is about the file, not about a
  live outage.
- `2026-10-24-backup_storage_bucket.sql` still fails on the `supabase/postgres:15.8.1`
  image, which has no `public` column on `storage.buckets`. That is a version
  difference in the image rather than a defect in the file, and it is left alone.

## Links

- `infra/supabase/migrations/2026-10-07-sync_schema.sql`
- `scripts/check-supabase-schema-integrity.py`
- `docs/architecture/local-stack.md`
