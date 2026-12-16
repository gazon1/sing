# Tasks

## Server protocol

- [x] Add the forward-only Supabase migration for the composite lifecycle key,
      tombstone and account sequence.
- [x] Add narrow upsert/delete/changes RPCs and the tombstone check in document batch
      apply, with account-scoped lifecycle locking and least-privilege grants.
- [x] Extend the real PostgreSQL integration test with lifecycle ownership, idempotency,
      delete-versus-push races, cleanup and tombstone permanence.

## Local persistence

- [x] Add the account lifecycle journal, cursor and tombstone Room tables and v59
      migration.
- [x] Add DAO guards and fake parity for owner-scoped journal delivery, cursor reads and
      tombstone reads.

## Client lifecycle

- [x] Journal create/update/delete in the same local transaction as the profile mutation,
      preserving stable operation IDs through retries.
- [x] Deliver the journal under its captured owner, then pull and apply account changes
      before document sync regardless of the active profile.
- [x] Apply tombstones atomically with captured-profile cleanup, fallback selection,
      dead-letter preservation and cursor advancement.
- [x] Refuse local creation or restoration of a tombstoned profile ID and reject
      tombstoned-ID document pushes without retrying forever.

## Verification

- [x] Run the server integration suite against a real local Supabase/PostgreSQL instance.
- [x] Run focused Room migration and profile lifecycle tests, then the sync suites.
- [x] Run `just ktlint`, `./gw :shared:detekt`, and `openspec validate --all --json --strict`.
- [x] Update `docs/architecture/sync.md` and the wipe/backup inventory documents where the
      new tables require a decision.
