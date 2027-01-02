---
title: "The recap is written when the user reads it, the running period is never written, and the recap is local, unsynced and unbacked"
date: 2026-12-29
status: accepted
tags: ["architecture", "recap", "database", "privacy"]
---

# The recap is written when the user reads it, the running period is never written, and the recap is local, unsynced and unbacked

## Context

The application keeps every task, every note and every tracked minute, and it
never says what those records add up to. The user who wants to know "what did I
actually do last week" opens three screens and counts things by hand.

A summary of a period - a "recap" - looks like a small feature and is not. Four
questions decide what it is, and each of them has more than one reasonable
answer:

- **When is a period a record?** A period closes at midnight, at the end of the
  week, or when the user next opens the screen. The user could open the screen
  once a day and get a daily recap; the user could open it once a month and get
  a monthly one; or the application could write the recap by itself at the
  moment the period closes.
- **What about the period that is still running?** The user is living in a day
  right now. The recap of "today" is either written now - and wrong the moment
  the next task is completed - or not written at all.
- **Where does the recap live?** As a row in the local database, as a document
  the server keeps, or as something that is rebuilt from the work it describes
  every time it is read.
- **What does a backup carry?** A backup that carries the recap carries a second
  copy of the user's work - and a copy that can disagree with the first.

The repository already answers most of these questions for its other features:
the tables are in Room, the sync carries the content, the backup carries the
profile, and the profile reset reaches the profile's own tables. The recap is a
new kind of thing: a summary, not content.

## Idea

- The recap of a closed period is written when the user reads the recaps, and
  the work is bounded so a device that was off for a month does not write a
  month of recaps at once.
- The period the user is living in is shown, and never written.
- The recap lives in its own table, is scoped to the profile, is not synced and
  is not carried by a backup.
- The period is a calendar period in the user's own zone: the day is the day
  the user lived in, and the week starts on Monday.

## Decision

**The trigger is a catch-up when the screen is read.** `EnsureRecapsUseCase`
writes the recaps of the closed periods that have none, and the screen calls it
when the user opens the recaps and when the user asks for a refresh. The work
is bounded by the period: fourteen days, eight weeks. A period that already has
its recap is left alone.

There is no operating-system alarm, no background job and no timer. The
alternative - writing the recap of a period at the moment the period closes -
was rejected because it asks the operating system to run our code at a moment
the user may not be there, and because the work it schedules is work that can
be done when the user is already looking.

**The running period is read, never written.** `CurrentRecapUseCase` composes
the recap of the period the user is living in from the facts of the moment, and
does not store it. A stored recap of a running period would be a record of a
day that has not happened yet, and it would have to be rewritten every time the
user completed something.

**The recap is a row in its own table.** `recaps` holds one row per closed
period, keyed by the profile, the period and the start of the period. The
unique index on `(user_id, period, period_start)` is what makes "one recap per
period" a fact of the database rather than a fact of the caller: two
generations of the same period race, and the second one does not rewrite the
record the first one wrote - it is told that the period already has its recap
and is given the one that is there.

**The recap is not synced and is not backed up.** The table is not in the sync
allowlist and not in the backup payload. The recap is derived: it can be rebuilt
from the tasks, notes and tracked time it is made of, and the rebuild is what
the catch-up does when the user reads the recaps on a restored device. Carrying
it would carry a second copy of the user's work, and a copy that can disagree
with the first.

The caveat this decision accepts: only the periods inside the catch-up limit
are rebuilt on a restored device. A device that was off for a month and had its
recaps carried would have a month of recaps; a device that restores without
them has the last fourteen days. The recap is a summary of the recent past, and
that is what the catch-up limit says it is.

**The period is a calendar period in the user's zone.** The window of a day is
read at the start of the day in the user's zone, and the window of a week runs
from Monday to Monday. The window is half-open: the start belongs to the
window, the end belongs to the next one, so every instant is counted exactly
once. The window is twenty-three or twenty-five hours long when the clocks
change, and that is the day the user lived in.

**The recap belongs to the profile.** Every read of the table and every query
that counts what happened inside a window is scoped to the profile, and the
profile reset deletes the profile's recaps.

**One operation is about one profile.** A generation is several reads - the
stored recap of the period, the facts of the window, the write of the record -
and the user can switch to the other profile between them. The profile is
therefore taken once, at the boundary of the operation, and every read and the
write happen under it. An operation that read the facts of one profile and
wrote them into the other would put one person's week into another person's
record, and the unique index would not even notice: the row it wrote is a
legal row of the wrong profile.

## Rationale

- **A recap of a closed period is a fact, and facts are written once.** A task
  completed today does not belong to yesterday's record. Rewriting yesterday's
  recap would make it disagree with itself over time, and the user would have
  no way to tell which version they are reading.
- **The catch-up is cheap because it is bounded.** The number of periods that
  can be missing is the number of days or weeks the device was off, and the
  bound is what makes the number of queries knowable in advance. Fourteen days
  and eight weeks are the two bounds: a fortnight of days covers a weekend
  away, and eight weeks cover a holiday.
- **The trigger follows the user.** The recaps are read occasionally. The user
  opens the screen, and the screen catches up. A background trigger would spend
  the operating system's budget on writing records nobody reads yet.
- **A running period is not a record.** Writing it would mean rewriting it on
  every completion, and a recap that changes under the user's finger is not a
  recap. The user still gets the running period, read live.
- **A derived summary does not need its own copy in a backup.** The backup
  already carries the tasks, the notes and the tracked time; the recap is a
  reading of them, and the reading can be taken again.
- **The calendar period is the period the user lived in.** A day measured by
  adding twenty-four hours to a timestamp drifts by an hour twice a year, and
  then reports a completion in the wrong day.

## Consequences

- The `recaps` table is in the Room schema and not in the sync allowlist and
  not in the backup payload. It is in the profile-reset inventory as a wiped
  table, and the reset reaches it through `RecapDao.deleteAllForUser`.
- The schema version moves from 61 to 62, with an empty auto-migration: the new
  table is additive, and the exported schema of version 62 is committed
  alongside it.
- The recaps of a device that has been off for a month are the last fourteen
  days, not the last month. The limit is the price of not asking the operating
  system to wake the application up.
- A recap that the application wrote before the period was fully reflected in
  the database keeps the facts it recorded. A task that was completed in the
  period but synced into the database afterwards is not in the recap of that
  period, and never will be.
- The screen is the only trigger. A user who never opens the recaps never has
  any, which is the correct answer for a feature nobody asked for.

## Links

- `openspec/changes/periodical-recap/` - the observable behavior of the recaps
- `docs/architecture/backup.md` - the tables a backup carries, and the reasons
  for the ones it does not
- `docs/architecture/wipe-inventory.md` - the tables a profile reset reaches
- `docs/decisions/2026-09-18-backup-format.md` - the format of a backup and
  what it carries
