# Desktop commands and their shortcuts

The Desktop keyboard and the command palette are two adapters over one command
model. This page is the table of what the app binds, and the audit of what it
deliberately does not bind.

The decision behind the model is
`docs/decisions/2026-12-27-the-command-model-is-one-thing-with-many-adapters.md`.
The decision behind the keyboard is
`docs/decisions/2026-12-28-the-keyboard-belongs-to-the-keymap-runtime.md`:
the chords are resolved by `gazon1/keymap-runtime`, and the commands belong
to the app.

## The table

| Command id | Title | Shortcut | Published by | Navigates | Takes the focus |
|---|---|---|---|---|---|
| `palette.open` | Command palette | `Ctrl+Shift+P` | the shell | no | no |
| `task.create` | New task | `Ctrl+N` | the shell | yes | no |
| `search.open` | Search | `Ctrl+F` | the shell | yes | no |
| `settings.open` | Settings | `Ctrl+,` | the shell | yes | no |
| `task.toggleComplete` | Complete task / Reopen task | `Ctrl+Enter` | the task detail screen | no | no |
| `task.title.edit` | Edit title | `Ctrl+E` | the task detail screen | no | yes |
| `task.schedule.today` | Schedule for today | `Ctrl+1` | the task detail screen | no | no |
| `task.schedule.tomorrow` | Schedule for tomorrow | `Ctrl+2` | the task detail screen | no | no |
| `task.schedule.open` | Open the date picker | `Ctrl+D` | the task detail screen | no | yes |
| `task.priority.open` | Change priority | `Ctrl+P` | the task detail screen | no | yes |
| `task.delete` | Delete task | `Ctrl+Backspace` | the task detail screen | no | no |

The titles are localized; the ids are not. An id is the *name* of a command for
as long as the command exists, and it is what a test and a palette row name
the same thing by — but a name is not an identity. The identity of a command
is its `CommandKey`, the instance a publisher hands over, and a lookup that
found a handler by id would be a lookup by name: two commands may carry the
same id, and dispatch must not confuse them.

`task.title.edit` is the command that **takes the focus for itself** by
turning the title of the task on screen into a field and putting the caret in
it, so the focus belongs to the command and not to the screen it was asked
from. The two commands that open a sheet — `task.schedule.open` and
`task.priority.open` — take it for the same reason: a sheet is a surface of
its own, and on the Desktop it is a window of its own that owns the focus
while it is up.

**One key is not a command.** `Ctrl+Q` leaves the app, and it is not a command
of the app: it has no command id, no palette row, and no place in the table
above. It is bound in the app's own scope of the keymap — the scope that is in
force in every context — so it is offered while a field owns the keyboard and
while the palette is open: quitting is the window's own business, it takes
nothing away from a person who is typing (nothing is typed into a window that
is closing), and a window that asked first would keep a person in a field they
cannot leave — the field is gone with the window either way.

## The command is named by its key

The **key** of a command is its identity; the id is its *name*. Two commands may
go by the same name — the name is what a person reads and what the docs write
down — and they are two commands, each with its own handler.

Every surface therefore addresses the command by the key:

- the palette draws a `CommandEntry`, which carries the key of the command and
  not its payload and not its handler, and the row the person picks hands that
  key to the dispatcher;
- the keyboard resolves a chord to an action id of the keymap runtime, and the
  desktop adapter maps that action id to the *key* of a command — the token is
  the app's own word for the command, and the token of one command is never the
  token of the other, even when the two go by the same name;
- the dispatcher finds the action by the key itself, and runs it with the
  payload its own action carries.

A surface that addressed the command by its name would run the handler of the
other command that goes by it — and the name is not the thing that runs.

## The conflict audit

### Where the key is read

Compose gives a key event to the **focus chain**: to the node that holds the
focus and to its ancestors, from the root down. When nothing holds the focus
there is no chain, and no `onPreviewKeyEvent` in the tree is ever asked — and
that is not an edge case on the Desktop. It is what a window looks like
between a click on a list row and a Tab: the click moved the pointer, not the
focus, and "complete *this* task" is asked by exactly that person.

So the shortcut is read **at the window**, which sees every key, and the window
hands it to the shell over a seam that holds nothing but a handler:
`DesktopShortcutDispatch` (`shared/src/jvmMain/.../shell/`). The shell
installs its handler into the seam on every recomposition, because the handler
reads the state of the moment — whether the palette is open, whether a text
field owns the keyboard. A handler installed once would answer with the state
it was built with.

The seam carries no state, no screen and no task: the handler belongs to the
shell, and the shell asks its own dispatcher — so a shortcut and a palette row
run the same command through the same path. `Ctrl+Q` is the one key that is not
a command: the keymap resolves it and the shell answers it by leaving the app,
and it is deliberately *not* a command — it has no id, no palette row and no
place in the table above.

### The chords are resolved by the keymap runtime

The seam does not decide *which* chord was pressed. That is the job of
`gazon1/keymap-runtime`: the strokes, the chords, the sequences, the scopes
and the priority between the scopes are the library's, and the app publishes
them a configuration at a time.

The scopes of the app are the states of the app as far as the keyboard is
concerned, and they are a chain:

| Scope | The chords it holds |
|---|---|
| `app` | the chord that leaves the app |
| `app.any` | the chords that stay available in every context — the palette's own chord |
| `app.idle` | the chords of the app-wide commands |
| `app.screen` | the chords of the commands of the screen on top |

The path of the scopes that are active is what says which chords are on
offer, and it is the shell that says which path is active: the palette being
open leaves the path at `app`, a field that owns the keyboard leaves it at
`app.any`, and nothing in particular leaves the whole chain in place. The
rule "the shortcuts stand down while the person is typing" is therefore not a
special case in a matcher — it is the scope path, and the palette's own chord
is the one that lives above the typing context.

The chords themselves are written down once, in `DesktopKeymapBindings`, in
the notation of the library. The window menu, the palette's shortcut column
and the resolver all read that one table, so they cannot disagree about which
key does what.

The Desktop test harness is the window in a test: `DesktopWindowShortcuts`
holds the seam, and `pressShortcut` asks the window before the Compose tree,
the way a real window asks its preview handler before the tree.

### The window menu already binds half of these

The Desktop window menu (`File`, `Edit`) binds `Ctrl+N`, `Ctrl+,` and `Ctrl+F`
for *New Task*, *Settings* and *Find*. The command table uses the same three
keys for the same three actions, and the palette prints them. The menu and the
keyboard therefore cannot disagree about *which* key does what.

They are two bindings that happen to agree, not one binding read twice: the
menu item runs the command, and the command runs through the dispatcher. The
menu is an adapter of the command table today — `New Task`, `Settings…` and
`Find` are the commands `task.create`, `settings.open` and `search.open`,
and the table above is the audit that keeps the two from drifting apart.

### The keys the app never takes

`Tab`, `Enter`, `Space`, `Delete`, `Escape` and the plain letter keys are never
intercepted by the app-wide handler.

- `Tab` and `Shift+Tab` belong to the focus traversal
  (`Modifier.tabMovesFocus`, and Compose's own traversal everywhere else).
- `Enter` belongs to the field that has the focus — it submits, or it inserts a
  line. `Ctrl+Enter` is a different key event, and only that one is a command.
- `Space` belongs to the button that has the focus.
- `Delete` and `Backspace` belong to the field being typed into. The app binds
  `Ctrl+Backspace` and only that.
- `Escape` belongs to the sheet or the dialog that is open (`RelatedTaskPickerSheet`
  closes itself with it).
- A plain letter is text. Every shortcut in the table carries a modifier, so a
  letter typed into a field is never a command.

### The text editors keep their own keys

A field that holds the focus says that it owns the keyboard
(`Modifier.keyboardOwnedByTextEntry`), and the app-wide handler stands down
while it does. So:

- `Ctrl+B`, `Ctrl+I`, `Ctrl+U` and the rest of the rich editor's own shortcuts
  stay with the editor;
- `Ctrl+Backspace` (delete the word before the caret) and `Ctrl+Enter` (insert a
  line) in a text field stay with the field;
- the app's `Ctrl+Enter`, `Ctrl+Backspace` and `Ctrl+P` fire only when no field
  owns the keyboard.

Saying it is the field's own job, and a field that forgets it is a field that
loses the keys it should have kept: the checklist's "Add item…" field, the
subtask's "Add subtask…" field, the estimate sheet's minutes field, the two
fields of the recurrence sheet and the project picker's search field all say
it. Every field of the app says it — the notes title, the search fields, the
pickers, the chat input, the project editor, the tag dialog and the rest —
because the alternative is a field where `Ctrl+Backspace` deletes the task
the person is writing a checklist item for, or where `Ctrl+F` navigates away
from the note that is being written and takes the text with it.

The one exception is the palette's own shortcut: `Ctrl+Shift+P` opens the
palette even while a field owns the keyboard. It is a chord that opens an
overlay, so it takes no keystroke away from the person typing, and the palette
is where a person goes precisely when they do not know the shortcut they need.
Every other shortcut in the table above still stands down — they navigate away
from the field.

The one thing the editor does not own is its *root* node's focus: the modifier
is applied to the editor surface, and a focus change on that surface is what
publishes the ownership.

### Keys reserved by the operating system

`Ctrl+N`, `Ctrl+F`, `Ctrl+P`, `Ctrl+D` and `Ctrl+1`/`Ctrl+2` are reserved by
some other applications (a browser, a terminal, a window manager). Inside this
window they are the app's: a desktop application owns its window's keys, and
the bindings here are the ones the window menu already showed, so the person
learns them from the menu rather than from a shortcut they cannot discover.
`Ctrl+P` (print) and `Ctrl+D` (bookmark) are the two that are *not* in the
menu; they are bound because the task workflows need a key for the priority and
the date picker, and the alternatives — `Ctrl+Alt+P`, `Ctrl+Alt+D` — are
harder to remember than the key they replace.

`Ctrl+E` is not reserved by any of them. It is the key for editing the title
of the task on screen, and it is the only key the app binds that is not in the
window menu: the menu lists the destinations, not the operations on the task
that is on screen.

### Nothing is bound twice

The command scope is: the app's commands, then the screen on top's commands. A
screen publishes commands that act on what it shows, and the shell publishes the
commands that are true everywhere. The two sets do not overlap today. The
dispatcher resolves a shortcut against the *combined* list, and there the screen
on top comes first: the screen the person is on is the one that carries what
the command acts on, so its action is the one that runs — the same order the
scope follows when it offers the commands. The table above is the audit that
keeps the two sets from colliding: no id and no shortcut appears twice.

"The screen on top" is the screen the navigation draws on top, not the screen
that published last. The navigation hands every screen its *place* — a path of
one number per level, from the outermost stack down to the screen — and the
scope offers the commands of the publisher whose place is the furthest along.
That is what keeps a screen that composes late (a transition redrawing the
entry under the top one) from taking the commands of the screen above it. The
place is read when the screen is composed, so a screen that moves in the
navigation is told where it stands now.

A screen that has left the navigation has no place in it. A pop does not take
the screen away at once: Navigation 3 keeps the outgoing scene in the
composition for the length of the transition, so the screen that left is
drawn, composed, and publishing — and its commands are the commands of a
screen that is no longer there. Its place is marked as gone, and a gone place
is below every place a screen that is still in the navigation has: the screen
under it takes the commands back while the transition is still running.

## The palette's focus lifecycle

The palette is an overlay over the screen that was on top, and it borrows the
focus while it is open. The lifecycle has four steps, and each of them is one
decision:

1. **The capture.** When the palette opens, the shell remembers the control
   that had the focus. The controls that can be remembered opt in by carrying
   `Modifier.restorableFocus()` (`FocusRestoreRegistry`). Every field that owns
   the keyboard does — the task title, the task description, the subtask row,
   the estimate and recurrence sheets, the project search, the body of a note —
   because the palette may be opened over any of them, and a field it does
   not know about is a field the focus cannot go back to. The registry follows
   the focus:
   a target that takes the focus is the one to give it back to, and a target
   that gives it up stops being the one — it may stay on the screen, but the
   person has moved on, and a palette that gave the focus back to it would
   take the focus away from the control the person is on.
2. **The borrow.** The palette's search field asks for the focus once, when
   the palette appears, and does not take it back on a recomposition or on a
   query change.
3. **The hand-back.** Escape, a click outside the panel, and a command that
   neither takes the focus for itself nor navigates give the focus back to the
   captured control. The request is made *before* the palette leaves the
   composition: a palette that is removed first takes the focus with it, and
   the control under it never gets it back.
4. **The fallback.** When the captured control is gone — the screen it was on
   navigated away, or the field it was is no longer there — the focus goes to
   the shell's own menu button. It is on every screen, in the same place, and
   always focusable: a fallback that depended on what the screen under the
   palette happened to draw would not be a fallback. The same fallback answers
   for a focus that is on a control the registry does not know: there is no
   control to give the focus back to, and the last one that held it is not the
   one that holds it now.

A command that navigates hands nothing back: the destination's own focus
policy (#3922) decides where the focus goes, and a palette that forced the
focus back to a control of the old screen would take it from the new one.

### A command that takes the focus for itself

Some commands open a field to type into, and the focus there belongs to the
command and not to the screen. `task.title.edit` is one: it turns the title of
the task on screen into a field and puts the caret in it.

The commands that open a sheet say the same thing: the sheet owns the focus
while it is up, and a hand-back to the control under the palette would either
be refused by the window that holds the focus or take the focus out of the
sheet.

Such a command says so — `CommandAction.takesFocus` — and the palette honours
it by handing nothing back. The hand-back would move the focus to the control
the palette was opened from, and that would take the caret straight out of the
field the command had just opened.

The order matters too: the command runs *before* the palette lets go of the
focus, and the palette is closed afterwards without a hand-back. A palette
that closed first would take the field's focus with it.

### A field that is blurred by the overlay stays a field

The task detail's title is text until it is tapped, and the tap turns it into
a field. The field closes when it loses the focus — unless the focus went to
the palette: the person is still in that field, one layer down, and the
palette gives the focus back when it closes. The shell says that an overlay is
up through `LocalFocusOverlayHolder`, and the field asks.

## The typed command model

A command is three things that belong together, and the type system holds them
together:

- **the key** — `CommandKey<P>` is the identity of the command and the type
  of the payload it takes. It is the identity at runtime as well: two keys
  with the same name are two commands, and a registry that matched by name
  would run the handler of one payload type with the payload of another;
- **the description** — `AppCommand<P>` is the key, the title and the
  keywords: what the command *is*, apart from whether it can run;
- **the offer** — `CommandAction<P>` is the description, the availability and
  the handler: what the command is *here and now*.

A command that takes no payload says so with `NoPayload` rather than with a
nullable one, and a command that takes the day it schedules for
(`ScheduleDay`) cannot be handed a task id: the compiler reads the key and
the payload at the same call site.

The payload of a scheduling command is the day the command *means* and not the
date that day happens to be: the date is read when the command runs, so a
screen that stays open across the local midnight writes the day the command
ran on and not the day it was opened on.

The type erasure that a registry of many payload types needs is inside the
dispatcher and nowhere else: `CommandDispatcher.execute(key, payload)` finds
the action by the key itself and hands the payload back to the handler in the
one place where the key says what the payload is.

### What the palette sees

The palette is a list, and a list sees a projection: `CommandEntry` carries
the identity, the title, the keywords and the availability — and no payload and
no handler. A palette that could reach a handler could decide what a command
means; a palette that could build a payload could decide what a command acts
on. The palette names a command, and the command is run through the
dispatcher.

The availability of an entry is a question and not a value: the entry asks the
action, and the action asks the state of the moment. A command that stopped
being possible is not offered any more, without waiting for anybody to
publish it again.

## How a command is added

1. **The key.** The feature that owns the command declares its key, with the
   type of the payload it takes.
2. **The action.** A command runs an existing app-owned action — an intent the
   coordinator understands, a sheet the editor opens, a destination the
   navigator opens. A command that writes a task itself is a command that has
   duplicated the task's rules.
3. **The availability.** A question, not a value: `CommandAction` holds a lambda,
   and the lambda is asked again when the command is about to run.
4. **The publisher.** A screen publishes the commands that act on what it shows
   (`PublishCommands`); the shell publishes the app-wide ones. On Android the
   scope is `null`, so publishing is a no-op there.
5. **The row in the table above**, and a unit test for the search ranking if the
   command has keywords.

## Where the code is

| What | Where |
|---|---|
| the model | `shared/src/commonMain/kotlin/com/singularity/todo/core/commands/` |
| the task commands | `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/commands/TaskCommands.kt` |
| the keyboard owner and the focus registry | `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/focus/` |
| the chord table, the keymap, the palette, the app commands | `shared/src/jvmMain/kotlin/com/singularity/todo/shell/commands/` |
| the shell wiring | `shared/src/jvmMain/kotlin/com/singularity/todo/shell/DesktopShellNav3.kt` |
| the tests | `shared/src/commonTest/kotlin/com/singularity/todo/core/commands/`, `desktopApp/src/jvmTest/kotlin/com/singularity/todo/shell/commands/` |
