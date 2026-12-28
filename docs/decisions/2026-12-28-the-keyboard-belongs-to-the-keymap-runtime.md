---
title: "The keyboard belongs to the keymap runtime, the commands belong to the app"
date: 2026-12-28
status: accepted
tags: [desktop, commands, keyboard]
---

# Context

PR #4047 brought a command model to the Desktop: one identity, one dispatcher,
and two adapters — the keyboard and the command palette. The keyboard adapter
was written along with it, and it wrote down what the keyboard is: a token
with a key and a set of modifiers, a matcher that compares a key event with a
token, and a resolver that decides which token wins.

Meanwhile the same author maintains `gazon1/keymap-runtime`, a library whose
whole job is that part of the keyboard: typed strokes and chords, sequences,
scopes, the priority between scopes, the timeout of a pending sequence, and a
Compose adapter that turns the events of the platform into its own. The app was
about to own a second, smaller version of it — the same concepts, the same
edge cases, the same bugs waiting to be found twice.

The command model had a second, smaller problem of its own. A command was an
id, a title and an action, and the action took whatever the screen had. The
palette drew the command and ran it, and the palette therefore held the
handler: a list of commands that could reach the business of a command is a
second place where that business is decided.

Three issues asked for the two things to be fixed:

- #4104 — use `keymap-runtime` as the only mechanism that resolves keyboard
  bindings, and delete the duplicates;
- #4105 — give the command model a typed identity, a typed payload and a typed
  handler, and let the palette consume a projection of the commands;
- #4106 — make the command an application action that any surface can invoke,
  with the keyboard as one of the surfaces and not the one that owns it.

# Idea

The two subsystems answer two different questions, and the boundary between
them is the boundary between "which key was pressed" and "what the app does".

1. **The library owns the keyboard.** A stroke, a chord, a sequence, a scope
   and the resolution between scopes are the library's. The app says which
   command every chord runs and which scopes are active right now.
2. **The app owns the commands.** An identity, a title, a payload, a handler,
   an availability and the place where a command runs are the app's. The
   library knows nothing about any of them.
3. **The adapter between them is one line wide.** A resolved action is a token
   of the app's own, and the token stands for the *key* of a command; the key
   goes to the dispatcher. Nothing else crosses.
4. **A command is typed by its key.** The key carries the type of the payload
   it takes, so the compiler refuses a key and a payload that do not belong
   together. The erasure that a heterogeneous registry needs stays inside it.
5. **A list of commands sees a projection.** The palette gets the identity,
   the words and the availability — and no payload and no handler. It names a
   command, and the dispatcher runs it.

# Decision

The Desktop keyboard is resolved by `gazon1/keymap-runtime`:

- the dependency is `com.github.gazon1.keymap-runtime:keymap-core` and
  `:keymap-compose`, pinned to `1.0.2`, resolved through JitPack, and it
  lives in `jvmMain` only — `commonMain` stays free of Compose and of the
  library;
- the scopes of the app are `app` (the window), `app.any` (the chords that
  stay available in every context), `app.idle` (the chords of the app) and
  `app.screen` (the chords of the screen on top). A field that owns the
  keyboard leaves the two lower scopes out of the path, which is how the
  "the shortcuts stand down while the person is typing" rule is expressed;
- the chord table is `DesktopKeymapBindings` — one table, read by the window
  menu, by the palette's "effective shortcut" column and by the resolver, so
  that they cannot disagree about which key does what;
- `CommandShortcut`, the app's own key tokens and the app's own matcher are
  deleted: the library does that part now.

The command model is typed:

- `CommandKey<P>` is the identity of a command together with the type of the
  payload it takes, and it is the identity at runtime as well — two keys with
  the same name are two commands;
- `AppCommand<P>` is the description (the key, the title, the keywords),
  `CommandAction<P>` is the offer (the description, the availability, the
  handler), and `CommandHandler<P>` is what runs;
- `CommandDispatcher.execute(key, payload)` is the typed path, and the one
  unchecked cast in the model is inside it, where the key says what the
  payload is; `execute(key)` is the bound path, which runs the command of the
  key with the payload its own action carries;
- the palette consumes `CommandEntry` — the key, the title, the keywords and
  the availability — and runs the command it names through the dispatcher.

**The command is named by its key, and not by its name.** The key is the
identity of a command, and the name is only what a person reads and what the
docs write down: two keys may carry the same name, and they are two commands.
Every surface therefore addresses the command by the key — the palette names
the key of the row it draws, and the keyboard resolves a chord to a token that
stands for the key of the command. A surface that addressed the command by
its name would run the handler of the other command that goes by it, and the
name is not the thing that runs.

The invocation surfaces are the keyboard, the palette and the window menu, and
all three go through the dispatcher.

# Rationale

The library exists because this part of the keyboard is not small. A chord is
not a key with modifiers: it is a sequence of strokes with a timeout, and the
timeout belongs to the context the sequence was started in. The app's own
matcher had no notion of a context, so its "the shortcuts stand down while
the person is typing" rule was a special case in the matcher; in the library
it is a scope path, and the rule falls out of it.

The typed model is what makes the command model a model and not a bag of
closures. With the payload's type in the key, the compiler reads the key and
the payload at the same call site: a handler of a scheduling command cannot be
handed a task id, and the pairing cannot be broken by a wrong cast at a
distance. The erasure stays where the heterogeneity is — inside the
dispatcher, which finds the action by the key itself rather than by a name.

The projection keeps the palette a list. A palette that could reach a handler
could decide what a command means; a palette that could build a payload could
decide what a command acts on. Both are the business of the command, and the
palette has none.

# Consequences

- The Desktop keyboard depends on a library this repository does not own. The
  version is pinned, the two artifacts are declared in one place, and the
  adapter is thin enough to be replaced.
- `commonMain` does not see the library at all, so the command model stays
  portable and Android is untouched.
- The chord table is the one place a chord is written down; a command without
  a chord has no entry in it, and a command with one has exactly one.
- The public shape of the command model changed: the shortcut left the
  description of a command, and the payload entered it. Every command of the
  app was migrated, and the migration is visible in the diff of the task
  commands.

# Links

- `docs/architecture/desktop-commands.md` — the table of the chords and the
  conflict audit
- `docs/decisions/2026-12-27-the-command-model-is-one-thing-with-many-adapters.md`
  — the model this one refines
- `openspec/changes/2026-12-27-desktop-app-commands-and-command-palette/` —
  the requirements the model answers
- <https://github.com/gazon1/keymap-runtime> — the library
