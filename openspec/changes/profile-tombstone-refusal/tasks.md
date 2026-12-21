# Tasks

## Server

- [x] Add the forward-only Supabase migration that re-creates `sync_batch_apply` with
      the tombstone check ahead of the apply.
- [x] Keep the cleanup-only patches applicable: a patch whose every operation is a
      real deletion — the field `deletedAt` with a value — still goes through. An
      operation with no value and an empty set of operations are not cleanups and
      are refused like any other write into a dead namespace.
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
- [x] Shelf the refused patch on the dead-letter shelf instead of retrying it, with
      the shadow released under the row's own scope.
- [x] Keep the profile the patch belongs to on the shelf: a patch that says nothing
      about its scope gets the scope of the outbox row it is shelved from, and a
      patch that names its own scope keeps it.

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
- [x] Add the client regression tests: the legacy patch keeps the profile it was
      queued under, a patch that names its own profile keeps it, the outbox row is
      deleted only after the dead-letter row is written, and shelving the same patch
      twice does not duplicate it.
