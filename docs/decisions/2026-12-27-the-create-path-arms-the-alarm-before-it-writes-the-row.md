---
title: "The create path arms the alarm before it writes the row"
date: 2026-12-27
status: accepted
tags: [reminders, tasks, notifications]
---

# Context

The task detail could carry a reminder: the task existed, and the reminder was
written on top of it through the owners of the task's schedule — the reminder
repository, the platform scheduler, the shared mutation lock, the cleanup and
the notification port (`TaskSchedulingDeps`).

The create screen could not. The draft carried no reminder, so a task created
through it could never remind anybody: the only way to get a reminder was to
create the task and then open it and set one. A task the person writes down
with a due date and "15 minutes before" in mind was a task that stayed silent.

The draft now carries the offset it asks for (`TaskDraft.reminderOffset`), and
the save writes the reminder together with the task. That made the order of the
acts a question, because the two halves of a reminder have to agree: the row
that names the moment, and the alarm the platform owns.

The detail path answers it for an existing task: the row is written first, the
alarm is armed second, and an alarm that cannot be armed leaves the row as it
was. The create path has no such "as it was": the task does not exist yet, and
the whole save is one write — the write that can fail.

The order also has to line up with the decision that governs a reminder move:
`docs/decisions/2026-12-15-a-reminder-move-writes-the-row-last.md` — *cancel
the old alarm, arm the replacement, and only then write the row*, because the
row is the cheap, reversible half and the alarm is not.

# Idea

1. **Write the row first, arm the alarm after.** The order the detail path
   uses, copied as it is: the row is written inside the transaction, and the
   alarm is armed once the transaction has committed.
2. **Arm the alarm first, write the row after.** The order a reminder move
   uses, extended to the task itself: the platform's half comes first, and the
   database's half is written only once the alarm exists.
3. **Write the task first, then write the reminder as a second write.** The two
   halves are separated, and a failure of the second leaves the first behind.

Idea 1 is the detail path's order, and it is the wrong order here: the alarm
would be armed for a task the failed save never produced, and the failure would
have to be compensated for by deleting a task that was just created.

Idea 3 leaves the same hole with one more write: a task without the reminder
the person asked for is a task that will not remind anybody, and it is harder to
explain than a refused save.

# Decision

**The create path arms the alarm before it writes the rows, and the save is
all-or-nothing.**

The save is three acts, in this order:

1. **Plan the reminder, and refuse the save if it cannot be kept.** The plan is
   refused — not quietly reduced — in the four cases a reminder cannot be
   kept: the notifications are off, the host cannot arm an alarm, the task has
   no moment to count back from, or the moment has already passed. The plan is
   made before anything is written, so a refusal leaves nothing behind at all.
2. **Arm the alarm.** If the alarm cannot be armed, the save is refused and
   nothing is written. The alarms armed before the refusal are dropped: half a
   reminder is not a reminder.
3. **Write the task and the reminder rows in one transaction.** If the write
   fails, the alarms that were armed for it are dropped right away, and the
   failure leaves neither a task nor a reminder nor an alarm.

The arming and the dropping happen under the shared reminder mutation lock —
the same lock every other owner of a reminder takes, so a reminder written by
the create path is serial with a reminder written by the task detail
(`docs/decisions/2026-12-15-one-lock-for-every-reminder-mutation.md`).

**The refusals are worded once.** The four sentences a refused reminder is made
of live in one place — `ReminderRefusals` — because the task detail and the
task create refuse in the same four cases, and the person who meets a refusal
should read the same words whichever owner refused them. The *codes* stay the
create path's own: they name which door refused, and they are what a caller
reads to tell the four apart.

# Rationale

**Why the alarm goes first.** The alarm is the half the platform owns and
cannot be undone by a row write; the row is the half the database owns and can
be written again. Writing the database's half first means that a failure of
the platform's half has to be undone by a *delete* — of a task that was just
created, with a checklist and attachments under it. Arming first means the
failure of the expensive half happens before the cheap half exists at all.

**Why the order is the same one a reminder move uses.** The move decided that
the row is written last, for exactly the reason this decision arms first: the
row is reversible and the alarm is not. The create path takes the same rule and
applies it one step further out — to the task the reminder belongs to.

**Why the plan is refused rather than reduced.** A reminder that cannot fire is
worse than no reminder: the row would render as a live reminder forever while
nothing ever arrives. A draft that asked for one and got a task that cannot
carry it is a promise the app cannot keep, and the save says so instead of
pretending.

**Why the delivery half is read before the scheduling half.** The scheduler's
capability is the conjunction of the two halves: a host whose notifications are
off cannot arm a reminder that would be seen either. Telling such a user that
their desktop cannot schedule reminders hides the cause they can act on.

**Why the alarm is armed for a row that does not exist yet.** It is armed for
the few milliseconds the write takes. A delivery that fires in that window
finds no row and shows nothing — the same thing an alarm for a deleted task
does. The alternative — writing the task first and arming after — is the hole
this decision closes.

# Consequences

- A task created through the create screen can carry a reminder, and the alarm
  is armed when the task is saved — not when the task is opened afterwards.
- A save that cannot keep the promise is refused with a reason, and leaves
  nothing behind: no task, no reminder row, no armed alarm.
- The refusals a person can meet are the same four in both places, and they
  read the same way in both places.
- A repeating task gets the reminder on the occurrence the save creates. The
  occurrences the rule materialises later are rows of their own and carry a
  reminder only when one is set on them — the same rule the detail path
  follows.
- The create path now depends on the owners of a task's schedule, so the bundle
  is a Koin `single` shared with the task detail: one lock, one scheduler, one
  repository, whichever owner writes a reminder.

# Links

- Code:
  - `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/usecase/CreateTaskFromDraft.kt`
  - `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/util/ReminderRefusals.kt`
  - `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/viewmodel/slot/TaskRemindersSlot.kt`
  - `shared/src/commonTest/kotlin/com/singularity/todo/feature/tasks/domain/CreateTaskFromDraftReminderTest.kt`
- Prior decisions:
  - `docs/decisions/2026-12-15-a-reminder-move-writes-the-row-last.md` — the
    row is written last, because it is the reversible half
  - `docs/decisions/2026-12-15-one-lock-for-every-reminder-mutation.md` — one
    lock for every reminder mutation
  - `docs/decisions/2026-10-07-reminders-capability-gate.md` — the two halves
    a reminder needs
- Architecture: `docs/architecture/reminders-and-notifications.md`
