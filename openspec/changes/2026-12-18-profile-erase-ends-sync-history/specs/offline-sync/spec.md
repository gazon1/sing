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

Deletion of a named profile SHALL erase its content, cursor, shadow and shelf
rows in the same commit, keyed to its exact owner and profile. Its account
scope deletion announcement SHALL survive. Unrelated owners and profiles
SHALL retain their data and sync histories. Entries whose profile is unknown
SHALL remain owner-scoped until account erasure.

#### Scenario: The inbound write commits before the delete

- **Given** an inbound write and its metadata commit for a named profile
- **When** the user confirms deletion and the delete commits
- **Then** the profile and its content and scoped sync metadata are gone
- **And** the account can still announce the deletion
- **And** another profile retains its cursor, shadow and shelf rows

#### Scenario: The delete commits before the inbound write

- **Given** a pull has read its profile's identity
- **When** deletion commits before an incoming document is persisted
- **Then** the document and its sync metadata are refused
- **And** reopening the database does not revive that profile's sync history
