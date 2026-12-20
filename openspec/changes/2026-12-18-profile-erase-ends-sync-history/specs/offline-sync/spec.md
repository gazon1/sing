# offline-sync — profile erase ends a sync history

## ADDED Requirements

### Requirement: REQ-OS-035 Inbound work belongs to the lifetime of its profile

A profile-scoped pull SHALL refuse to commit work after the profile it started
for is erased, even if a profile with that id has since been restored. Each
accepted write and its profile-lifetime validation SHALL commit atomically.
The cursor and the successful-sync mark SHALL advance only for accepted work.

#### Scenario: A pull waits on the network during deletion and restoration

- **Given** a pull started on a live named profile
- **When** deletion commits and the same id is restored before its response arrives
- **Then** the old pull cannot commit the document or its sync metadata
- **And** the restored profile starts a fresh pull with its own cursor

#### Scenario: A database write is rolled back

- **Given** an event is being committed for a live profile
- **When** its transaction fails or is cancelled
- **Then** the cursor does not pass the unaccepted event
- **And** a retry can deliver it while that lifetime is still live

### Requirement: REQ-OS-036 Profile deletion removes its sync history atomically

Deletion of a named profile SHALL erase its content, cursor, shadow, shelf
and queued patch rows in the same commit, keyed to its exact owner and
profile. Its account scope deletion announcement SHALL survive. Unrelated
owners and profiles SHALL retain their data and sync histories. Entries
whose profile is unknown SHALL remain owner-scoped until account erasure.

#### Scenario: The inbound write commits before the delete

- **Given** an inbound write and its metadata commit for a named profile
- **When** the user confirms deletion and the delete commits
- **Then** the profile and its content and scoped sync metadata are gone
- **And** the profile's queued patches are gone with it
- **And** the account can still announce the deletion
- **And** another profile retains its cursor, shadow and shelf rows

#### Scenario: The delete commits before the inbound write

- **Given** a pull has read its profile's identity
- **When** deletion commits before an incoming document is persisted
- **Then** the document and its sync metadata are refused
- **And** reopening the database does not revive that profile's sync history

### Requirement: REQ-OS-037 Account erasure ends the owner's sync history atomically

Account erasure SHALL remove the owner's content and sync metadata, including
metadata of previously removed profiles, and rotate its durable owner
incarnation in one Room transaction. Inbound work SHALL validate the captured
owner incarnation inside its write transaction, including the account and
default profile scopes. A subsequent sync SHALL start with a fresh cursor.
Legacy flat cursor values SHALL NOT revive the erased history.

#### Scenario: The account is erased while a pull is on the network

- **Given** a pull captured the owner's incarnation before its request
- **When** an independent database instance erases the account before its response
- **Then** the old pull cannot write documents or sync metadata
- **And** a subsequent sync begins with the new incarnation
- **And** other owners retain their content and metadata

#### Scenario: Account erasure is interrupted

- **Given** an owner has a cursor and pending changes
- **When** the erase transaction fails or is cancelled before commit
- **Then** the content and sync metadata and original incarnation remain intact
- **And** another erase attempt can commit the complete operation
