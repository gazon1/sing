---
title: "The rich-text conversions live below the UI, and the domain asks for them there"
date: 2026-12-13
status: accepted
tags: [architecture, editor, notes, domain]
issue: "#3512"
---

# The rich-text conversions live below the UI, and the domain asks for them there

## Context

The rich-text boundary was drawn as one package: `core/ui/rich` owned the editor
library, the session, the surfaces and the codec. The gate
(`RichTextVendorBoundaryTest`) held the library behind that package, and the
adapter's API was small.

One dependency ran the wrong way. The Notes **domain** — `NoteBody` and
`NoteContentMapper` — imported `com.singularity.todo.core.ui.rich.RichTextCodec` to
convert a body between Markdown and HTML.

The import was invisible to the gate, and rightly so: the gate holds the *library*
behind the adapter, and the domain named no library type. What the domain did was
worse, in a quieter way: **the model depended on the screens.** A decision about
the editor's UI package — where it lives, what it is called, whether it is split —
reached into the domain and made it a breaking change. The domain's own rule was
about persistence: a note body is HTML, and Markdown is a projection of it. The
projection happened to need the editor's serialiser, and the serialiser happened
to live next to the toolbar.

The dependency was also the kind that spreads. The next conversion — a plain-text
projection, a table's HTML, a mention — would have gone to the same place, because
that was where the conversion code was, and the model would have imported the UI
package again.

## Idea

Three ways to fix the direction:

1. **A port.** `NoteContentCodec` in the domain, with the rich-text package as its
   implementation.
2. **A module.** A new Gradle module for the engine, so the compiler — and not a
   convention — enforces the direction.
3. **A package.** Move the vendor-dependent conversions down into a package that is
   not a UI package, and let the domain depend on that.

## Decision

**Option 3 — the conversions live in `com.singularity.todo.core.richtext`.**

The rich-text adapter is two packages, and the split is by what a caller needs:

```
feature/notes/domain ──▶ core/richtext ──▶ com.mohamedrejeb.richeditor
                              (the engine's conversions)

feature/notes/presentation ──▶ core/ui/rich ──▶ (the Compose adapter)
                                   └──▶ core/richtext
```

- `core/richtext` owns `RichTextCodec` — the two conversions that need the editor's
  serialiser. It is the only place in that package that names the library, and a
  **domain** may ask it for a projection: a conversion is not a screen's business.
- `core/ui/rich` owns the session, the surfaces, the toolbar and the link
  surfaces. It is a **screen's** business, and it holds no conversion of its own:
  the document it owns is HTML — the editor's own format — and a conversion a
  screen ever needs is asked of `core/richtext`, not written beside the toolbar.

The gate grows two rules next to the two it already had: **a production file in a
`domain` or a `data` package may not reach `com.singularity.todo.core.ui.rich`,
and a production file in `com.singularity.todo.core.richtext` may not reach it
either.**

The first rule holds the *library* out of the feature code; the third holds the
*UI* out of the model; the fourth holds the *UI* out of the engine, so the two
packages cannot drift into a cycle. The third had no rule at all — which is how a
domain came to import a UI package in the first place.

Both new rules watch the **package**, not the library, so they watch both doors
into it: the import list, and the fully qualified use that needs no import at
all. A rule that watched only the imports would let
`com.singularity.todo.core.ui.rich.EditorSession` walk through it.

No new interface, no port, no Gradle module.

## Rationale

### Why not a port

A port with one implementation is an indirection without a second use case, and
the repository's own rule says so. `NoteContentMapper` already is the Notes-facing
name for the conversion; a second name in front of the codec would be a third
spelling of the same question.

The port would also have hidden the thing that was wrong. `NoteBody` would still
have depended on an interface declared in the domain, and the domain would still
have declared the *shape* of the editor's conversions — the dependency would have
moved, not disappeared.

### Why not a module

A module would enforce the direction with the compiler. It would also add a build
file, a dependency edge, a publishing story and a DI seam for a package that has
no runtime state to share — for a boundary that one package name already draws.
The gate can hold a package boundary; that is what it is for.

The trade is worth revisiting when a third platform needs the engine, or when the
engine's API has to change independently of `:shared`.

### Why the rule is a gate and not a convention

The import that started this looked local and harmless: a model asked for a
projection, the projection happened to live next to the toolbar, and the model
imported the package it was in. Nothing about it was unusual enough to be caught
by reading. A gate turns it into a build failure the first time it happens.

The rule is deliberately narrow: it forbids the **UI package**, not the whole of
`core/ui`. The domain already names `core/ui`'s MVI vocabulary (`MviIntent`,
`MviEvent`) and a few shared helpers, and that is a separate question with its own
answer. This rule is about the rich-text UI, and it is the one that was wrong.

### The gate's roots are derived, not written down

The gate reads the production roots it scans out of the checkout and the build
files: the modules that declare the editor library, and every production source
set those modules have. A root that is not scanned is a root the gate cannot see,
and a scan of less code reports green exactly like a scan of all of it. Deriving
the list means a root dropped from the build's list fails the gate, and a source
set that appears on disk fails it too — without anybody remembering to add it
somewhere.

## Consequences

- **The domain no longer imports a UI package.** `NoteBody` and
  `NoteContentMapper` ask `core/richtext`, and the gate fails the build if a
  domain or a data file imports `core/ui/rich` again.
- **The engine does not depend on the UI.** `core/richtext` may not reach
  `core/ui/rich`, and the gate fails the build if it does. The two packages are
  a direction, not a neighbourhood.
- **The adapter is two packages.** `core/richtext` for the conversions a domain
  may ask for, `core/ui/rich` for the session and the surfaces a screen may ask
  for. Both are the only production places that name the library.
- **The plain-text projection did not move.** It is plain string work, it needs no
  serialiser, and it stays with the model that owns it.
- **No behaviour changed.** The Notes editor, the Note preview and the Task
  description are the same screens over the same library; only the package a
  conversion is asked of changed.
- **The rule is narrow on purpose.** `core/ui`'s MVI vocabulary is still shared
  with the domain, and that is a separate decision that this one does not make.

## Links

- Issue [#3512](https://github.com/gazon1/sing/pull/3512) — this decision
- [2026-12-12-the-rich-text-engine-lives-behind-one-package.md](2026-12-12-the-rich-text-engine-lives-behind-one-package.md) — the boundary this amends
- [2026-10-02-note-body-canonical-html.md](2026-10-02-note-body-canonical-html.md) — HTML is the canonical note body
- `shared/src/commonMain/kotlin/com/singularity/todo/core/richtext/` — the engine's conversions
- `shared/src/jvmTest/kotlin/com/singularity/todo/arch/RichTextVendorBoundaryTest.kt` — the gate
