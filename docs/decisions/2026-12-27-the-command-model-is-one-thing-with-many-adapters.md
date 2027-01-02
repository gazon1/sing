---
title: "The command model is one thing with many adapters, not a framework with one adapter"
date: 2026-12-27
status: accepted
tags: [desktop, commands, keyboard, focus]
---

# Context

Two Desktop features were asked for at once (#3951, #3952): a set of
context-aware keyboard commands for the task workflows, and a searchable
command palette that runs the same commands without the person having to know
the shortcut.

Read separately, each of them is a small piece of Desktop UI. Read together,
they are the same piece of UI twice — and the temptation in that situation is
the familiar one: the shortcut opens the create screen *here*, and the palette
opens it *there*, and the two copies drift the way two copies always drift.
The drift is not visible in a screenshot; it shows up as a shortcut that opens
the create screen without the prefill, or a palette entry that skips the
confirmation the button asks for.

The two issues say the same thing about the seam between them:

- *"a command must not have separate identities or duplicated business logic
  depending on whether it is invoked from a shortcut or the Command Palette"*
  (#3951);
- *"Use one command identity and execution path for keyboard shortcuts and the
  palette"* (#3952).

And both of them say what the shared model must **not** become:

- *"Do not introduce a generic command framework solely for this issue. Any
  shared command model must be justified by the concrete consumers in #3951 and
  #3952 and remain limited to their demonstrated needs."* (#3951);
- *"Do not create a global singleton owning screen state, a second application
  state store, or a generic plugin/extension system."* (#3952).

So the model is needed, and it is needed *small*. The question this record
answers is where its edges are.

# Idea

1. **One command, many adapters.** A command has an id, a title, keywords and
   a shortcut; the keyboard and the palette are two ways of *asking* for it, and
   one way of *running* it.
2. **The command holds no state.** Availability is a question asked when the
   command is about to run, not an answer stored when it was listed. A command
   that acts on a task reads the task's id from the screen's state at the
   moment it runs.
3. **The screen publishes, the shell dispatches.** A screen owns the commands
   that act on what it shows; the shell owns the commands that are true
   everywhere. Both publish into the same scope, and the scope hands them to
   whichever adapter is asking.
4. **The shortcut is a token, not a platform key code.** `Ctrl+Shift+P` is
   written once and read the same by the keyboard adapter, by the palette's
   "effective shortcut" column, and by the documentation.
5. **A local matcher, not a dependency.** The palette's search is four rules
   long. A fuzzy-matching library is a dependency to keep up to date for a job
   that fits in a screenful of code and a unit test.

# Decision

**The command model is `core/commands`, it is owned by the app, and it is
limited to what the two adapters need.** Seven files:

| File | What it owns |
|---|---|
| `CommandId` | the name of the command — a dotted path, not a display string |
| `CommandShortcut` | the shortcut as a token, with its modifiers and the name a person reads |
| `AppCommand` | id, title, keywords, optional shortcut — the half that does not change with the screen |
| `CommandAction` | availability (a question), the action (a closure), whether the command navigates, and whether it takes the focus for itself |
| `CommandScope` | who published what: the holder, the local, and the publishing composable |
| `CommandDispatcher` | the one path a command runs through |
| `CommandSearch` | the palette's ranking rules |

**Availability is asked twice.** The palette lists the commands that *can*
run; the dispatcher asks again when a command is about to run. A command whose
world changed between the drawing and the pressing runs nothing. This is why
`CommandAction` holds a lambda rather than a boolean.

**The task detail screen is the focused task.** The commands that act on *a
task* are published by the screen that shows one task — the detail screen. A
screen that shows a list has no single subject, so it publishes no task
commands, and the answer to "what happens when nothing is selected" is
therefore deterministic and empty: the command is not offered, and pressing its
shortcut does nothing at all.

**The screen on top is the screen the navigation draws on top.** The scope
offers the commands of the app and the commands of one screen: the one on top.
"On top" is a fact about the navigation, and the navigation is what answers
it. Every publisher says where its screen sits — a *place*, a path of one
number per level of the navigation, from the outermost stack down to the
screen — and the scope keeps the commands of the publisher whose place is the
furthest along. A screen of a nested graph is deeper than the screen that
holds it, and is drawn over it.

A screen that has left the navigation has no place in it. A pop does not take
the screen away at once: Navigation 3 keeps the outgoing scene in the
composition for the length of the transition, so the screen that left is
drawn, composed, and publishing — and its commands are the commands of a
screen that is no longer there. Its place is marked as gone, and a gone place
is below every place a screen that is still in the navigation has, so the
screen under it takes the commands back while the transition is still
running.

The alternative — the screen that published last is the screen on top — is
wrong in a way that only shows up under load. A screen below the one on top
can compose later: a transition redraws the entry underneath, a screen is
composed for the first time after the one above it already published. The
scope would then offer the commands of the screen *underneath*, and a
shortcut or a palette row would act on a screen that is not on top.

So the place is read from the navigation boundary, where the order of the
entries being drawn is known, and it is read when the screen is composed: an
entry outlives the stack it was made for, and a place read once would go
stale the moment the stack moved. The holder itself stays ignorant of
navigation — it compares places and nothing else, which keeps it a holder and
not a second navigation state. The alternatives (a counter of publications, a
timestamp, a heuristic over the order in which the screens happened to
compose) are all guesses about a fact the navigation already knows.

> **Amended 2026-12-27.** The first version of this record left one question
> open: which screen's commands the scope offers when several screens have
> published. The answer given above — the screen the navigation draws on top,
> by the place the navigation hands it — replaces the earlier answer, which
> was the screen that published last. The same amendment answers the screen
> that left the navigation: its place is marked as gone, so a transition that
> is still drawing it does not keep its commands on offer. The rest of this
> record — the model, the adapters, the availability question, the focus
> lifecycle — stands.
>
> **Amended 2026-12-28.** The id of a command is its *name*, and not its
> identity: the identity is the `CommandKey`, and two keys may carry the same
> name. Every surface addresses the command by the key — see
> `2026-12-28-the-keyboard-belongs-to-the-keymap-runtime.md`.
>
> **Amended 2026-12-29.** The flag `takesFocus` covers a command that opens a
> modal surface and not only a command that opens a field. A sheet is a surface
> of its own, and on the Desktop it is a window of its own that owns the focus
> while it is up. The rule is the one the field already had — the command runs
> first, and the palette hands nothing back — and the reason is the same too: a
> hand-back would take the focus out of the surface the command had just
> opened, or be refused by the window that holds it.

**Nothing in `core/commands` knows what a command does.** A command's action is
the closure the publisher gave it. The task commands are built in
`feature/tasks/presentation/commands` and delegate to the coordinator's own
intents and the editor's own sheets — the palette contains no task logic, and
the shortcut contains no task logic either.

**Android is unaffected.** The scope and the keyboard-owner holder are
composition locals that are `null` on Android, so publishing is a no-op there
and no Android behaviour changes. The command model lives in `commonMain`
because the *identity* is shared, not because Android needs the feature.

**The keyboard adapter is Desktop-only and lives in `jvmMain`.** The key
tokens, the palette and the shell wiring are JVM Desktop. The palette's
overlay is a sibling of the shell's drawer rather than a child of the screen
underneath it, so the keys it handles cannot reach the shell's own handler.

**The shortcut is read at the window, not in the tree.** Compose gives a key
event to the *focus chain*: to the node that holds the focus and to its
ancestors. When nothing holds the focus there is no chain, and no
`onPreviewKeyEvent` in the tree is ever asked. On the Desktop that is not an
edge case: it is what a window looks like between a click on a list row and a
Tab — the click moved the pointer, not the focus, and "complete *this* task"
is asked by exactly that person. So the window reads the key and hands it to
the shell over a seam that holds a handler and nothing else
(`DesktopShortcutDispatch`): no state, no screen, no task. The shell installs
its handler into the seam on every recomposition, because the handler reads
the state of the moment (is the palette open, does a field own the keyboard),
and a handler installed once would answer with the state it was built with.
`Ctrl+Q` is the exception: quitting belongs to the window, so it is bound in the
scope of the window — the scope that is in force in every context — and the
keymap resolves it before the shell is asked; it is not a command, so it has no
id and no palette row.

**Every field of the app says that it owns the keyboard.** The rule that a
field owns the keyboard is only as good as the fields that claim it, and a
field that forgot to claim it lost the keys it should have kept: the
checklist's "Add item…" field, the subtask's "Add subtask…" field, the
estimate sheet's minutes field, the two fields of the recurrence sheet and the
project picker's search field all carry the modifier now, and so does every
other field of the app — the notes title, the search fields, the pickers, the
chat input, the project editor, the tag dialog. The alternative was a field
where `Ctrl+Backspace` — the delete-the-task command — deleted the task the
person was writing a checklist item for, or where `Ctrl+F` navigated away from
the note that was being written and took the text with it.

**`Ctrl+Q` does not ask whether a field owns the keyboard.** Quitting is the
window's own business and it is not a command, so it does not go through the
shell's rule about standing down. A window that asked first would keep a
person in a field they cannot leave: the field goes with the window either
way, and a keystroke that closes the window takes nothing away from a person
who was typing into it.

**The palette's focus lifecycle is a hand-back, and the shell owns it.** The
palette captures the control that had the focus when it opens, borrows the
focus for its search field, and hands the focus back when it closes: to the
captured control while it is still there, and to the shell's own menu button
when it is not. A command that navigates hands nothing back — the destination's
own policy (#3922) decides where the focus goes there.

**A command that opens a field or a modal surface takes the focus for
itself.** Some commands do not navigate and do not stay either: they open a
field to type into. The task detail's title is text until it is tapped, and
`task.title.edit` is the keyboard's way of the same tap — the title becomes a
field and the caret goes into it. The focus there belongs to the command, so
`CommandAction` carries a `takesFocus` flag, and the palette hands nothing back
when it is set: a hand-back would move the focus to the control the palette was
opened from and take the caret straight out of the field the command had just
opened. The command runs first and the palette closes afterwards, because a
palette that closed first would take the field's focus with it.

A sheet is the same case with a different shape: the commands that open the
date sheet and the priority sheet open a surface of their own, and on the
Desktop that surface is a window of its own that holds the focus while it is
up. They take the focus for themselves for the same reason, and the hand-back
that the field forbids would either be refused by that window or take the
focus out of the sheet.

Three details of that hand-back are decisions rather than implementation:

- **The request is made before the palette leaves the composition.** A palette
  that is removed first takes the focus with it: the node that held the focus
  is gone, and there is no owner left to move the focus to the control under
  it. The person is left with no focus at all, and the next Tab key starts the
  traversal from the top of the window.
- **The fallback is the shell's menu button.** It is on every screen, in the
  same place, and always focusable. A fallback that depended on what the
  screen under the palette happened to draw would not be a fallback: a screen
  of text has no control to name.
- **The palette's own shortcut does not stand down while a field owns the
  keyboard.** Every other app-wide shortcut does, because it navigates away
  from the field and takes the keystroke with it. `Ctrl+Shift+P` is a chord
  that opens an overlay over the screen: it takes no keystroke away, and the
  palette is where a person goes precisely when they do not know the shortcut
  they need. A palette that could not be opened from the field the person was
  typing in would be a palette for the moments when nothing is typed.

**A field that is blurred by the overlay stays a field.** The task detail's
title is text until it is tapped, and the tap turns it into a field that closes
when it loses the focus. A focus that went to the palette is not the person
leaving: they are still in that field, one layer down, and the palette gives
the focus back when it closes. The shell says that an overlay is up
(`LocalFocusOverlayHolder`), and the field asks before it closes.

# Rationale

- **The model is justified by its consumers, and only by them.** Two adapters
  asked for the same thing, so the thing exists. Nothing else does: there is no
  plugin system, no registry file, no keymap format, and no command that the
  app does not itself offer. A future menu adapter can read the same scope;
  it does not get an extension point today.
- **One execution path is the only way to keep the two adapters honest.** The
  shortcut and the palette both call `CommandDispatcher`. The shortcut looks
  the binding up by shortcut token; the palette looks it up by key. From there
  it is the same call, so a command cannot be offered in one place and behave
  differently in the other.
- **Availability as a question, not a value.** A command list drawn a moment
  ago is not authority. The task it acts on may have been closed, the sheet it
  opens may already be open, the screen that published it may have left the
  composition. Asking again at the moment of execution is the only answer that
  cannot be stale — and it costs one lambda.
- **The command holds no state.** A command that captured the id of the task it
  was built for would act on a task that may no longer be on screen. Reading
  the id from the screen's state at the moment of execution keeps the command
  honest, and keeps `core/commands` free of task knowledge.
- **The shortcut is a token.** `Key.Comma` is a platform key code; `Comma` is a
  name. The token is what the palette prints, what the table in the docs says,
  and what the adapter compares — so the three cannot drift apart by being
  written three times.
- **No dependency for the matcher.** The ranking rules are: exact title, title
  prefix, word prefix, subsequence, with keywords weighted below the title and
  ties broken by title and then id. That is a screenful of code, and a unit
  test can hold it to that. A dependency would bring a rule set nobody in this
  repository could change and nobody here wrote.
- **The focused task is the detail screen.** "The focused task" needs one
  answer, and the detail screen is the only screen in the app that has one
  subject. Choosing it keeps the availability question answerable: there is
  either a task on screen or there is not, and the command list says so.
- **The window sees every key; the tree does not.** A shortcut bound in the
  tree would work exactly when the app is *least* useful: while a field has
  the focus — which is also the one case where the shortcut must not fire. The
  window asks first, the shell answers, and the field's ownership is checked
  inside the shell, where the state of the moment is readable.
- **The focus is handed back before the overlay is taken away.** The order is
  the whole difference between a hand-back and a dropped focus: a palette that
  is removed first leaves the focus owner pointing at a node that no longer
  exists, and the control underneath it is never reached again.
- **The fallback is owned by the shell.** The screen under the palette may
  have no focusable control at all — a screen of text has none — and a
  fallback that asked it for one would have no answer to give. The shell's menu
  button is always there.
- **One shortcut stands down for nobody.** The rule that a field owns the
  keyboard exists so that a keystroke is not taken away from the person
  typing. A chord that opens an overlay takes no keystroke, so the palette's
  shortcut is exempt — and the palette is most useful exactly where the other
  shortcuts are not available.

# Consequences

- The Desktop shell publishes four app commands and the task detail screen
  publishes seven task commands. The full table, with the conflict audit, is in
  `docs/architecture/desktop-commands.md`.
- A command that navigates and a command that stays are told apart, because
  the palette restores the focus differently for them: a command that stays
  gives the focus back to the control the palette was opened from, and a
  command that navigates leaves the focus to the destination's own policy.
- A command that opens a field or a modal surface is told apart from both: it
  takes the focus for itself, and the palette gives it nothing back.
- The focus the palette takes and gives back is owned by the shell
  (`FocusRestoreRegistry`), and it integrates with the primary-input policy
  (#3922) rather than replacing it: the palette asks for the focus of its own
  search field once, and the screen underneath keeps its own rules. The hand
  back is made before the palette leaves the composition, and the fallback —
  the shell's menu button — is the one focus the app can always reach.
- The app-wide shortcut stands down while a field owns the keyboard, and the
  palette's own shortcut is the exception. Every other command keeps the rule:
  a shortcut that navigates away from the field the person is typing in takes
  the keystroke with it.
- The rich editor keeps its own keys. A text surface says that it owns the
  keyboard (`KeyboardOwnerHolder`) while it holds the focus, and the app-wide
  shortcut stands down — a shortcut that fired while the person was typing
  would take a keystroke away from the field.
- Android is unchanged: the locals are `null` there, so the publishing is a
  no-op and no Android test had to change.
- The palette is Desktop-only, and so is the keyboard adapter. A future
  Android palette would be a new adapter over the same model, not a new model.
- The seam between the window and the shell (`DesktopShortcutDispatch`) is a
  Desktop-only file with a null default: a shell without a window has no
  app-wide shortcut, and a window without a shell has nothing to run. The
  Desktop test harness is the window in a test — it holds the seam and asks it
  before the Compose tree, the way a real window asks its preview handler
  before the tree.

# Links

- Issues: #3951 (keyboard commands), #3952 (command palette), parent #3950
- Code:
  - `shared/src/commonMain/kotlin/com/singularity/todo/core/commands/`
  - `shared/src/commonMain/kotlin/com/singularity/todo/feature/nav/ScreenOrderEntries.kt`
  - `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/commands/TaskCommands.kt`
  - `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/focus/`
  - `shared/src/jvmMain/kotlin/com/singularity/todo/shell/commands/`
  - `shared/src/jvmMain/kotlin/com/singularity/todo/shell/DesktopShortcutDispatch.kt`
  - `shared/src/jvmMain/kotlin/com/singularity/todo/shell/DesktopShellNav3.kt`
- Docs: `docs/architecture/desktop-commands.md` — the shortcut table and the
  conflict audit
- Related decisions:
  - `docs/decisions/2026-12-24-desktop-primary-input-focus-policy.md` — the
    primary-input policy the palette's focus lifecycle integrates with
