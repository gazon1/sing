# profile/lifecycle-sync Specification

## Purpose

Keep profile identity consistent across every device signed in to the same account,
including devices that are offline during a change or currently working in another
profile. A deleted profile ID stays deleted, a committed local delete remains delivery
work, and applying a remote deletion never touches another profile's data.

## ADDED Requirements

### Requirement: PLS-001

Profile create, update and delete operations SHALL be recorded durably against the
account that owns the profile before the local mutation is reported as committed.

#### Scenario: Offline delete survives restart

- A signed-in user deletes a profile while offline
- The app is killed and restarted before connectivity returns
- The pending lifecycle operation is present and is delivered after reconnecting

#### Scenario: Failed journal write rolls back the mutation

- The profile table accepts a delete
- The lifecycle journal write fails
- The profile and its content remain present

### Requirement: PLS-002

Lifecycle delivery SHALL use the account captured when the operation was created and
SHALL NOT send queued work under a different account.

#### Scenario: Account switch while a delete is pending

- Account A queues a profile deletion
- The user signs out and signs in as account B
- Account B's sync does not send account A's deletion
- Signing back in as account A delivers the original operation

#### Scenario: Duplicate delivery

- The same lifecycle operation is retried after its response is lost
- The server reports the existing result
- No second deletion event or duplicate recovery copy is created

### Requirement: PLS-003

Profile lifecycle changes SHALL be discoverable for an account independently of the
currently active profile, and the lifecycle cursor SHALL advance only after the local
change has been applied durably.

#### Scenario: Deletion while another profile is active

- Device B is actively working in profile Q when device A deletes profile P
- Device B receives the deletion without switching to P
- P is removed locally, Q's content and selection remain unchanged, and the cursor
  advances

#### Scenario: Cleanup failure

- A tombstone is received and local cleanup fails
- The lifecycle cursor does not advance past that tombstone
- A later retry applies it once and then advances the cursor

### Requirement: PLS-004

A deleted profile ID SHALL remain permanently unavailable to create, update, restore or
document push, while a new profile with the same name SHALL remain valid.

#### Scenario: Same name, new ID

- A user deletes a profile named "Work"
- The user creates another profile named "Work"
- The new profile is created under a new ID and the deleted ID remains tombstoned

#### Scenario: Stale document push

- A device has document patches queued for a profile deleted elsewhere
- The patches are sent after the deletion
- The server refuses them and no document row is recreated
- The queued work is quarantined for recovery and is not retried forever
- No user-facing restore surface is provided by this change (#3550 remains follow-up)

### Requirement: PLS-005

Lifecycle and document operations SHALL be isolated by account. Lifecycle mutations
for one account SHALL be serialized by an account-scoped transaction advisory lock,
so their LSN order follows commit order; document batches SHALL use only the
profile-scoped lock.

#### Scenario: Cross-account access

- A caller requests another account's lifecycle changes or names another owner in a
  mutation request
- No lifecycle row is read, changed or deleted for the other account

#### Scenario: Delete races a push

- A document push and a profile deletion for the same owner and profile run concurrently
- If the push commits first, the delete removes the resulting document
- If the delete commits first, the push is refused and creates no document or event

#### Scenario: Concurrent lifecycle mutations

- Two lifecycle mutations for the same account run concurrently
- The later commit receives the later lifecycle LSN
- The feed never skips or replays a committed lifecycle event

### Requirement: PLS-006

Applying a remote tombstone SHALL leave a valid active profile when the deleted profile
was active.

#### Scenario: Active profile deleted

- The active profile is deleted on another device
- A default profile exists locally
- The default becomes active after cleanup

#### Scenario: Last profile deleted

- The only remaining profile is deleted remotely
- A new fallback profile with a new ID becomes active
- The deleted ID is not reused
