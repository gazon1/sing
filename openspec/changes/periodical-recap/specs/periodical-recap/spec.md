# Periodical Recap - Observable Behavior

**capability:** `periodical-recap` | **status:** proposed

---

## ADDED Requirements

### Requirement: REQ-RC-001

The application **SHALL** offer the user a place to read a summary of a period
that has closed, and that place **SHALL** be reachable from the application's
main menu.

**Rationale:** a summary nobody can reach is a summary nobody reads. The menu is
where the application keeps the places that are not part of the daily loop, and
a recap is read occasionally rather than constantly.

#### Scenario: The recaps are reachable

- The user opens the application menu
- An entry for the recaps is listed
- Choosing it opens the recaps

---

### Requirement: REQ-RC-002

The summary of a closed period **SHALL** state how many tasks were completed,
how many notes were written and how much time was tracked inside that period,
and **MAY** name some of the completed tasks.

**Rationale:** the counts are the recap; the names are the illustration. A recap
that only listed task titles would read as a task list, and one that only showed
counts would read as a number on a dashboard.

#### Scenario: A period reads as a summary

- A day closed in which the user completed three tasks, wrote two notes and
  tracked ninety minutes
- The recap of that day states three completed tasks, two created notes and
  ninety tracked minutes
- The recap names the completed tasks, up to five of them

---

### Requirement: REQ-RC-003

The number of completed tasks a recap names **MUST** be bounded, and the recap
**SHALL** state the count of completed tasks separately from the names it shows.

**Rationale:** a day with forty completions must not push the rest of the recap
off the screen, and a bounded list of names must not be mistaken for the count.

#### Scenario: A busy day is still readable

- A day in which forty tasks were completed
- The recap names five of them
- The recap states that forty tasks were completed

---

### Requirement: REQ-RC-004

The period the user is living in **SHALL** be shown, and **MUST NOT** be written
as a record of a period that has closed.

**Rationale:** a period that has not closed is still happening, and a record of
it would be wrong the moment the next task is completed. The user still wants
to see the period so far.

#### Scenario: The running period is shown, not stored

- The user opens the recaps at noon on a Tuesday
- The current day is shown at the top of the list
- Reading the recaps does not create a record of the current day

---

### Requirement: REQ-RC-005

The user **SHALL** be able to read the recaps by day and by week, and the choice
**SHALL** survive the application being closed and reopened.

**Rationale:** a day is a day the user lived, and a week is the unit most people
review their work in. The choice is a preference of the user, not a preference of
the session.

#### Scenario: The period is the user's choice

- The user switches the recaps from weeks to days
- The recaps are shown per day
- The application is closed and reopened
- The recaps are still shown per day

---

### Requirement: REQ-RC-006

A week **SHALL** start on Monday and a day **SHALL** be the calendar day in the
user's own time zone, so that a period **MUST** be shorter or longer than
twenty-four or one hundred and sixty-eight hours when the clocks change.

**Rationale:** the day the user lived in is not always twenty-four hours long.
A summary built by adding twenty-four hours to a timestamp drifts by an hour
twice a year and then reports a completion in the wrong day.

#### Scenario: The clocks change

- The clocks change in the user's time zone on the day the recaps are read
- The recap of that day covers the whole day, including the repeated or skipped
  hour
- The recap of that week covers the whole week

---

### Requirement: REQ-RC-007

The recaps of the periods that closed while the application was not running
**SHALL** be written when the user reads the recaps, and the number of such
periods **MUST** be bounded.

**Rationale:** a device that was off for a month must not write a month of
recaps at once. The bound is what keeps the catch-up cheap; a period that
already has its recap is left alone.

#### Scenario: The catch-up is bounded

- The application has not been run for thirty days
- The user opens the recaps
- The recaps of the most recent fourteen closed days are written, and no more

---

### Requirement: REQ-RC-008

A closed period that already has a recap **MUST NOT** be recapped again, and the
recap **MUST** keep the facts it recorded when the period closed.

**Rationale:** the recap of a closed period is a record of that period. A task
completed today does not belong to yesterday's record, and rewriting yesterday's
recap would make it disagree with itself over time.

#### Scenario: A closed period is written once

- The user opens the recaps, which writes the recap of a closed week
- A task is completed that belongs to that week
- The user opens the recaps again
- The recap of that week is unchanged

#### Scenario: Two generations of one period leave one recap

- The recaps of a closed period are generated twice at the same time
- The first generation that lands writes the recap of that period
- The second generation does not rewrite it, and is told that the period
  already has its recap
- The period holds one recap, and it is the one that was written first

---

### Requirement: REQ-RC-009

The recaps **SHALL** belong to the profile that produced them, and **MUST** be
removed when that profile's content is reset.

**Rationale:** a recap is the profile's own record of what it did. A leftover
recap after a reset would show the next run a summary of work the profile no
longer has.

#### Scenario: A reset takes the recaps with it

- The profile has recaps
- The profile's content is reset
- The recaps of that profile are gone

#### Scenario: A profile switch during the generation changes nothing

- The recaps of a closed period are being written for the profile the user is
  looking at
- The user switches to the other profile while the facts of the period are
  being read
- The recap that is written belongs to the profile the generation started for

---

### Requirement: REQ-RC-010

The recaps **MUST NOT** be sent to a server, and **MUST NOT** be carried by a
backup.

**Rationale:** a recap is a summary that can be rebuilt from the tasks, notes and
tracked time it is made of. Carrying it would carry a second copy of the user's
work, and a copy that can disagree with the first.

#### Scenario: The backup leaves the recaps behind

- The user takes a backup
- The user restores that backup on another device
- The recaps are not among the restored content
- The recaps are rebuilt when the recaps are read
