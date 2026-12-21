# offline-sync

## ADDED Requirements

### Requirement: REQ-OS-032 A deleted profile is not resurrected

The server SHALL refuse a patch that targets a profile whose deletion it already
holds, and SHALL answer that patch with the permanent code `profile_deleted` rather
than applying it.

The tombstone is the server's own record and it is final: the profile id is never
given back, so a patch that targets it can never be delivered. The guarantee is
therefore server-side — a rule that depended on every device having already learned
about the deletion would not be a guarantee.

The refusal SHALL be per patch, so that one patch for a deleted namespace does not
hold up the patches for the namespaces that are alive. A patch whose every operation
is a real deletion — the field `deletedAt` carrying a value — SHALL still be applied:
the rows of a deleted profile are cleaned up by their own deletions, and refusing
those would leave the server holding content under a namespace nobody can reach. An
operation that carries no value deletes nothing, and a patch with no operations at
all is not a cleanup; both SHALL be refused like any other write into a dead
namespace.

The client SHALL treat the code as permanent: it SHALL NOT retry the patch, and it
SHALL shelve it on the dead-letter shelf under the account and profile that queued
it, so the work is visible rather than destroyed. The shelf SHALL keep the profile
the patch belongs to: a patch that says nothing about its scope SHALL take the scope
of the outbox row it is shelved from, and a patch that names its own scope SHALL keep
it.

#### Scenario: A stale write into a deleted profile is refused

- A device was offline when the account deleted a profile
- The device pushes a change that belongs to that profile
- The server refuses the patch and answers `profile_deleted`
- The deleted profile's contents are not written again

#### Scenario: A stale rename of a deleted profile is refused

- A device that has not learned about the deletion renames the deleted profile
- The server refuses the patch and answers `profile_deleted`
- The profile stays deleted

#### Scenario: The cleanup of a deleted profile still goes through

- A patch for a row of a deleted profile writes only `deletedAt`
- The server applies it
- The server does not hold content under a namespace nobody can reach

#### Scenario: A deletion that carries no value is refused

- A patch for a row of a deleted profile carries an operation for `deletedAt` that
  has no value
- The server refuses the patch and answers `profile_deleted`
- The server does not write an empty tombstone over the one it holds

#### Scenario: A patch that changes nothing is refused

- A patch for a row of a deleted profile carries no operations at all
- The server refuses the patch and answers `profile_deleted`
- The server does not answer a patch that changes nothing as if the profile were
  alive

#### Scenario: A live profile is unaffected

- A patch targets a profile the account has not deleted
- The server applies it as before

#### Scenario: The refused patch is shelved, not retried

- The device receives `profile_deleted` for a queued patch
- The patch leaves the outbox and does not come back on the next cycle
- The patch is on the dead-letter shelf under the account that queued it

#### Scenario: The shelved patch keeps the profile it was queued under

- The refused patch was queued before the scope was a field of the patch, so it
  says nothing about its scope
- The patch is on the dead-letter shelf with the profile of the outbox row it was
  shelved from
- The shelf holds no patch that has lost the profile it belongs to

#### Scenario: The in-flight marker is released under the row's own scope

- The refused patch's row lives in the account scope while the push is for a profile
- The shadow of that row is released in the account scope
- No marker is left behind that nothing clears
