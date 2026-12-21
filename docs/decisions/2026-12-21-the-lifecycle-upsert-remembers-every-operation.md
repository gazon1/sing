---
title: "A lifecycle upsert that was already processed never overwrites a newer row"
date: 2026-12-21
status: accepted
tags: [sync, database, idempotency, protocol]
issue: "#3544, #3545, #3546"
---

# A lifecycle upsert that was already processed never overwrites a newer row

## Context

The account-wide profile lifecycle
(`2026-12-14-profile-lifecycle-is-a-separate-account-feed`) makes the server keep the
row whose `updatedAt` is the newer one, and answer the loser with `stale`. The client
keeps the operation id of every queued mutation and reuses it on a retry, so the
server has to recognise a repeat.

It recognises a repeat through `sync_profiles.last_operation_id`, which remembers
only the **latest** operation applied to a profile, and through the `updatedAt`
comparison. The first covers the common case (the same operation, sent twice, while
it is still the latest one). The second covers an older operation that arrives after
a newer one — as long as the older one carries an older `updatedAt`.

That leaves a hole. A repeat of an already processed operation that carries a
**newer** `updatedAt` than the row has — the operation was queued offline, a newer
rename landed from another device, and the queue is drained later — is not older
than the row, so the server treats it as a fresh change and overwrites the newer
state with the older intent. The `updatedAt` of an operation is the client's clock
at the time it was made, not the time it was applied, so a clock that moved forward
between the two devices is enough to make the stale operation look newer.

## Idea

Remember the operations the server has processed, not only the last one. A small
table keyed by `(owner, operation id)` answers a question the profile row cannot:
*was this operation already applied?* If it was, the answer is the row as it stands
now, marked `stale` — the operation does not get a second chance to win.

## Decision

The migration grows a `profile_lifecycle_operations` table
(`owner_id`, `operation_id`, `result`, `created_at`), service-role only, with row
level security on. `profile_lifecycle_upsert` writes the answer it produced into it
in the same transaction as the row it wrote.

An upsert whose operation id is already in the ledger is answered from the current
row: `cached` when the operation is still the latest one on that profile, `stale`
when a newer operation has landed since. The comparison by `updatedAt` between two
*different* operations is unchanged — a genuinely newer operation still wins.

The answer the client receives is the same shape as before: the current row, plus
`cached` or `stale`. The client needs no change, and a repeat of the latest
operation is still answered `cached`.

## Rationale

The client already owns the operation id and reuses it on every retry, so the
server can recognise a repeat without any new protocol field. The ledger is the
server-side counterpart of that id, and it is the only place that can tell
*already processed* from *never seen*, which the profile row cannot.

The answer is taken from the current row rather than from the stored result. The
current row is what the client must end up showing; the stored result is only the
record of what the operation produced when it was applied, and it can be older than
the row.

## Consequences

- A queued operation that was already applied never overwrites a newer row, even
  when it carries a newer `updatedAt`. The device converges on the row the server
  actually holds.
- The client protocol is unchanged: the answer is still the current row plus
  `cached` or `stale`, and the client's handling of those flags is untouched.
- The ledger grows without bound, like the tombstones. One row per applied upsert
  per account is small, but no compaction policy exists yet.
- Only upserts are recorded. A repeated delete is already idempotent through the
  tombstone row it writes.
- The migration stays forward-only: it adds a table and replaces one function, so
  it can be applied to a live database without a data migration.

## Links

- GitHub #3544, #3545, #3546
- `docs/decisions/2026-12-14-profile-lifecycle-is-a-separate-account-feed.md` — the
  lifecycle protocol this sharpens
- `infra/supabase/migrations/2026-12-14-profile_lifecycle_sync.sql` — the ledger and
  the upsert that consults it
- `infra/supabase/tests/profile-lifecycle-server-integration-test.sql` — the scenario
  that proves a replayed operation is stale, against a live database
