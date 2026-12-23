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
is a real deletion SHALL still be applied: the rows of a deleted profile are cleaned
up by their own deletions, and refusing those would leave the server holding content
under a namespace nobody can reach.

A real deletion is an operation that names the field `deletedAt`, sets a value, and
whose value is a date the server can read — the server turns that value into the
row's typed `deleted_at`, so a value it cannot read as a date (`NULL`, an empty
string, a string that is not a timestamp) leaves the row with no tombstone, and the
namespace of a deleted profile comes back as a namespace with a live row in it. An
operation that carries no value, an operation whose value is not a date, and a patch
with no operations at all are not cleanups; all of them SHALL be refused like any
other write into a dead namespace, with the same `ok: false`, `conflict: true` and
`error: 'profile_deleted'` answer, and none of them SHALL create a document, an
event or a row in the ledger.

The snapshot of the account's profile documents SHALL answer from the server's own
record of the deletion — the typed `deleted_at` of the profile's row — whatever the
document's own `deletedAt` says. A document that carries no `deletedAt`, an empty
one, or one that is not a date SHALL NOT be able to present a deleted profile as a
live one.
The snapshot's `deletedAt` SHALL be the server's own rendering of that instant — a
UTC ISO-8601 instant — and not the string the document happened to carry: the
rendering is a representation of the instant and not a value of its own, and a
client SHALL NOT come to depend on the shape of it.

The client SHALL treat the code as permanent: it SHALL NOT retry the patch, and it
SHALL shelve it on the dead-letter shelf under the account and profile that queued
it, so the work is visible rather than destroyed. The refusal SHALL be filed as a
terminal rejection, under the `reject:` key of the shelf: a plain-keyed shelf row is
returnable, and a returned patch would be refused again for as long as the profile
stays gone. The shelf SHALL keep the profile the patch belongs to: the shelf row
SHALL carry the profile of the outbox row it is shelved from, and the payload SHALL be
the patch as it was queued.

The move to the shelf SHALL be ordered: the dead-letter row SHALL be written first,
the in-flight marker SHALL be released second, and the outbox row SHALL be deleted
last. The three stores SHALL be moved in one transaction, so both halves move together
or not at all; the order above is the order a reader of a failure reasons about, and it
keeps the move safe even where the three stores are not one transaction. Nothing is
given up before the patch is in a durable place. A failure to write the shelf SHALL
leave the outbox row and the in-flight marker untouched; a failure to release the
marker SHALL leave the outbox row in place; and a failure to delete the outbox row
SHALL leave the shelved patch on the shelf. The move SHALL be repeatable: the shelf's
insert is keyed by the patch id, so a repeated move lands on the same row rather than
on a second one.

The move SHALL NOT lose the patch, and one patch id SHALL NOT end up on two
dead-letter rows. A patch that is on the outbox and on the shelf at the same time —
a move that failed between two of the three stores — SHALL be accepted as a
transient state and settled by the next cycle: the duplication between the queue and
the shelf is allowed, the loss of the patch is not.

The dead-letter row SHALL keep the material a recovery surface needs: the patch id,
the owner, the reason the server refused, and the payload — the patch itself, with
the profile it belongs to. The change SHALL NOT itself implement a replay or a
recovery of shelved work; that is follow-up work (#3550).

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

#### Scenario: A deletion whose value is not a date is refused

- A patch for a row of a deleted profile carries an operation for `deletedAt` whose
  value the server cannot read as a date — an empty string, or a string that is not
  a timestamp
- The server refuses the patch and answers `profile_deleted`
- The server creates no row: the row would have had no tombstone, and the namespace
  of a deleted profile would have come back as a namespace with a live row in it

#### Scenario: The snapshot tells the truth about the tombstone

- The server holds the tombstone of a profile, and the profile's document carries an
  empty `deletedAt` — or one that is not a date
- The snapshot is taken
- The snapshot carries the server's own tombstone, and not the document's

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

#### Scenario: The move to the shelf is ordered

- The device receives `profile_deleted` for a queued patch
- The patch is put on the dead-letter shelf, the in-flight marker is released, and
  only then does the queue row go
- A failure at any one of the three steps leaves the patch on the shelf or in the
  queue, and never in neither of them

#### Scenario: The move is repeated after a failure

- The shelf cannot be written to, or the in-flight marker cannot be released, or the
  queue row cannot be deleted
- The next cycle runs the move again for the same patch
- The shelf holds one row for that patch id, and the patch is on the shelf or in the
  queue — never in neither of them
