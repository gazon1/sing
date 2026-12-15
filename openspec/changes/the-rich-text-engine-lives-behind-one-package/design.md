# Design — the rich-text engine lives behind one package

The rationale for the boundary is in the decisions, and it is not repeated
here:

- `docs/decisions/2026-12-12-the-rich-text-engine-lives-behind-one-package.md` —
  why the boundary is a package and not a module, why the rule is a gate and
  not a convention, how the editor's state is kept out of reach, and how a
  change is noticed.
- `docs/decisions/2026-12-12-the-editor-actions-are-computed-not-stored.md` —
  why the formatting vocabulary's lists are computed on every read.
- `docs/decisions/2026-10-02-note-body-canonical-html.md` — the amendment of
  2026-12-12: the Notes domain does not know the editor library, and HTML stays
  the canonical note body.
- `docs/decisions/2026-12-13-the-rich-text-conversions-live-below-the-ui.md` —
  the amendment of 2026-12-13: the conversions live in `core/richtext`, and the
  domain does not depend on the UI.

This document says what the change does to the code, and where the risks are.

## The shape

The adapter is two packages, and the split is by what a caller needs.
`core/richtext` holds the conversions a **domain** may ask for; `core/ui/rich`
holds the session and the surfaces a **screen** may ask for. Together they are the
only production code that names the editor implementation.

`core/ui/rich` publishes:

| Surface | What it is for |
|---|---|
| The editing session | One document, its baseline, the observation of changes, the dispatch, the replacement and the flush |
| The action vocabulary and the formatting bar | What a document can be formatted with, and the bar that offers it |
| The editable surfaces | The document as the user types it, with and without a container |
| The read-only surface | The document as the reader sees it, from its HTML |
| The link surfaces | The external address dialog and the internal picker, with the search the caller owns |

`core/richtext` publishes:

| Surface | What it is for |
|---|---|
| The codec | The two conversions that need the editor's serialiser: Markdown to HTML and HTML to Markdown |

The features keep everything the session does not own: the document, the save,
the draft, the flush handle, the close, the navigation and the URI routing.
Notes and the Task description each keep their own reconciliation — when a
rewrite from outside replaces the content — because the two have different
notices of a rewrite and different lifetimes.

## The seam that matters

The session keeps the editor's state in a private property and hands it to the
widget and to nothing else. The constructor is private and the two ways in are
named: one takes the HTML a document starts from, the other takes a state the
caller built and is the adapter's own test seam.

The second way in is closed by the first rule: a caller that builds the state
itself already names the editor's type, and the gate forbids that in production
outside the adapter. The two rules together hold what the boundary claims, and
the second one is checked as well — a test reads the compiled session and
confirms that no member hands the state out.

## The signal, and the value

The observation that decides whether the document changed reads the document's
own state and carries the serialised form along as the payload. The rule is in
the decision; the shape of it in the code is one data class with the state
fields the editor announces and the HTML beside them.

The consequence for the callers is that they never compare HTML themselves:
the session compares against its baseline and reports the difference, and a
caller that wants to be sure asks for a synchronous report.

## The gate

The gate reads the production source sets that can name the implementation, and
the roots it reads are the task's inputs. It reads the declared package rather
than the path, and it reads a qualified name the way the compiler reads it — a
package segment may be escaped, and a name may be spread over two lines.

It holds four rules: only the adapter names the implementation, only the adapter
reaches for the session's state, **a domain or a data file does not reach the
rich-text UI**, and **the engine does not reach the rich-text UI** either. The
third rule is the direction of the dependency — the model does not depend on the
screens, and a conversion is asked of `core/richtext`; the fourth keeps the two
packages from drifting into a cycle, so the engine stays *below* the UI.

The two layer rules watch a **package**, not the library, so they watch both
doors into it: the import list, and the fully qualified use that needs no import
at all. A rule that watched only the imports would let
`com.singularity.todo.core.ui.rich.EditorSession` walk through it — the same
second door the implementation rule has always had to watch.

Two things keep the gate from reporting a green that means nothing: a positive
control runs the real extraction over real files that break the rule on purpose,
and an anti-vacuity check fails when the adapter itself stops naming the
implementation.

The roots are **derived**: the gate reads the build files for the modules that
declare the editor library and the checkout for their production source sets. A
root that is not scanned fails the gate, and so does a source set that appears on
disk — the list cannot be quietly narrowed on either side.

## Risks and rollback

**The gate's scope can go stale.** A module that declares the editor library for
its own reasons is a module the scan does not read, and the scan then reports
green about less code than it claims. The roots are derived — from the build files
and from the checkout — so a new module that declares the library, and a new
source set in a module that does, both fail the gate until the scan reads them.
What is left is the honest limit: the derivation is a lexical reading of the build
files, and a dependency declared in a way the reader does not recognise would not
be found. The compiler covers that case outside `:shared`, and inside `:shared` the
library's own package name is still the thing the first rule watches.

**The session's rules move.** Every feature that edits a document now depends
on one session's baseline, replacement and flush. A rule that is wrong is wrong
everywhere at once, which is the point — but it is also a single point of
failure. The rules are pinned by tests in the adapter's own package, and the
features keep their own tests for their own lifecycles.

**The flush is the seam between the editor and the store.** A caller that saves
in the same frame as the last keystroke has to ask for the synchronous report;
a caller that does not ask writes the content from before the keystroke. That
coupling already existed — the Notes editor flushed its title through a handle,
and the Task description flushed its own — and this change moves it into the
session rather than adding it. Rollback: a feature may go back to observing
the change itself, at the price of the duplicated mechanics this change removes.

**The plain-text projection stays lossy.** It is computed with string work and
is not a round trip. This change does not make it lossless and does not route
it through the editor; it keeps it where it was, outside the adapter.

**The IME and the clipboard stay uncovered.** The Desktop harness types into the
editor's own text field. It is not the platform's IME, and the platform's paste
is not exercised. A report of coverage here is a report about the session, not
about composition or paste; the device work that would cover them is separate.
