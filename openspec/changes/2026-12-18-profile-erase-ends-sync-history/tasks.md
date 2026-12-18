# Tasks — profile erase ends sync history

- [ ] Add the local durable profile incarnation and migrate live profile rows.
      Test: migration round-trip and restoration under the same id.
- [ ] Capture the incarnation before the inbound request and validate it inside
      each document and sync metadata write transaction.
      Test: real-database pull versus delete/restore, including independent instances.
- [ ] Clear scoped cursor, shadow and shelf in the local and remote profile erase
      transaction, preserving the account announcement and unrelated scopes.
      Test: the write-first and erase-first orders in `ProfileDeleteSyncStateTest`.
- [ ] Verify account erasure and account-scope in-flight work with deterministic
      barriers, including re-login across a process restart.
- [ ] Verify rollback, cancellation, retry and different-profile progress on the
      real database. Run the validation commands in `design.md`.
