# Design

Use the existing Room write transaction boundary and the profile incarnation
contract in ADR `2026-12-18-profile-erase-ends-sync-history`.

The local durable identity must change on insertion into a missing profile
namespace and remain stable when updating the existing profile. It must not
be restored from a backup's historical metadata. A pull captures it before
network I/O. Every profile-scoped write checks the captured identity in its
own transaction, including documents, shelf, shadow, cursor and success stamp.
The check must be against the document's actual target scope.

Deletion removes content and scoped metadata in the same transaction on both
the local and remote tombstone paths. The account-scope tombstone and the
existing account/default scope exceptions remain reachable. A named profile
restored after deletion uses fresh metadata. Cancellation and failure roll
back the current transaction; a refused or interrupted event cannot advance
the cursor. No network request holds a Room write transaction open.

The user-visible shelf change supplies the outbound-shelf count used for
profile deletion confirmation. Legacy rows with unknown profile identity stay
owner-scoped until account erasure.

The independent database regression demonstrated an account-scope write after
completed owner erase with no session change. The maintainer approved a durable
owner incarnation and an atomic account erase in this PR. Capture the owner
alongside the profile identities; check it for account and default scopes as
well. Rotate the owner incarnation in the erase transaction, and preserve
the old epoch on rollback. Reset the cursor after an erase or profile creation
without re-adopting the legacy flat cursor.

## Verification

Use `DatabaseTestFixture.onDisk()` and `anotherInstance()` with deterministic
barriers at the transaction boundaries, plus process reopen. Cover the two
orders, a recreated profile, cursor and successful sync, both kinds of shelf
rows, shadow, account/default exceptions, rollback and unrelated owners.

Run `./gw :shared:jvmTest`, `./gw :shared:archTest`, migration round-trip tests
if the schema changes, `easement check` and `just os-validate`.
