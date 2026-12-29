# Desktop app commands — Observable Behavior

**capability:** `desktop-commands` | **status:** accepted

---

## ADDED Requirements

### Requirement: REQ-CMD-001

A command **SHALL** have one stable identity that every adapter uses, and that
identity **SHALL** be independent of the words the person reads. The identity
of a command **SHALL** be the key it carries — the key instance itself — and
the command id it carries **SHALL** be the *name* of the command: it **SHALL
NOT** be used to look a command up or to run one.

**Rationale:** two adapters that answer to two ids for one action are two
commands that can drift apart. The title is a word in a language, and a
language changes; the id is not. And a name is not an identity: two commands
may go by the same name, and a lookup by name would run the handler of the
other one.

**Test coverage:** the command ids are asserted by the palette tests, which
address a row by its command rather than by its position, and the identity is
asserted by the unit tests of the projection and of the dispatcher.

#### Scenario: The shortcut and the palette name the same command

- **Given** a command that the keyboard can run
- **When** the same command is found in the palette
- **Then** both name it by the same identity

#### Scenario: The name of a command is not its identity

- **Given** two commands that share a name
- **When** one of them is run by its key
- **Then** only its own handler runs

---

### Requirement: REQ-CMD-002

A command's availability **SHALL** be evaluated against the current context, and
**SHALL** be evaluated again at the moment the command runs.

**Rationale:** a list drawn a moment ago is not authority. The task may have
been closed, the selection may have changed, the sheet may already be open. A
command that runs on a stale answer writes to a world that is no longer there.

**Test coverage:** a unit test that a command whose availability changed
between listing and execution runs nothing.

#### Scenario: A command that stopped being possible does not run

- **Given** a command that was listed while it could run
- **And** the screen it acted on left the screen
- **When** the command is executed
- **Then** nothing happens

---

### Requirement: REQ-CMD-003

The keyboard adapter and the palette adapter **SHALL** run a command through the
same execution path, and **SHALL** produce the same outcome.

**Rationale:** the shortcut that opens the create screen *here* and the palette
entry that opens it *there* are the same command, and two implementations of one
command drift — one knows a route the other does not, one carries a
confirmation the other does not.

**Test coverage:** a Desktop test that runs one command by shortcut and the
same command by palette and asserts the same screen.

#### Scenario: Both ways of asking reach the same screen

- **Given** a command that opens a screen
- **When** it is run by its shortcut
- **And** the same command is run from the palette
- **Then** both arrive at that screen

---

### Requirement: REQ-CMD-004

The palette **SHALL** be an overlay over the screen that was on top, and **SHALL NOT**
be a destination the app navigates to.

**Rationale:** the screen underneath the palette is still there when the
palette closes, and the person returns to it rather than to a page they had to
navigate back from.

**Test coverage:** a Desktop test that the screen under the palette is still
present after the palette closes.

#### Scenario: The screen underneath survives the palette

- **Given** a screen with a task on it
- **When** the palette is opened and closed
- **Then** the screen with the task is still on top

---

### Requirement: REQ-CMD-005

Opening the palette **SHALL** capture the current focus owner, **SHALL** move the
focus into the palette's search field exactly once, and **SHALL** return the
focus to the captured owner when the palette closes without running a command
that takes the focus for itself and without navigating. When the captured owner
no longer exists, the palette **SHALL** give the focus to a deterministic
fallback that is always present.

**Rationale:** a palette that pulled the focus back on every keystroke would
fight the person who moved it, and a palette that dropped the focus on the
floor would leave the person with nowhere to type. The primary-input policy of
the screen underneath is not replaced by this; the palette borrows the focus
for as long as it is open.

**Test coverage:** Desktop tests that assert the focus is in the search field
after the palette opens, that it stays there while the query is typed, and
that closing the palette gives the focus back.

#### Scenario: The focus enters the search field once

- **Given** the palette is opened
- **Then** the search field holds the focus
- **When** the person types a query
- **Then** the search field still holds the focus

#### Scenario: Closing gives the focus back

- **Given** the palette was opened from a control that still exists
- **When** the palette is closed without running a command
- **Then** that control holds the focus again

#### Scenario: A command that navigates leaves the focus alone

- **Given** the palette ran a command that opens another screen
- **Then** the focus follows the destination's own policy
- **And** it is not forced back to the control the palette was opened from

#### Scenario: A control that is gone leaves the focus somewhere certain

- **Given** the palette was opened from a control that no longer exists
- **When** the palette is closed without running a command
- **Then** the focus is on the shell's own menu button
- **And** it is not left on the floor

---

### Requirement: REQ-CMD-006

The palette **SHALL** list the commands that can run in the current context,
**SHALL** search them by their title and by their keywords, and **SHALL** show
the effective shortcut beside each of them.

**Rationale:** a person who does not know the shortcut is the person the palette
exists for, so the shortcut is shown rather than hidden; and a command that
cannot run is not an answer to "what can I do here".

**Test coverage:** unit tests for the ranking rules, and a Desktop test that a
query narrows the list and that a query nothing matches leaves an empty state.

#### Scenario: A keyword finds a command whose title does not carry it

- **Given** a command titled "Search"
- **And** a keyword "find"
- **When** the person types "find"
- **Then** that command is in the list

#### Scenario: A command that cannot run is not listed

- **Given** no task is on screen
- **When** the palette is opened
- **Then** no task command is in the list

#### Scenario: A query nothing matches says so

- **Given** the palette is open
- **When** the query matches no command
- **Then** the palette shows an empty state

---

### Requirement: REQ-CMD-007

While a text field or a rich-text editor holds the focus, **SHALL** the
app-wide shortcuts stand down, and **SHALL** the field keep its own keys —
including the keys it uses for formatting, selection and line breaks. The
palette's own shortcut **SHALL NOT** stand down: it opens an overlay over the
screen, it takes no keystroke away from the field, and the palette is where a
person goes when they do not know the shortcut they need.

**Rationale:** a shortcut that fired while the person was typing would take a
keystroke away from the field. The keys the editor has are the product's, and
a global handler would take them away.

**Every field of the task screen** — the checklist's "Add item…" field, the
subtask's "Add subtask…" field, the estimate sheet's minutes field, the two
fields of the recurrence sheet and the project picker's search field —
**SHALL** say that it owns the keyboard while it holds the focus. A field
that does not say so loses the keys it should have kept, and `Ctrl+Backspace`
— the delete-the-task command — would delete the task the person is writing a
checklist item for.

**Test coverage:** a Desktop test that a shortcut does not run while a field
owns the keyboard, and that it runs when nothing owns it.

#### Scenario: A shortcut stands down for a field

- **Given** the title of a task is being edited
- **When** the shortcut for completing the task is pressed
- **Then** the task is not completed

#### Scenario: The same shortcut runs when nothing owns the keyboard

- **Given** the title of a task is not being edited
- **When** the shortcut for completing the task is pressed
- **Then** the task is completed

#### Scenario: The palette opens from the field being typed in

- **Given** the title of a task is being edited
- **When** the palette's shortcut is pressed
- **Then** the palette opens
- **And** the typing goes to the palette's own field

#### Scenario: A field of the task screen keeps the keys it should have kept

- **Given** the checklist of the task on screen is open and its "Add item…"
  field holds the focus
- **When** the shortcut for deleting the task is pressed
- **Then** the task is not deleted

---

### Requirement: REQ-CMD-008

The commands that act on a task **SHALL** act on the task the screen on top
shows, and **SHALL** do nothing at all when there is no such task.

**Rationale:** "the focused task" needs one answer, and the screen that shows a
single task is the only place in the app that has one. A command that acted on
some other task — the last one opened, the first in the list — would act on a
task the person cannot see.

**Test coverage:** a Desktop test that the task commands are absent with no
task on screen and present with one.

#### Scenario: No task, no task commands

- **Given** a list of tasks and no task open
- **When** the palette is opened
- **Then** no command that acts on a task is offered
- **And** the shortcut of such a command does nothing

---

### Requirement: REQ-CMD-009

The Desktop keyboard and the palette **SHALL NOT** change Android behaviour.

**Rationale:** the model is shared so that the *identity* of a command is one
thing, not because Android needs the feature. Android has no keyboard adapter
and no palette, so the publishing is a no-op there.

**Test coverage:** the existing Android and shared task tests are unchanged and
still pass.

#### Scenario: Android is unaffected

- **Given** the app on Android
- **When** a screen that publishes commands is composed
- **Then** nothing about the screen's behaviour changes

---

### Requirement: REQ-CMD-010

A command that opens a field to type into, or a modal surface that owns the
focus while it is up, **SHALL** take the focus for itself, and the palette
**SHALL NOT** hand the focus back to the control it was opened from when such a
command runs. The command **SHALL** run before the palette closes.

**Rationale:** the caret belongs to the field the command opened, and the focus
belongs to the surface the command opened. A hand-back would move the focus to
the control the palette was opened from and take the caret out of the field,
or take the focus out of a sheet that owns it — and a palette that closed
first would take the field's focus with it. A command that opens neither
keeps the hand-back: the focus there belongs to the screen the command was
asked from.

**Test coverage:** a Desktop test that runs the command that edits the title
from the palette and asserts that the title field holds the focus afterwards,
and a Desktop test that runs the commands that open the date and the priority
sheet and asserts that the sheet is up and that the control under the palette
does not take the focus back.

#### Scenario: A command that opens a field keeps the caret in it

- **Given** the palette is open over a task
- **When** the command that edits the title is run
- **Then** the title is a field
- **And** that field holds the focus

#### Scenario: The keyboard's way of the same thing

- **Given** a task is on screen and nothing is being typed into
- **When** the shortcut for editing the title is pressed
- **Then** the title is a field
- **And** that field holds the focus

#### Scenario: A command that opens a sheet leaves the focus to the sheet

- **Given** the palette is open over a task
- **When** the command that opens the date sheet is run
- **Then** the sheet is up
- **And** the control the palette was opened from does not hold the focus

---

### Requirement: REQ-CMD-011

The Desktop keyboard **SHALL** resolve its bindings through the keymap runtime
of the library, and the app **SHALL NOT** keep a second mechanism that matches
key events with bindings, resolves them or decides which one wins. The runtime
**SHALL** own the strokes, the chords, the sequences, the scopes and the
priority between the scopes; the app **SHALL** own which command every chord
runs and which scopes are active.

**Rationale:** the app was about to own a smaller version of a library that
already exists: the same concepts, the same edge cases, and the same bugs
found twice. The rule "the shortcuts stand down while the person is typing" is
a scope path in the library, not a special case in a matcher.

**Test coverage:** unit tests of the adapter: the chord of an app command runs
it, the chord of the screen on top runs the command of that screen, the chords
stand down while a field owns the keyboard, the chords of a screen that left
are taken away, and a key without a chord runs nothing.

#### Scenario: The chord of a command runs the command

- **Given** a command of the app with a chord
- **When** the chord is pressed
- **Then** the command runs through the dispatcher

#### Scenario: The chords stand down while a field owns the keyboard

- **Given** a field that owns the keyboard
- **When** the chord of a command that navigates away is pressed
- **Then** the command does not run
- **And** the chord of the palette still opens the palette

#### Scenario: The chords of a screen that left are gone

- **Given** a screen on top with commands of its own
- **When** the screen leaves and its chord is pressed
- **Then** nothing runs

---

### Requirement: REQ-CMD-012

A command's identity **SHALL** carry the type of the payload the command takes,
and the public API **SHALL NOT** offer a way to pair a command with a payload
or a handler of another type. The erasure that a registry of commands of
different payload types needs **SHALL** stay inside the implementation.

**Rationale:** a command that is handed the wrong payload writes to a world it
does not belong to, and the mistake is invisible until it is made. With the
type in the key, the compiler reads the key and the payload at the same call
site.

**Test coverage:** unit tests that the typed path runs the handler of the key
that was named, that two keys with the same name are two commands, and that
the availability is asked again before the typed path runs anything.

#### Scenario: A command runs with the payload its key names

- **Given** a command that takes the day it means, and not the date that day
  happens to be
- **When** it is run with that day
- **Then** its handler receives that day

#### Scenario: Two commands with the same name are two commands

- **Given** two commands that share a name
- **When** one of them is run
- **Then** only its own handler runs

---

### Requirement: REQ-CMD-013

The palette **SHALL** consume a projection of the registered commands that
carries the identity, the title, the keywords and the availability, and
**SHALL NOT** carry the payload or the handler of a command. The command the
person picks **SHALL** be run through the dispatcher, and every other
invocation surface **SHALL** go through the same dispatcher.

**Rationale:** a palette that could reach a handler could decide what a
command means, and a palette that could build a payload could decide what a
command acts on. Both are the business of the command, and the palette has
none.

**Test coverage:** a Desktop test that runs one command by its chord and the
same command by a row of the palette and asserts the same outcome, and unit
tests of the projection.

#### Scenario: The palette runs the command it names

- **Given** a command of the task on screen
- **When** the row of that command in the palette is clicked
- **Then** the command runs through the dispatcher
- **And** the chord of the same command runs it too

#### Scenario: A command that cannot run is not offered

- **Given** a command that cannot run
- **When** the palette is opened
- **Then** that command is not in the list
