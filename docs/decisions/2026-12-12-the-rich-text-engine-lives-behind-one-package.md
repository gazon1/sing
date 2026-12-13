---
title: "The rich-text engine lives behind one package, and the gate says so"
date: 2026-12-12
status: accepted
tags: [refactor, editor, architecture, notes, tasks]
issue: "#3504"
---

# The rich-text engine lives behind one package, and the gate says so

## Context

The editor library (`com.mohamedrejeb.richeditor:richeditor-compose:1.2.1`) is a
stateful document model: a mutable paragraph tree, an undo history, a serialiser, and
a set of `internal` classes that cannot be walked from outside the library.

Three places used it, and each of them had grown its own copy of the mechanics:

- the Notes editor — the state, the baseline, the observation of changes, the dispatch;
- the Note preview — a `RichTextState` of its own for a read-only view;
- the Task description — the state, the baseline, the dispatch, a second time.

The result was not duplication for its own sake. The Notes editor and the Task
description disagreed about small things — one dispatched the text, the other the
HTML; one echoed a rewrite back as a user edit, the other did not — and each
disagreement was a bug waiting for the screen that met it.

The library was also reachable from everywhere: `:shared` declares it as
`implementation`, so every source set of the module — and nothing outside it — could
import it. A feature that wanted to convert a body, or to read a document's text,
could reach for the vendor directly, and that import compiles.

## Idea

Three ways to draw the line:

1. **A module.** Move the editor into a new Gradle module (`:core-rich`) and let only
   that module depend on the library.
2. **A package.** One package inside `:shared` owns the library and publishes a small
   API; a gate fails the build when a production file outside it names the library.
3. **Nothing.** Leave the imports where they are and rely on review.

## Decision

**Option 2 — one package, `core/ui/rich`, with an executable gate.**

The package owns the mechanics once: `EditorSession` (the state, the baseline, the
dispatch, the link insertion), `RichTextCodec` (HTML ⇄ Markdown), `RichTextSurfaces`
(`RichTextEditor`, `RichTextEditorField`, `RichTextContent`), `EditorToolbar` and
`EditorAction`, the two link surfaces and `LinkResult`.

The dependency graph, with the library where it can be reached from:

```
feature/notes ────┐
                  ├──▶ core/ui/rich ──▶ com.mohamedrejeb.richeditor
feature/tasks ────┘                        (implementation, :shared only)

:androidApp, :core-domain, :core-database, :mvi, :mcp-server
    └──▶ the library is not on their compile classpath at all
```

`RichTextVendorBoundaryTest` reads every production source set that can name the
library — `:shared`'s commonMain and platform source sets, and `:desktopApp`'s main —
and fails on any file outside `com.singularity.todo.core.ui.rich` that names it.
Tests are exempt: a test of the adapter's behaviour has to name the library to
test it.

The gate reads the **declared** package, not the path a file happens to sit at,
and the roots it reads are the task's inputs: a root that is not an input is a
root whose change leaves the gate UP-TO-DATE, and a gate that did not run answers
with yesterday's green.

The roots are named in the gate as well as in the build. A control that reads the
same list the gate reads measures nothing: a root dropped from the build's list
would take the expectation with it, and the scan would cover less code and report
green about it. So the gate names the production roots it has to see, and it fails
when one of them contributes no file — a scan over less code reports green exactly
like a scan over all of it.

A qualified name is read the way the compiler reads it. Kotlin lets an identifier
be written in backticks, and a package segment is an identifier:
``com.`mohamedrejeb`.richeditor`` names the same package as
`com.mohamedrejeb.richeditor`. A rule that compared the spelling would read the
escaped one as a different package, and the use would walk through the gate.

The names are read from the **compiler's own syntax tree** — the parser is
already on the test classpath, and it answers the question the compiler asks: a
string is a string, a comment is a comment, and a qualified name is a qualified
name, however it is spelled and however it is broken across lines. A rule that
read the text would have to strip the prose itself, and a scanner that strips it
with a regular expression loses the use that follows a URL: a double slash
inside a URL looks like the start of a comment. The gate therefore needs no
scanner of its own, and the fixtures that stand for those doors are its
positive control.

The gate is tagged `fast`, so it runs in the pull request's population and not
only in the nightly one. A boundary rule that the PR path never executes is a
rule that reports yesterday's green — the erosion it watches for is exactly the
kind that arrives one convenience at a time, and a convenience does not wait for
the full population.

`:desktopApp` declares the library as a **test** dependency. Its production
sources name nothing of the library — the adapter lives in `:shared` — and its
tests drive the library's surfaces directly. The library is on the runtime
classpath either way, through `:shared`'s own `implementation` declaration.

## Rationale

### Why a package is enough for now

The library is declared as `implementation` in `:shared`. That single declaration
already draws the outer half of the boundary for free: no consumer of `:shared`
inherits the library on its compile classpath, so `:androidApp`, `:core-domain`,
`:core-database`, `:mvi` and `:mcp-server` cannot name it — the compiler refuses the
import. The boundary that needed deciding was the inner one, inside `:shared`, and a
package is what that one is.

The package is also what the code already points at. The documentation, the skill and
the imports all name `core/ui/rich`; a module would have renamed the vocabulary and
added a build file, a dependency edge and a publishing story to express a boundary
that a directory already expresses.

What a module would buy: the library could not be reached from `:shared`'s own
platform source sets without a decision, and the adapter's API could be versioned on
its own. What it would cost: a second module for one dependency, a Koin/DI seam
across a module boundary that has no runtime state to share, and a change to every
import in the two features. The trade is worth revisiting when a third platform
needs the editor, or when the adapter's API has to change independently of `:shared`.

### Why the rule is a gate and not a convention

An import is a line of text, and a line of text compiles. The erosion this rule
protects against is not a decision someone makes; it is a convenience someone takes:
"I just need the note's text" is one import away from the vendor's tree.

The gate is a Konsist scan over the production source sets, and it is a gate in the
ordinary sense — it runs in `:shared:archTest`, which CI and `./check.sh` both run.
It has a positive control (a reference outside the adapter is caught) and an
anti-vacuity check (the adapter still names the library), because a rule that cannot
fire, or that fires over nothing, is not a rule.

### How the state is kept out of reach

`EditorSession` holds the library's state in a **private** property. There is no
accessor and no member that returns it: the state is handed to the editor widget
and to nothing else.

This matters because Kotlin's `internal` is module-wide. An `internal` property is
reachable from every feature in `:shared`, and the KDoc once described it as if it
were private to the package — the claim was wrong, and a claim that is wrong is
worse than no claim.

The constructor is private, and the ways in are named. One takes the HTML a
document starts from — that is the runtime's way, and it names no vendor type. The
other takes a state the caller built: that is the adapter's own test seam, because
a test holds the document and edits it the way a keystroke does.

The second way in is the one a feature could walk through, and it is closed by the
first rule: a caller that builds the state itself already names the library's type,
and the gate forbids that in production outside the adapter. So the two rules
together hold what the boundary claims — production feature code cannot name the
library, and therefore cannot obtain, inspect or replace the document's state.

The gate watches that seam by name as well as by type, and a test reads the
compiled session to confirm that no member of it hands the state out.

### How a change is noticed

The session watches the document and dispatches its HTML. What it watches is not
a detail, and it is not the obvious choice.

The library's HTML serialiser reads the document's model **in place**: the HTML
changes without any snapshot state changing. A flow over the HTML therefore sleeps
through every keystroke, and the owner never hears about the edit. The text alone
is not enough either: an alignment, a list or a heading changes the document
without changing a character of it.

What the library does announce is the state it keeps in a snapshot state: the
annotated string for the text and the span styles, the paragraph style at the caret
for an alignment, the heading, the list flags and the link flag for the rest. The
session's observation reads all of them, and the HTML rides along as the payload.

The rule that follows: **the observation is the signal, the HTML is the value.** A
flow over the HTML alone is wrong, and a flow over the text alone is wrong, and
both look right until a change that leaves the text alone happens.

### The second half of the rule

The gate holds two facts, not one:

- **Production consumers must not import the vendor.** Only the adapter does.
- **Feature persistence and domain code must not acquire the vendor's types as a
  shortcut for a conversion.** The conversions that need the vendor's serialiser live
  behind `RichTextCodec`; the projections a feature owns stay outside it.

The second is a consequence of the first, and it is stated separately because the
domain is where the temptation is: `NoteBody.fromMarkdown` and `NoteBody.toMarkdown`
are domain methods, and the domain is exactly where a vendor type would be most
convenient and most expensive.

### What is deliberately not abstracted

There is no universal document format behind the boundary. HTML is the interchange
format at the editor boundary today, Markdown is a projection of it, and plain text
is a lossy string projection that never reaches the editor at all. A
`RichTextDocument` interface over both would be an abstraction with one
implementation and no second use case — and the plain-text path does not need the
library's serialiser, so a shared interface would drag a serialiser into the list
rows that only need a string.

### What the tests do not cover

The Compose tests run in the Desktop harness, and the Desktop harness types into
the editor's own text field. It is not the Android IME, and it does not stand in
for it: the IME's composition (a dead key, an autocorrect, a candidate window, the
composing text that is not yet a character) and the platform's paste (the
clipboard, and rich content arriving as an anchor, a list or a heading) are not
exercised there.

So a green Desktop test says that the session's identity, baseline, replacement
and flush hold — it does not say that the IME behaves. A defect in composition or
in paste needs a device test, and it is not one of the things this decision
claims to have settled.

What the Desktop harness *does* say is that the session treats a change that
arrives in one piece like any other: a block of text that lands in the document
at once — a paste, as far as the session is concerned — is dispatched with the
rest of the document, and the flush that follows it writes what the editor shows.
The uncovered part is the plumbing that produces such a change on a device: the
clipboard, and the composing text that is not yet a character.

## Consequences

- **The two features share one set of rules.** The session's identity, baseline,
  replacement and flush semantics are defined once, in `core/ui/rich`, and pinned by
  the tests there rather than twice, in two features.
- **A feature cannot reach the library.** The gate fails the build on a production
  import outside the adapter, and names the adapter's API in the failure message.
- **A module that gains the library gains a gate obligation.** `:desktopApp` declares
  the library for its tests, and its production sources are scanned all the same; a
  future module that declares it has to add its roots to `archScannedRoots` in
  `shared/build.gradle.kts`, or it is a module the scan does not read. The same
  list is the task's inputs, so a change to a scanned root runs the gate again.
- **The state is not reachable, and the gate says so.** A production file outside
  the adapter may not name the session's state, and the session hands it to nobody:
  the two are checked by the gate and by a test that reads the compiled class.
- **The IME and the clipboard are still uncovered, and this change says so.** The
  device test that would cover them is not part of this change: it needs the
  Android harness, and the gap is recorded rather than papered over. A Desktop
  test result is never to be reported as IME or paste coverage — the session-level
  tests say what the session does with a change that lands in one piece, and the
  plumbing that produces such a change on a device is a separate piece of work.
- **The Task↔Project editor decision is unaffected.** The Project Editor is not a
  rich-text consumer, and this boundary does not make it one — see
  [2026-12-05-the-task-editor-boundary-is-not-reusable-by-project-editor.md](2026-12-05-the-task-editor-boundary-is-not-reusable-by-project-editor.md).
- **The skill describes the code that exists.** The rich-editor skill names the
  shared package, the shared API and both features, and the removed `insertedLinks` /
  `recordLink` mechanism is gone from it.

## Links

- Issue [#3504](https://github.com/gazon1/sing/issues/3504) — this decision
- [2026-10-02-note-body-canonical-html.md](2026-10-02-note-body-canonical-html.md) — HTML is the canonical note body
- [2026-09-09-notes-outgoing-links-extraction.md](2026-09-09-notes-outgoing-links-extraction.md) — the editor's serialised shape, read from the HTML
- [2026-12-05-the-task-editor-boundary-is-not-reusable-by-project-editor.md](2026-12-05-the-task-editor-boundary-is-not-reusable-by-project-editor.md) — the Task↔Project editor boundary, which this does not reopen
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/rich/` — the adapter package
- `shared/src/jvmTest/kotlin/com/singularity/todo/arch/RichTextVendorBoundaryTest.kt` — the gate

## Amendment, 2026-12-13: the adapter is two packages, and the codec moved down

The decision above is right about the boundary and wrong about its shape in one
place: the codec does not live in `core/ui/rich` any more, and the adapter is not
one package.

The Notes domain imported `core/ui/rich.RichTextCodec` to convert a body between
Markdown and HTML. The gate did not catch it — rightly: the domain named no
library type. What it did was make **the model depend on the screens**, and a
decision about the editor's UI package became a decision about the domain.

So the codec moved to `com.singularity.todo.core.richtext`, below the UI and
beneath the rest of `core`. The adapter is two packages now, and the split is by
what a caller needs:

- `core/richtext` — the engine's own conversions. A **domain** may ask it for a
  projection; a conversion is not a screen's business.
- `core/ui/rich` — the session, the surfaces, the toolbar and the link surfaces.
  A **screen** may ask it for those; it asks `core/richtext` for the conversions.

Both are the only production places that name the library, and the gate grew two
rules to hold the direction: a production file in a `domain` or a `data` package
may not reach `core/ui/rich`, and a file in `core/richtext` may not reach it
either. Both watch the import list *and* the fully qualified use, because a
package has two doors into it. The gate's scanned roots are now derived from the
checkout and the build files rather than written down, so a root that is dropped —
or a source set that appears — fails the gate instead of silently shrinking it.

The full reasoning, and the options that were not taken, are in
[2026-12-13-the-rich-text-conversions-live-below-the-ui.md](2026-12-13-the-rich-text-conversions-live-below-the-ui.md).
