---
title: "The desktop primary-input focus policy, and where the Tab key goes"
date: 2026-12-24
status: accepted
tags: [desktop, focus, accessibility, compose]
---

# Context

The app runs on Android and on JVM Desktop. The two platforms share one
`commonMain` codebase, so every focus call site in it is a decision about both.
Until now there was no written policy: each screen decided for itself whether to
ask for the focus, and the desktop keyboard was never part of the reasoning —
because the desktop keyboard is invisible to a phone.

Two bodies of work arrived together:

- **#3922** — define and enforce one explicit primary-input focus policy for the
  desktop screens whose immediate purpose is text entry, without globally
  stealing focus and without changing Android's behaviour. The older issues
  #1756, #2016 and #2061 described an API — `PrimaryInputFocus`, `asPrimaryInput`,
  `reportFieldFocus` — that does not exist in the current tree. They are stale
  descriptions of a design that was never built, and restoring it by assumption
  would be restoring a decision nobody made.
- **#3923** — make the Tab/Shift+Tab traversal predictable on the desktop, using
  Compose's own focus system and overriding it only where the default is not
  enough.

What the tree actually contains today, before this change:

- Five places ask for the focus: the search field, the tags picker sheet's
  search, the related-task picker sheet's search, the task title (capture only,
  and once more after a tap) and the task description (after a tap).
- Several places *clear* the focus: the search screen when the field is left,
  the notes quick-add row after it submits, the project detail, and the rich
  text's own dialogs.
- Nothing anywhere says what the rule is, so the answer is whatever the call
  site happened to do.

Two measurements drive what follows. Both are from the desktop app itself, with
real key events:

1. Compose's default traversal visits the focusable controls in the order they
   are drawn, skips the disabled and the hidden ones, and wraps around the ends
   of a form. **It is correct for every screen in the app** — the search screen,
   the notes list, the settings screen, the task detail and the task capture
   form all traverse as they are drawn.
2. A field that is *one* line of text but is *drawn* as several — the task title
   wraps over three lines — swallows the Tab key and writes a tab character into
   the text instead of moving the focus. The character is noise in a task's name,
   and the key is the keyboard's way of saying "the next field". This is the
   only demonstrated traversal failure in the app.

# Idea

One small policy for the focus, expressed in one helper, applied to the screens
whose immediate purpose is text entry — and to no others. Traversal stays
Compose's own; the one field that has a reason to differ from the default says
so locally, and nothing else does.

# Decision

## 1. The primary-input focus policy

**A screen whose immediate purpose is text entry takes the focus, once, when the
field appears. A screen that is not about text entry does not take it at all. A
screen never takes the focus back.**

- *Once.* The request is made when the field first appears — not on every
  recomposition, not when the query changed, not when the navigation state
  changed, and not after the person moved the focus to another field. A screen
  that pulls the focus back is a screen that fights the person typing in it:
  every recomposition yanks the cursor back to the beginning of the field.
- *Not at all.* There is no default that grabs the first focusable control on a
  screen. A detail screen that grabs the keyboard costs the person the screen
  they came for.
- *The request follows the field.* A title that is drawn as text until it is
  tapped is not a field to type into, and a focus request against a field that
  is not composed fails rather than waits — so the request is guarded by the
  same condition that decides whether the field is there.

The policy lives in one place, `core/ui/focus/PrimaryInputFocus.kt`:

```kotlin
@Composable
fun RequestPrimaryInputFocus(focusRequester: FocusRequester, enabled: Boolean = true)
```

It is a helper, not a framework: no registry, no manager, no second state
store. Four call sites use it, and all four are the same behaviour — request
once, on appearance, while the field is there.

**An overlay that borrows the focus is not the person leaving.** The command
palette is a Desktop overlay: it takes the focus while it is open and gives it
back when it closes — unless the command that ran took the focus for itself, in
which case the palette hands nothing back. A field that is blurred by it stays a field — the person
is still in that field, one layer down, and the palette hands the focus back
to the control it was opened from when it closes. The shell says that an overlay is up
(`LocalFocusOverlayHolder`), and the field asks before it closes. The rule is
one line in the field and one in the shell, and it is the same rule on both
platforms: on Android there is no overlay, the holder is null, and the field
behaves as it always did.

### The inventory of production focus call sites

Every production call site, with the decision that applies to it. A call site
that is not in this table does not exist: the table is the whole inventory, and
it is the answer to "does every autofocus have a decision behind it?".

**What the scan reads.** The production sources of every module the app is
built from, and of every *production source set* of `:shared`: its `commonMain`,
its `androidMain`, its `jvmMain` and its `jvmAndroidMain`. The platform source
sets are production code of the module — a focus call in one is a focus call
like any other, and a scan that reads only the common code reports green about
code it never read. The other roots are `:core-domain`'s `commonMain`,
`:core-database`'s `commonMain`, `androidMain` and `jvmMain`, `:mvi`'s
`commonMain`, the desktop shell's JVM sources (`:desktopApp`'s `src/main` — the
module has no `jvmMain`; it is a JVM module, so `main` *is* its JVM source set)
and the Android shell's `main`.

The roots are the build's answer, not the gate's guess: `:shared`'s own source
sets are the ones the build configures for production, and a source set the
build does not configure for a platform is neither a root nor an error. Every
declared root is resolved or the gate fails, naming the source set and the path
it expected — a root that is left out in silence is a scan of less code, and a
scan of less code reports green exactly like a scan of all of it.

A call site is recorded with the source set it is in. Two source sets may hold
a file of the same name — `App.kt` is in `commonMain`, in `androidMain` and in
`jvmMain` — and an inventory keyed by the path alone lets the second of them
overwrite the first. A call site that disappears from the inventory is a call
site nobody wrote down.

The test source sets are not read: a test asks for the focus on purpose — to
prove that a screen does *not* take it — and a test's own setup is not a call
site of this policy.

**What counts as a call.** A call is recognised by its name and its
parenthesis, not by one exact spelling: `clearFocus(force = true)`,
`clearFocus(true)` and `clearFocus ()` are the same call site, and a gate
that counts only one of them counts only the code that happens to be written
that way. A call quoted in a comment or in a string is text, not a call the
code makes.

**What a row records.** A row is one call site, and it says how many calls of
that kind the file it names holds. The number is exact: a file that clears the
focus twice is a row with the number two, and a second `clearFocus()` in a file
the table already names is a change the table has to record. A row may name
several files, and then it records that number for each of them. A row marked
**No autofocus** records the number zero: the screen must not ask for the focus
at all.

| Call site | Screen | Decision | Calls | Why |
|---|---|---|---|---|
| `feature/search/SearchScreen.kt` — `SearchInputBar` | Search | **Autofocus** | 1 | The screen is opened to be typed into; a tap on the field is a tap between the person and the thing they came to do. |
| `feature/tags/components/TagsPickerSheet.kt` | Tags picker sheet | **Autofocus** | 1 | The sheet's purpose is to narrow a list by typing; the list is behind the field. |
| `feature/tasks/presentation/components/detail/RelatedTaskPickerSheet.kt` | Related-task picker sheet | **Autofocus** | 1 | The same sheet, with the same purpose. |
| `feature/tasks/presentation/components/detail/TaskTitleRow.kt` — `TitleFieldRow` | Task capture (create) | **Autofocus, capture only** | 1 | The create screen exists to take a title. The detail passes `autoFocus = false`, and the request is guarded by `autoFocus && editing` so the detail's title — text until it is tapped — is never asked for. |
| `feature/tasks/presentation/components/detail/TaskTitleRow.kt` — `TitleFieldRow` — on tap | Task detail | **User action only** | 1 | The same title, asked for the focus when it is tapped: the detail's title is text until then, and the tap is what turns it into a field. The keyboard's way of the same tap — the command that edits the title — asks for the focus in the same place, and it is a user action too. A second request in the same file, and the table says so. |
| `feature/tasks/presentation/components/detail/TaskDescriptionField.kt` | Task description | **User action only** | 1 | The request follows a tap on the description; a detail's description is rendered text until it is tapped. |
| `shell/commands/CommandPalette.kt` | Command palette | **Autofocus** | 1 | The palette is opened to be typed into: the field is the reason it is on screen, and the screen underneath it is not. The request is made once, when the palette appears, and not taken back on every recomposition — a palette that pulled the focus back would fight the person who moved it. |
| `shell/DesktopShellNav3.kt` | Desktop shell | **User action only** | 2 | The shell gives the focus back to the control the palette was opened from, when that control is still there, and to its own menu button when it is not. It is a hand-back dressed as a request: the person opened the palette with a key, and the key that closed it is what asks for the focus again. The request is made before the palette leaves the composition — a palette that is removed first takes the focus with it, and the control underneath it never gets it back. A command that took the focus for itself — one that opens a field, or a sheet that owns the focus while it is up — is the exception: the palette hands nothing back to it. |
| `feature/tasks/presentation/components/ProjectPickerSheet.kt` — `ProjectPickerSearchField` | Project picker sheet | **No autofocus** | 0 | The sheet opens on the list of projects; the query is an optional narrowing of it, not the reason the sheet was opened. |
| `feature/notes/presentation/screen/NotesListScreen.kt` — `NoteSearchField` | Notes list | **No autofocus** | 0 | The notes list is a browse screen with two inputs competing for the same first keystroke. The person who opened it came to read it. |
| `feature/notes/components/NoteQuickAddRow.kt` — `NoteQuickAddRow` | Notes quick add | **No autofocus** | 0 | The same screen, the same reason. The row is one component now, so the row on the task lists, the project list and the tag list is this row as well — none of those screens is about text entry either. |
| `feature/search/SearchScreen.kt` — `focusManager.clearFocus()` | Search | **User action only** | 1 | Clearing the focus when the person leaves the field is the screen giving the focus back, not taking it. |
| `feature/notes/components/NoteQuickAddRow.kt` — `NoteQuickAddRow` — `focusManager.clearFocus()` | Notes quick add | **User action only** | 1 | After a submit the field is emptied and the focus is dropped, so the screen's own focus order resumes from the top. |
| `feature/projects/presentation/screen/ProjectDetailBody.kt` — `focus.clearFocus()` | Project detail | **User action only** | 1 | The same: giving the focus back. |
| `core/ui/rich/CodeBlockLanguageDialog.kt` — `clearFocus()` | Rich-text dialogs | **User action only** | 2 | The dialogs clear the focus when they close. |
| `core/ui/rich/LinkUrlDialog.kt` — `clearFocus()` | Rich-text dialogs | **User action only** | 3 | The same: the link dialog gives the focus back on every way out of it. |
| `core/ui/rich/InternalLinkPickerSheet.kt` — `clearFocus()` | Rich-text dialogs | **User action only** | 1 | The same: the picker sheet gives the focus back when it closes. |

## 2. The Tab traversal policy

**Compose's own traversal is the traversal. A component overrides it only when
the component's own contract says the key means something else, and the
override stays in that component.**

- The default visits the focusable controls in the order they are drawn, skips
  the disabled and the hidden ones, and wraps around the ends of a form. That is
  the order every screen in the app wants, and no `focusProperties` block was
  added anywhere. The hidden ones were measured as well: the search screen puts
  its clear button on the field only while there is a query to clear, and while
  it is not there the walk does not stop at its place — forwards or backwards.
- The one exception is the **task title**: it is one logical line of text drawn
  over three, and a multiline field swallows the Tab key and writes a tab
  character into the text. The title says so itself, with
  `Modifier.tabMovesFocus()` (`core/ui/focus/TabTraversal.kt`), which routes Tab
  and Shift+Tab to `FocusManager.moveFocus` for that field only.
- A **rich editor** is the opposite case: there the Tab key belongs to the
  document. Measured on the desktop app, the editor writes a tab character at
  the cursor and keeps the focus where the person is typing — the key is the
  editor's own action, not a traversal. The editor does not apply the modifier,
  and a test proves the character still lands in the document there.
- The override does not trap the traversal at the ends of the form. Measured on
  the desktop app: the title hands the key forwards to the description and
  backwards to the screen's own back button, and the description — the last
  field of the form — is left to the editor's own meaning of the key, which
  Shift+Tab walks out of. Neither direction writes a tab character into the
  title.
- Nothing intercepts Tab globally. There is no window-level key handler, no
  focus registry, and no traversal engine of our own.

### The inventory of traversals

| Workflow | Default order | Overridden? |
|---|---|---|
| Task capture form | title → description (rich editor); backwards out of the title the walk reaches the screen's own back button | **Yes — on the title only.** The title is one logical line drawn over three, and a multiline field swallows the key. |
| Rich text editor | the key stays in the editor and writes a tab character into the document | **No.** The meaning is the editor's; Shift+Tab still walks the focus out. |
| Search | field → "Word" → "Contains" → save chip → out of the window | **No.** The default is the order the screen is drawn in. |
| Search, with a query | field → the clear button → "Word" → "Contains" | **No.** The clear button is on the field only while there is something to clear; a control the screen has not put on it is not a stop on the walk, in either direction. |
| Notes list | shell chrome → sort → filter chips → search field → quick add | **No.** |
| Settings | shell chrome → the tab rail → the panel's controls | **No.** The walk does not trap: several controls are visited. |
| Task detail | shell menu → window menu bar → back → AI → overflow | **No.** |
| Search save dialog | nothing focused on open; the first Tab enters the modal; the walk goes the name field → the confirm button → the cancel button → the name field again, forwards and backwards; after it closes the focus is dropped and the next Tab restarts at the top of the window | **No.** See below. |
| Search save dialog, empty name | the name field → the cancel button — the disabled confirm is skipped | **No.** A disabled control is not a place the focus can go. |

## 3. Dialogs

**A dialog does not ask for the focus. The traversal enters it anyway, stays
inside it while it is open, and the focus is not left inside it after it
closes.**

An `AlertDialog` on Android is its own window with its own IME: a field that
takes the focus when the dialog opens puts the soft keyboard on the screen
behind the dialog. So the desktop answer — focus the field the person is
about to type into — is wrong on the platform that shares this code. The dialog
therefore takes no focus on its own; the first Tab key walks the focus in, and
the modal keeps what is inside it.

What "keeps what is inside it" means is measured, not assumed. While the
dialog is up the walk visits the dialog's own controls and nothing else — the
name field, the confirm button, the cancel button — in that order, forwards and
backwards, and it wraps around the end of that short list instead of leaving
it. The screen behind the modal is in the same window and its own controls
are focusable, so the claim is checked as a membership: after every key the
focus is read, and it has to be on one of the dialog's own controls. A check
that named a single control of the background would have passed a walk that
had left the dialog for another one.

What happens to the focus when the dialog closes is the measured fact, and it
is not the one a reader might hope for: Compose does not hand the focus back to
the control that opened the dialog. That control is in the window behind the
modal, and the modal took the focus with it — so the focus is dropped, and the
next Tab key starts the traversal again at the top of the window. The
limitation is recorded rather than papered over with a focus manager of our
own; what must hold is that the focus is not left on the dialog's destroyed
nodes and that the traversal still works afterwards.

# Rationale

- **A policy that is not written down is a policy that is re-decided per call
  site.** The inventory above is the real deliverable of #3922: not four new
  focus requests, but a list in which every request has a reason and every
  non-request has a reason too.
- **The helper earns its place.** Four call sites want the same behaviour, and
  the behaviour has a subtlety worth having in one place — the request is made
  once and is guarded by whether the field is there. That is a helper, not a
  framework; the alternative, four copies of the same `LaunchedEffect`, is four
  places to get subtly wrong. There is no evidence for a registry, a manager
  or a second state store, so there is none.
- **The stale issues were not resurrected.** #2016 and #2061 describe an API
  that does not exist. Their *intent* — a focus policy — is what this decision
  is; their *shape* — `PrimaryInputFocus` as a type, `asPrimaryInput` as a
  modifier, `reportFieldFocus` as a reporting seam — is not, because nothing in
  the tree needs it and #3922 asks for no obsolete API to be reintroduced
  without evidence of a real multi-consumer need.
- **The traversal was measured before it was changed.** Compose's default is
  already right on every screen, so the only change is the one field whose own
  contract (a title is one line) the default contradicts. A global Tab handler
  would have been simpler to write and would have taken the Tab key away from
  the rich editor, where it means something.
- **Android is untouched.** The autofocus sites are the same screens on both
  platforms, and the request they make is the request that screen already made;
  the soft keyboard's behaviour is Android's, and the one screen that could
  open it by accident — a dialog — is left alone. `tabMovesFocus()` is desktop
  only: Android has no Tab key, and a modifier that changed what a hardware
  keyboard does on a phone would be a change nobody asked for. The explicit
  Android no-autofocus test belongs to #2092, which stays open as that
  follow-up.

# Consequences

- `RequestPrimaryInputFocus` is the only way a screen asks for the focus. A new
  text-entry screen that should take the focus calls it; a new screen that
  should not, does not. The table above is where a new call site is recorded.
- The task title no longer accepts a tab character. A title that used to be
  typed with a Tab in it now moves the focus to the description instead — the
  change is visible and intentional, and the title's own text is one line.
- The notes search field has a `testTag` (`NOTES_SEARCH_INPUT`) it did not have:
  the quick-add row had one and the search field did not, which left the notes
  screen with exactly one addressable field and made the traversal over it
  impossible to state.
- The desktop tests read the focus *after* the key, from the `Focused`
  semantics — the same thing the IME reacts to — so a test that passed while
  the keyboard stayed closed would be testing nothing.
- The two focus behaviours are documented in one place and can be changed in
  one place. The next screen that needs a different rule changes this file and
  this helper, not four call sites.
- The inventory is read per call site, not per file, and the numbers in it are
  exact. A screen that asks for the focus twice has a row that says two, and
  the architecture gate counts the calls in the production code against the
  rows: an extra request in a screen that is already listed is a change the
  table has to record, and a request that disappears is a change the table has
  to lose. The same holds for the hand-backs, which are counted apart from the
  requests: giving the focus back is not taking it.
- The gate reads the app shells' production sources too. A focus call in a
  shell is a focus call like any other, and a policy that is enforced over
  `:shared` alone is a policy the shells can break by accident.

# Links

- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/focus/PrimaryInputFocus.kt`
  — the focus policy.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/focus/TabTraversal.kt`
  — the traversal override.
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/feature/focus/PrimaryInputFocusPolicyTest.kt`
  — who takes the focus, and who never does.
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/feature/focus/TabTraversalTest.kt`
  — where the Tab key goes.
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/feature/tasks/presentation/components/detail/TaskTitleRowFocusTest.kt`
  — the capture/detail contract the policy preserves.
- #3922 — the focus policy issue.
- #3923 — the traversal issue.
- #2092 — the Android no-autofocus regression test, still open.
- #1756, #2016, #2061 — the stale descriptions this decision supersedes.
