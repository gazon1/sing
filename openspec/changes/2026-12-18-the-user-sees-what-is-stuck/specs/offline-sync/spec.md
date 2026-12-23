# offline-sync — the user sees what is stuck

**capability:** `offline-sync` | **status:** proposed

> **Four requirements are added.** The existing `offline-sync` requirements
> describe the machinery: the queue, the retry budget, the cursor, the merge.
> They describe what happens to a change, and they are silent about what the
> user is told. The requirements added here close that silence: a document that
> is not on the server says so where the work is, the two failures that look
> alike are told apart, a change that was set aside comes back on its own, and a
> change the server refused for good is kept instead of being dropped.

**ADRs:** `2026-12-18-the-user-sees-what-is-stuck-and-it-returns-itself`,
`2026-12-21-a-terminally-rejected-change-is-kept-and-never-resent`

---

## ADDED Requirements

### Requirement: REQ-OS-032 A document that is not on the server yet says so, where the work is

A synchronised document whose latest change has not been accepted by the server
SHALL be marked as waiting to be sent in the list the document is shown in.

The marker SHALL be read from the change that is actually waiting, not from a
remembered flag: a change that is queued and a change that was set aside after
its retry budget ran out SHALL both be marked, and a change that the server has
accepted SHALL NOT be marked. The application SHALL read the pending identities
in a batch, scoped to the current owner and the document's profile or account
scope.

The marker SHALL disappear when the server accepts the change, and it SHALL
survive a restart of the application.

#### Scenario: A task edited without a connection

- **Given** the device has no connection
- **When** the user renames a task
- **Then** the task is marked as waiting to be sent in the task list
- **And** the change is still the user's, on the device

#### Scenario: The change reaches the server

- **Given** a task is marked as waiting to be sent
- **When** the server accepts the change
- **Then** the task is no longer marked

#### Scenario: A change whose retry budget ran out

- **Given** a change was not accepted after its whole retry budget
- **When** the user opens the list the document is shown in
- **Then** the document is marked as waiting to be sent
- **And** the marker says the same thing as for a change that is still queued

---

### Requirement: REQ-OS-033 "No connection" and "the server did not accept my change" are different states

The sync status SHALL distinguish a device that cannot reach the server from a
server that did not accept a change, and SHALL report either of them as such
rather than as a successful sync.

The status SHALL NOT report a successful sync while a change of the user is
waiting to be sent.

#### Scenario: The device is offline

- **Given** the device has no connection
- **When** a sync cycle runs
- **Then** the status reports that there is no connection
- **And** the status does not report the sync as successful

#### Scenario: The server did not accept a change

- **Given** the device can reach the server and the server does not accept a
  change
- **When** the change is not accepted within the retry budget
- **Then** the status reports that a change was not accepted
- **And** the status does not report that there is no connection

#### Scenario: Everything was accepted

- **Given** every change of the user has been accepted by the server
- **When** a sync cycle finishes
- **Then** the status reports a successful sync

---

### Requirement: REQ-OS-034 A change that was set aside returns to the send queue by itself

A change that was set aside after its retry budget ran out SHALL return to the
send queue without any action by the user, when a sync cycle runs and the server
can be reached.

The return SHALL NOT duplicate a change that is already queued, and the returned
change SHALL keep its owner and its profile.

An incoming event that the device could not read SHALL NOT return to the send
queue: the server sends the same bytes on every delivery, and the event is the
server's change, not the device's work.

#### Scenario: A set-aside change comes back

- **Given** a change was set aside after its retry budget ran out
- **When** a sync cycle runs and the server can be reached
- **Then** the change is sent again without any action by the user
- **And** it is sent once, not once per cycle

#### Scenario: The device is still offline

- **Given** a change was set aside after its retry budget ran out
- **When** a sync cycle runs and the device cannot reach the server
- **Then** the change stays set aside
- **And** the change is not lost

#### Scenario: An unreadable incoming event

- **Given** an incoming event could not be read by this device
- **When** a sync cycle runs
- **Then** the event is not turned into the device's own outgoing work
- **And** it stays where unreadable events are kept

### Requirement: REQ-OS-038 A change the server refused for good is kept, and never sent again by itself

A change the server refused for good — a response carrying a terminal code of
`SyncProtocol.TERMINAL_ERRORS` — SHALL be kept, together with its payload, its
owner, its profile, the document it belongs to and the reason the server gave.
The change SHALL NOT be discarded, and the refusal SHALL survive a restart of
the application.

A refused change SHALL NOT return to the send queue: not by a backoff, not by the
automatic return of the shelf, and not by any later cycle. The server already
answered, and the same bytes would get the same answer.

The refusal SHALL count as unsent work: the document SHALL be marked as waiting
to be sent, and the sync status SHALL report that the server did not accept the
change, until the user resolves it. A newer edit of the same document that the
server accepts SHALL resolve it; nothing else SHALL.

#### Scenario: The server refuses a change for good

- **Given** the server refuses a change with a terminal code
- **When** the cycle that sent it finishes
- **Then** the change is kept, with its payload, its owner, its profile and the reason
- **And** it is not offered to the server again
- **And** the document is marked as waiting to be sent
- **And** the status reports that the server did not accept the change

#### Scenario: The device restarts

- **Given** a change the server refused for good is on record
- **When** the application restarts
- **Then** the refusal is still on record
- **And** the document is still marked as waiting to be sent

#### Scenario: The user edits the document again

- **Given** a change the server refused for good is on record
- **When** the user edits the same document and the server accepts the newer change
- **Then** the refusal is no longer on record
- **And** the document is no longer marked
