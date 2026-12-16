# Profile lifecycle sync

## What

Add an account-wide profile lifecycle protocol. Profile creation, metadata changes and
deletion are durable on the client, delivered through dedicated server RPCs, and pulled
independently of the active profile. A server tombstone permanently closes a profile ID,
is serialized against document pushes, and is applied locally with a safe fallback.

## Why

Profiles are currently local-only records. Deleting one on device A leaves device B with
the profile, its content and any pending document work. The existing document feed cannot
carry the deletion because it is scoped to the profile being deleted and a device may be
working in another profile.

The server must be authoritative because an offline device or stale backup can otherwise
recreate the same ID. A local delete also needs a durable intent so a crash between the
local mutation and the server call cannot lose the deletion.

## Scope

- Additive Supabase table change, lifecycle RPCs, tombstone checks in document push, ACLs,
  and a real PostgreSQL integration test.
- Room tables for an account-scoped lifecycle journal, lifecycle cursor and local
  tombstone record, plus the v58 → v59 migration.
- Local create/update/delete journaling, lifecycle push and pull, remote apply, active
  profile fallback, and permanent rejection handling for stale document patches.
- Tests for restart, duplicate delivery, account isolation, profile switching, cleanup
  isolation, and deletion-versus-push ordering.

## Out of scope

- Backup/archive filtering and end-to-end offline restore coverage (#3547).
- A user-facing recovery screen for dead-lettered work; this change preserves the data
  and defines the policy (#3550 remains the product-surface follow-up).
- Physical Android two-device carrier work (#3548).
- Tombstone compaction or acknowledgement (#3549).
- Changes to general document merge semantics.
