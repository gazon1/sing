# One command, two ways of asking for it — Desktop keyboard and command palette

Status: **accepted**
Tags: **desktop commands keyboard palette focus**

Related: ADR `2026-12-27-the-command-model-is-one-thing-with-many-adapters`

## What

The Desktop keyboard and the command palette are two adapters over one command
model.

Before this change, the Desktop shell had a window menu with three shortcuts in
it, and nothing else: the menu was the only place a Desktop person could see
what the app could do, and the only way to do anything that was not a click on a
visible control. The frequent task operations — complete the task, schedule it
for today, open the date picker, change its priority, delete it — had no
keyboard route at all, and no route that a person could discover without
already knowing the shortcut.

## Why it matters

A task manager is used by repeating the same handful of operations, and every
one of them was two clicks away at best. The alternative — a menu that lists the
operations — is the one the window already has, and it cannot reach the task on
screen: a menu item is about the app, while "complete *this* task" is about the
screen.

Two features were asked for at once, and they are the same feature seen from
two sides: a set of context-aware keyboard commands for the task workflows
(#3951), and a searchable palette that runs the same commands without the
person having to know the shortcut (#3952). Building them as two things would
mean two identities, two execution paths and two copies of the answer to
"what happens when nothing is selected".

## The change

- **One command model, owned by the app.** A command has a stable id, a
  localized title, search keywords, an optional shortcut, an availability
  question and an action. The model holds no state and knows nothing about
  tasks.
- **One execution path.** The keyboard and the palette both run a command
  through the same dispatcher; availability is asked again at the moment the
  command runs, so a stale listing cannot authorize an action.
- **The screen publishes what it shows.** The task detail screen publishes the
  task commands; the shell publishes the app-wide ones. Where no task is on
  screen, there are no task commands — the answer to "no selection" is
  deterministic and empty.
- **The palette is an overlay, not a destination.** It takes the focus once,
  keeps it while it is open, and gives it back to the control it came from —
  unless the command it ran took the focus for itself, in which case nothing is
  handed back and the focus belongs to the field or the sheet the command
  opened, or unless it navigated away, in which case the destination's own
  focus policy decides.
- **Text entry keeps its keys.** A field that holds the focus owns the
  keyboard, and the app-wide shortcuts stand down while it does.

## What is not in this change

- **Android.** There is no keyboard adapter and no palette on Android; the
  command model is published there and read by nobody.
- **User-editable bindings.** The shortcut table is a table, not a settings
  screen; a keymap format is a separate decision.
- **Multi-selection.** The commands act on the task the detail screen shows.
  A list that offers several tasks at once needs a selection model this change
  does not have.
- **Opening a task from a list.** The commands act on the task the detail
  screen shows, and the detail screen is where the keyboard reaches a task's
  title. A list has no single subject to act on, and it has no focus model to
  say which row is *the* one — so the list is not a place where a task is
  opened by a key. The search is the route to a task that is not on screen.
- **Quick Add.** The palette's "New task" command opens the existing full
  create flow, which is the flow the menu item opens too.
- **Menus as adapters.** The window menu is an adapter of the same command
  table for the rows that are commands: "New Task", "Settings…" and "Find" run
  their command through the same dispatcher, and the shortcut printed beside
  them comes from the same table of chords. The other rows — the tabs of the
  View menu, "External Agent…", "Quit", "About Singularity Todo",
  "Open GitHub…" — are not commands and do not go through the dispatcher. What
  the menu does not do is offer the commands of the screen on top — a menu item
  is about the app.
