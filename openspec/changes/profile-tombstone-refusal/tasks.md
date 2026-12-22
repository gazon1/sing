# Tasks

## Server

- [x] Add the forward-only Supabase migration that re-creates `sync_batch_apply` with
      the tombstone check ahead of the apply.
- [x] Keep the cleanup-only patches applicable: a patch whose every operation is a
      real deletion still goes through. A real deletion is an operation that names
      the field `deletedAt`, sets a value, and whose value is a date the server can
      read — the value is read with `sync_to_millis`, the same function that fills
      the row's typed `deleted_at`. An operation with no value, an operation whose
      value is not a date, and an empty set of operations are not cleanups and are
      refused like any other write into a dead namespace.
- [x] Make the snapshot answer from the server's own tombstone: `sync_profiles.deleted_at`
      is authoritative, so a document whose own `deletedAt` is absent, empty or
      unreadable cannot present a deleted profile as a live one.
- [x] Restore the owner advisory lock in `sync_batch_apply`: the compatibility
      migration re-created the function without the lock that the snapshot and the
      writes share, and the refusal reads the account's state, so it needs the
      account's writes serialized.
- [x] Revoke `sync_protocol_policy()` from `public`, `anon` and `authenticated`, and
      grant it to `service_role` — the policy is the server's own statement, not a
      public entry point.

## Client

- [x] Name the refusal: `SyncProtocol.PROFILE_DELETED`, and make it terminal so the
      retry loop cannot spend its budget on it.
- [x] Shelf the refused patch on the dead-letter shelf instead of retrying it, filed
      as a terminal rejection under the `reject:` key — a plain-keyed row would be
      returned to the queue and refused again — with the shadow released under the
      row's own scope.
- [x] Keep the profile the patch belongs to on the shelf: the shelf row carries the
      profile of the outbox row it is shelved from, and the payload is the patch as it
      was queued.
- [x] Order the move to the shelf: the dead-letter row is written first, the
      in-flight marker is released second, and the outbox row is deleted last. The
      three stores are moved in one transaction, so the change is never in neither of
      them; the order is kept because it is what a reader of a failure reasons about,
      and the repeat is safe because the shelf's insert is keyed by the patch id.

## Verification

- [x] Extend the real PostgreSQL integration suite with the scenario: create,
      tombstone, stale write refused, stale rename refused, cleanup allowed, a live
      profile unaffected.
- [x] Run the server integration suite against a live PostgreSQL instance.
- [x] Add the client test: the refusal shelves the patch, and another terminal error
      is not shelved as `profile_deleted`.
- [x] Update `docs/architecture/sync.md` and `docs/architecture/local-stack.md`.
- [x] Add the server regression file: the refusal, the cleanup rule, the owner lock
      and the ACL — with the concurrency proved against `pg_locks`, and the whole
      chain of the sync migrations applied so that the restored lock is proved
      against the chain as it stands.
- [x] Extend the server regression file with the invalid cleanup (a value that is
      not a date) and with the snapshot's own tombstone: the patch is refused, no row
      is created, and the document cannot hide the tombstone the server holds.
- [x] Add the client regression tests: the legacy patch keeps the profile it was
      queued under, a patch that names its own profile keeps it, the outbox row is
      deleted only after the dead-letter row is written, and shelving the same patch
      twice does not duplicate it.
- [x] Add the client regression tests for the order of the move: a shelf write that
      fails leaves the queue row and the in-flight marker alone and the next run
      shelves the patch, a marker release that fails keeps the patch on the queue,
      and a queue delete that fails does not lose the shelved patch.
- [x] Add the client regression tests for the repeat after each of the three
      failures: the next run shelves the patch after a failed shelf write, after a
      failed marker release and after a failed queue delete, and the shelf holds one
      row per patch id in every case.
- [x] Say in the documentation what the move tolerates: the patch being on the queue
      and on the shelf at the same time is a transient state that the next cycle
      settles, while losing the patch and putting one patch id on two shelf rows are
      not acceptable. Say that the shelf keeps the material the recovery surface
      (#3550) needs, and that no replay is implemented here.
