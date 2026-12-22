# notes/removal — what happens to the data a removed feature owned

**capability:** `notes/removal` | **status:** proposed

> The notes feature is removed. This capability states what the removal does
> to the data the feature owned: on the device, in synchronization, in a
> backup, in search, and in the links other records carry.
>
> The rules are about what is observable. Where a number is reported — how
> many notes a restore skipped — the report is the contract: the removal
> tells the user what it did rather than doing it silently.

**ADRs:** the ADR that records why the notes data is removed and how a removal
can be undone.

---

## ADDED Requirements

### Requirement: An installation that holds notes is upgraded without a failure and without losing anything else

An application that carries notes SHALL start on the version without notes,
and the data the installation held besides notes SHALL survive the upgrade.

**Rationale:** the upgrade path is the first thing every existing user meets.
A failed migration is an application that cannot start, and a migration that
touches the neighbouring tables is an application that starts with lost
tasks. The notes are the only data the removal is allowed to take.

**Test coverage:** a migration test that starts from a schema that holds
notes, applies the upgrade, and asserts the remaining rows are intact.

#### Scenario: An installation with notes is upgraded

- **Given** an installation whose local database holds notes, tasks and projects
- **When** the application is upgraded to the version without notes
- **Then** the application starts
- **And** the tasks and the projects are still there
- **And** the notes are gone

#### Scenario: An installation with no notes is upgraded

- **Given** an installation whose local database holds tasks and no notes
- **When** the application is upgraded to the version without notes
- **Then** the application starts
- **And** the tasks are still there

### Requirement: The local database no longer holds notes

After the upgrade the local database SHALL NOT hold a note, and the table
that held them and the index that searched them SHALL NOT exist.

**Rationale:** the removal is a removal, not a hiding. A table that stays
keeps the data, keeps the migration honest about what was deleted, and keeps
the space the notes took. The index goes with the table: an index over a table
that is not there is an index over nothing.

**Test coverage:** a test that inspects the schema of the upgraded database
and asserts that neither the notes nor their index are among its tables.

#### Scenario: The upgraded schema is inspected

- **Given** an installation that was upgraded to the version without notes
- **When** the tables of its local database are listed
- **Then** no table holds notes
- **And** no index over notes is among them

### Requirement: Synchronization neither sends nor accepts notes

The client SHALL NOT send a note to the server, and a document that is about a
note SHALL NOT be written to the local database. A document that is about a
note SHALL be counted in the report of the cycle that received it.

**Rationale:** the server keeps the notes it was given until a separate,
explicit change removes them. A client that no longer knows the type has two
honest options: to write what it does not understand, or to say that it did
not take it. Writing it would create a second source of truth — a note in the
database that no screen can open. Silence would make the user believe the
device is in step with the server when it is not.

**Test coverage:** a test that offers the client a note document and asserts
that the database is unchanged and that the report counts the document.

#### Scenario: A note document arrives from the server

- **Given** the server holds a note for the signed-in profile
- **When** a synchronization cycle receives that document
- **Then** the local database holds no note
- **And** the report of the cycle counts the document it did not take

#### Scenario: The client has changes to send

- **Given** the local database holds no notes
- **When** the client builds the batch it sends to the server
- **Then** the batch carries no document about a note

### Requirement: A backup taken after the removal carries no notes, and the field the notes used keeps its number

A backup taken by the version without notes SHALL NOT carry notes. The field
the notes used SHALL keep its number and SHALL NOT be given to anything else.

**Rationale:** the number of a field is the promise the format makes to its
reader. A number that is reused turns every archive made before the reuse
into an archive whose rows mean something else — a silent corruption instead
of a refusal to restore. The number is not freed: the field stays declared,
so the number cannot be taken by accident, and the archives that still carry
notes in it are read without an error.

**Test coverage:** a test that reads a backup taken by the new version and
asserts that it carries no note rows, and a test that reads an archive made
before the removal and asserts that it is read without an error.

#### Scenario: A backup is taken after the removal

- **Given** an installation that holds no notes
- **When** a backup is taken
- **Then** the backup carries no notes

#### Scenario: An archive made before the removal is read

- **Given** an archive that carries notes in the field the notes used
- **When** the reader of the new version reads that archive
- **Then** the archive is read without an error

### Requirement: Restoring an archive that carries notes does not fail and says what it skipped

Restoring an archive that carries notes SHALL NOT fail. The notes in it SHALL
be skipped, and the report of the restore SHALL say how many were skipped.

**Rationale:** the archives a user keeps were made by versions that had the
feature. A restore that refuses them takes away the user's tasks along with
their notes, because one old table is in the way. A restore that takes the
notes silently leaves the user unsure what happened to them.

**Test coverage:** a test that restores an archive made before the removal
and asserts that the restore succeeds and that the report counts the skipped
notes.

#### Scenario: An archive with notes is restored

- **Given** an archive that carries ten notes and twenty tasks
- **When** it is restored by the version without notes
- **Then** the restore succeeds
- **And** the twenty tasks are restored
- **And** the report says that ten notes were skipped

#### Scenario: An archive without notes is restored

- **Given** an archive that carries no notes
- **When** it is restored by the version without notes
- **Then** the restore succeeds
- **And** the report says that nothing was skipped

### Requirement: The search does not find notes

The search SHALL NOT return a note, and the index the search answers from
SHALL NOT hold notes.

**Rationale:** a search result that opens nothing is a promise the application
cannot keep. The index is rebuilt from what the database holds, so the notes
leave it together with the table.

**Test coverage:** a test that searches for a word a removed note carried and
asserts that the answer holds no note.

#### Scenario: A word that a note carried is searched

- **Given** a note that was removed and carried the word "airport"
- **When** the user searches for "airport"
- **Then** the answer holds no note
- **And** the tasks, projects and tags that carry the word are still in the answer

### Requirement: A link to a removed note stays visible and opens nothing

A link that points at a note SHALL stay visible as text, and SHALL NOT offer
to open a note.

**Rationale:** the body of a task or a project may point at a note that no
longer exists. The text of the record is the user's own; rewriting it would
be a second, silent edit. What the application owes is not to pretend the
target is reachable.

**Test coverage:** a test that opens a record whose body links to a removed
note and asserts that the link is shown and that tapping it opens nothing.

#### Scenario: A record links to a removed note

- **Given** a task whose body links to a note that has been removed
- **When** the user opens the task
- **Then** the link is visible in the body
- **And** tapping it opens nothing
