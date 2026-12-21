# Tasks

## Server

- [x] Add the forward-only Supabase migration that re-creates `sync_batch_apply` with
      the tombstone check ahead of the apply.
- [x] Keep the cleanup-only patches applicable: a patch whose every operation writes
      `deletedAt` still goes through.
- [x] Revoke `sync_protocol_policy()` from `public`, `anon` and `authenticated`, and
      grant it to `service_role` — the policy is the server's own statement, not a
      public entry point.

## Client

- [x] Name the refusal: `SyncProtocol.PROFILE_DELETED`, and make it terminal so the
      retry loop cannot spend its budget on it.
- [x] Shelf the refused patch on the dead-letter shelf instead of retrying it, with
      the shadow released under the row's own scope.

## Verification

- [x] Extend the real PostgreSQL integration suite with the scenario: create,
      tombstone, stale write refused, stale rename refused, cleanup allowed, a live
      profile unaffected.
- [x] Run the server integration suite against a live PostgreSQL instance.
- [x] Add the client test: the refusal shelves the patch, and another terminal error
      is not shelved as `profile_deleted`.
- [x] Update `docs/architecture/sync.md` and `docs/architecture/local-stack.md`.
