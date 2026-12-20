# Tasks — profile erase ends sync history

- [x] Add the local durable profile incarnation and migrate live profile rows.
      Test: migration round-trip and restoration under the same id.
- [x] Capture the incarnation before the inbound request and validate it inside
      each document and sync metadata write transaction.
      Test: real-database pull versus delete/restore, including independent instances.
- [x] Clear scoped cursor, shadow, shelf and queued patches in the local and
      remote profile erase transaction, preserving the account announcement and
      unrelated scopes.
      Test: the write-first and erase-first orders in `ProfileDeleteSyncStateTest`.
- [x] Rotate the durable owner incarnation in the atomic account erase. Verify
      account and default-scope in-flight work with deterministic barriers,
      including re-login across a process restart and rollback.
- [x] Verify rollback, cancellation, retry and different-profile progress on the
      real database. Run the validation commands in `design.md`.
