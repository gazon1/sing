# the-rich-text-engine-lives-behind-one-package

Issue: #3501, #3502, #3503, #3504. Parent epic: #3500.
Decisions: `2026-12-12-the-rich-text-engine-lives-behind-one-package`,
`2026-12-12-the-editor-actions-are-computed-not-stored`, and the amendment of
`2026-10-02-note-body-canonical-html`; amended on 2026-12-13 by
`2026-12-13-the-rich-text-conversions-live-below-the-ui`.

## What

Put the rich-text engine behind one shared package, and make the boundary
executable:

- **Two packages own the editor library, and the split is by what a caller
  needs.** `core/richtext` holds the HTML ⇄ Markdown codec — the conversions a
  **domain** may ask for. `core/ui/rich` holds the editing session over one
  document, the formatting vocabulary, the editable and the read-only surfaces
  and the link surfaces — the things a **screen** asks for.
- **The Notes editor, the Note preview and the Task description use that API.**
  Each of them keeps its own document, its own save, its own draft, its own
  navigation and its own URI routing; the shared package decides none of it.
- **The Notes domain asks the codec for a conversion, from a package that is not
  a UI package.** The domain names neither the editor's types nor the editor's UI,
  and the persisted formats do not move.
- **A gate holds the boundary.** A production file outside the adapter that
  names the editor library fails the build.
- **The rules are pinned by tests.** The session's identity, baseline,
  replacement and flush semantics, the codec's round trip and the links the
  editor writes are stated once and held by tests.

## Why

The editor library is a stateful document model: a mutable paragraph tree, an
undo history, a serialiser and a set of `internal` classes that cannot be
walked from outside. Three places used it — the Notes editor, the Note preview
and the Task description — and each had grown its own copy of the mechanics:
the state, the normalised baseline, the observation of changes and the
dispatch.

The duplication was not harmless. The Notes editor and the Task description
disagreed about small things — one dispatched the text, the other the HTML; one
echoed a rewrite back as a user edit, the other did not — and each
disagreement was a bug waiting for the screen that met it.

The dependency leaked further than the screens. The Notes domain imported the
editor's state to convert a body between Markdown and HTML, so the domain's
persistence contract was bound to a library's serialiser, and a decision about
the UI library reached into the domain. When the library was hidden behind the
adapter, the leak did not stop — it changed shape: the domain imported a **UI**
package for a serialiser, and the model came to depend on the screens.

And nothing held the boundary. The library was reachable from every source set
of `:shared`, so a feature that wanted "just the note's text" could reach for
the vendor directly, and that import compiled.

## Scope

### In scope

- One editing session over one document: its identity, its baseline, the
  observation of changes, the dispatch, the external replacement and the
  synchronous flush.
- One formatting vocabulary and one toolbar, with the feature's own trailing
  action composed by the feature.
- One editable surface, one editable surface without a container, and one
  read-only surface that takes the document's HTML.
- The link surfaces and the link insertion rules, with the caller owning where a
  link leads.
- The HTML ⇄ Markdown codec in `core/richtext`, below the UI, and the plain-text
  projection that stays outside it.
- The architecture gate over the production source sets that can name the
  library, with a positive control and an anti-vacuity check.
- The tests that pin the session's rules, the codec's round trip and the
  outgoing links.
- The rich-editor skill and the two decisions that describe the boundary.

### Out of scope

- **A new editor engine, a Gradle module or a dependency.** The library stays
  where it is, in `:shared`.
- **A universal document format.** HTML is the interchange format at the
  editor boundary; Markdown is a projection of it and plain text is a lossy
  projection computed without the editor. A generic `ContentCodec`, a
  `DocumentFormat` or a file-backed document are not abstractions this change
  earns.
- **The persisted formats.** The canonical note body stays HTML, the task
  description keeps its HTML and plain-text projections, and no Room schema,
  backup payload, sync payload or full-text index changes.
- **The Project Editor and the ordinary text fields.** The Project Editor is
  not a rich-text consumer, and this boundary does not make it one.
- **The IME and the clipboard.** A Desktop test says what the session does with
  a change that lands in one piece; it does not say that the platform's IME
  composes or that the platform's paste arrives. That gap is recorded, not
  closed.

## How

The mechanics move into `core/ui/rich` once, and the two features call them; the
conversions that a domain needs move one layer down, into `core/richtext`, and the
domain calls them there.
The session keeps the library's state in a private property and hands it to the
widget and to nothing else, so no caller can obtain, inspect or replace the
document's state; the gate holds the other half of that claim, and a test reads
the compiled session to confirm that no member hands the state out.

The observation that decides whether the document changed reads the document's
own observable state — its text and styles, the paragraph style, the heading,
the list flags and the link flag — and not its serialised form. The HTML rides
along as the payload. The rule that follows: **the observation is the signal,
the HTML is the value.** A flow over the HTML alone sleeps through every
keystroke, and a flow over the text alone misses every change that leaves the
text alone.

The gate reads the production source sets that can name the library, and the
roots it reads are the task's inputs: a root that is not an input leaves the
task UP-TO-DATE, and a gate that did not run answers with yesterday's green.
The gate reads the *declared* package rather than the path a file sits at, and
it reads a qualified name the way the compiler reads it.

## References

- `docs/decisions/2026-12-12-the-rich-text-engine-lives-behind-one-package.md`
- `docs/decisions/2026-12-12-the-editor-actions-are-computed-not-stored.md`
- `docs/decisions/2026-10-02-note-body-canonical-html.md` (the amendment of 2026-12-12)
- `docs/decisions/2026-12-05-the-task-editor-boundary-is-not-reusable-by-project-editor.md`
- `.agents/skills/singularity-todo-rich-editor/SKILL.md`
