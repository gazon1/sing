---
title: "The Task Editor's boundary is not reusable by Project Editor; the shared pieces already live in core"
date: 2026-12-05
status: accepted
tags: [research, tasks, projects, editor, compose, architecture]
issue: "#3311"
---

# The Task Editor's boundary is not reusable by Project Editor; the shared pieces already live in core

## Context

[#3311](https://github.com/gazon1/sing/issues/3311) asks, before any broader editor
abstraction is extracted or any code is moved into a cross-feature module, whether
another real feature has the same problem as the Task Editor and compatible semantics.
Project Editor is the candidate it names. NoteEditor is explicitly out of scope: it is
deliberately different (rich text, note switching, rewrite watcher, its own lifecycle).

The comparison below is read off the current code, not off a proposed generic editor
design. Nothing in production changed to produce it.

The Task Editor's shared surface is real and recent: one composer serves TaskCreate and
TaskDetail, and it was split into two public entry points because the *kind* of text
source is a compile-time property of the parameter, not a runtime question
(`OwnedText` for the detail editor, `StaticText` for the create editor). Both are
domain types in `core-domain`'s `core/text` (`TextFieldSource.kt:83`/`:71`), not `core/ui`
components.

## Idea

Three options, as the issue frames them:

1. **Extract** a cross-feature editor module that both Task Editor and Project Editor
   consume.
2. **Reuse existing primitives**: keep the features separate and let both take what
   already lives in the core layer (`core/ui`, plus `core-domain`'s `core/text`).
3. **Keep separate**, and record why, so the question is not re-opened on the next
   feature that grows an editor.

## Decision

**Option 3 — keep Task Editor and Project Editor separate. No extraction.**

The Task Editor's reusable boundary is **task-domain-shaped, not editor-shaped**. Every
part of it that a second feature would want to reuse is either already in the core layer
(`core/ui`, and `core-domain`'s `core/text` for the text sources — and already reused) or
is bound to task semantics that Project Editor does not have and should not acquire.

The one piece of genuine duplication the comparison found is **not** a task↔project
duplication: it is a pair of near-identical overlay holders inside `core/ui`
(`OverlayState` and `DialogState`), plus a ~10-line back-guard that both editors
re-implement on top of shared primitives that already exist. Both are core-level
cleanups, not evidence that the Task Editor boundary should be widened.

## Rationale

### 1. Side-by-side ownership and lifecycle

| Dimension | Task Editor | Project Editor | Compatible? |
|---|---|---|---|
| **Presentation** | One composer, three entry points: private shared `TaskEditorContent` (`TaskEditorContent.kt:145`), public owned-source `TaskEditorContent` (`:652`), public static-source `TaskCreateEditorContent` (`:746`). Plus `TaskEditorModel` (27 fields), `TaskEditorCallbacks` (28 fields, `TaskEditorCallbacks.kt:189`), `TaskEditorSheetsHost` (534 lines), `TaskSaveBar`, `TaskAttributeCard` and the planning/priority/due/estimate rows. | `ProjectEditorScreen.kt` (477 lines): `ProjectEditorScreen` (`:78`), `ProjectEditorContent` (`:124`), `EditorTopBar` (`:292`), `IdentitySection` (`:352`, two plain `OutlinedTextField`s at `:374`/`:386`), `AppearanceSection` (`:399`, `ColorSwatch` at `:417`, `FilterChip` at `:437`), `OrganizationSection` (`:458`, `FilterChip` at `:464`). | **No.** The Task Editor is a *row* editor (tap a value → open a picker sheet). The Project Editor is a *form* editor (two free-text fields, a swatch grid, two chips). |
| **Domain→presentation mapping** | Pure projection functions with no Compose and no ViewModel: `taskCreateEditorModel` / `taskCreateEditorCallbacks` (`TaskCreateEditorProjection.kt:37`/`:77`), `taskDetailEditorModel` (`TaskDetailEditorProjection.kt:42`). | None. The screen reads `ProjectEditorUiState` and passes `state.nameSource` / `state.descriptionSource` (`ProjectEditorUiState.kt:60`/`:65`) straight into the section; there is no projection layer to share. | **No.** Project Editor has nothing to project *from* — there is no editor model to build. |
| **Draft ownership** | Two different mechanisms: **create** = `TaskCreateViewModel` extends `DraftMviViewModel<TaskDraft, …>` and autosaves/restore through `DraftStore` under `TaskCreateDeps.DRAFT_KEY` (`TaskCreateViewModel.kt:28-69`); **detail** = `TaskDetailCoordinator` (`:96`) + `TaskDraftSlot` (`TaskDraftSlot.kt:92`) writes the draft back into the task row, flushed on back (`TaskDetailEditor.kt:103`) and on dispose (`TaskDetailContent.kt:158`). | **None.** `ProjectEditorViewModel` (`:36`) is a plain `MviViewModel` with baseline snapshots (`ProjectEditorUiState.kt:30-34`) and an `isDirty` comparison (`:36`). No `DraftStore`, no autosave, no restore. | **No.** "Draft" already names three different mechanisms in this codebase (persisted store, row-write, debounced row-write). A fourth would be a new mechanism, not a reuse. |
| **Validation & save** | Title validation lives in the domain (`TaskTitleValidation.error`, `REQUIRED_MESSAGE`), and the error is drawn **under the field** (`titleError` on the editor). Create saves explicitly through `TaskSaveBar` (create-only, `TaskCreateScreen.kt:159`); detail saves implicitly by autosaving into the row. | Validation lives in the domain too (`ProjectsDomain.validateName` → `AppError.Validation`), but the error is drawn in a **dialog** (`EditorErrorDialog`, `ProjectEditorScreen.kt:339`) and the top bar's check icon is the save (`EditorTopBar`, `:292`). Save is always explicit. | **Partly.** Both validate in the domain and both refuse a blank name. But the two render the refusal differently (inline under a field vs a modal dialog), so even the validation *presentation* is not shared code today. |
| **Navigation, Back, IME** | `guardedBack` + `ImeAwareBackHandler` + `DiscardChangesDialog` (`TaskCreateScreen.kt:117-145`); the detail editor instead flushes the draft and only then navigates (`TaskDetailEditor.kt:99-107`). | The same trio, near-verbatim: `guardedBack` (`:88`), `ImeAwareBackHandler` (`:101`), `DiscardChangesDialog` (`:104`). | **Yes — but already shared.** `DiscardChangesDialog` and `ImeAwareBackHandler` are `core/ui` components; Project Editor already imports and uses them. Only the ~10-line `when { saving / dirty / else }` decision is repeated. |
| **Sheets, pickers, platform** | `DialogState<TaskEditorSheet>` (`TaskCreateScreen.kt:90` uses `rememberDialogState`) over exactly 17 sheet types (`TaskEditorSheet.kt:6` — date, time, start date/time, deadline, reminder, priority, workflow state, project, tags, recurrence, checklist, attachments, dependencies, estimate, time entry, more-parameters) rendered by `TaskEditorSheetsHost`. Platform integrations: notification-permission request, AI action button, internal-link search, time entry. | A private sealed `EditorSheet { Icon; Parent }` (`ProjectEditorScreen.kt:242`) with two local hosts (`:252`, `:273`). No platform integration beyond a recent-emoji store. | **No.** Both use a Material3 bottom sheet, but not the same one throughout: nine of the Task Editor's sheets go through its own `TaskEditorSheetHost` (`feature/tasks/presentation/components/TaskEditorSheetHost.kt:62`, `ModalBottomSheet`) — a host that is shared, not private: 12 call sites across 5 files (plus the file that defines it), three of them outside the Task Editor (`ChecklistEditorSheet.kt:50`, `AttachmentsSheet.kt:82`, `TagsPickerSheet.kt:167`), while the reminder (`TaskReminderSheet.kt:102`), scheduling (`TaskSchedulingSheet.kt:286`) and time-entry (`TimeEntryEditorSheet.kt:125`) sheets use `core/ui`'s `BottomSheetHost` — the same one Project Editor uses. The sheet *set* is entirely task-domain. |
| **Tests** | Task side: `CreateAndEditFieldParityTest`, `CreateTaskFlowTest`, `TaskCreateDebounceTest`, `TaskDetailDraftSurvivesThePopTest`, `TaskEditorDraftTest` (androidTest). | Project side: `ProjectEditorViewModelTest` (jvmTest) and `ProjectsFlowTest` (desktop, 4 cases: empty list, create puts a card, open reaches detail, close cascade sheet). | **No shared harness.** The task tests exercise draft persistence and field parity; the project tests exercise an explicit-save form. |

### 2. Concrete duplication, with references

**Duplication A — the back-guard trio (small, and mostly already extracted).**

`TaskCreateScreen.kt:117-145` and `ProjectEditorScreen.kt:86-110` implement the same
guard: a `guardedBack` lambda that pops on `saving`, asks on `dirty`, pops otherwise;
an `ImeAwareBackHandler { guardedBack() }`; and a `DiscardChangesDialog`. The two
guards differ only in the middle arm's data source (`state.isDirty` from the draft
state vs `isDirty` from baseline comparison) and in whether the "discard" arm also
clears a draft (`TaskCreateIntent.Discard`).

The reusable part is already reusable: `DiscardChangesDialog`
(`core/ui/components/DiscardChangesDialog.kt`) and `ImeAwareBackHandler`
(`core/ui/components/ImeAwareBackHandler.kt`) are `core/ui` components, and both
editors already import them. `DiscardChangesDialog` has three call sites in the whole
app (TaskCreate, ProjectEditor, SavedAgenda); `ImeAwareBackHandler` has 10
occurrences across 6 files; `rememberBridgedTextFieldState` has 47 occurrences in
`shared/src/commonMain` (64 repo-wide). The primitives are the shared layer, and both
editors are already on it.

**Duplication B — two single-overlay holders in `core/ui`.**

`core/ui/components/OverlayState.kt` (`rememberOverlayState`, used by Project Editor)
and `core/ui/components/DialogState.kt` (`rememberDialogState`, used by Task Editor,
SavedAgenda and others) are near-identical: one active overlay of a sealed type,
`rememberSaveable`-restored by class name, same doc text about payload-carrying types
not being restorable. They differ in API names (`show`/`dismissSheet` vs
`show`/`dismiss`) and in `OverlayState`'s extra overflow-menu and snackbar members.

This is the one place where two components really are the same component. It is also
**not** a task↔project finding: it is a `core/ui` finding, and consolidating it would
touch `core/ui` and its consumers — 11 files use `rememberOverlayState`, 6 use
`rememberDialogState` in `shared/src/commonMain` (both counts include the two files
that define them) — not the Task Editor boundary.

**Duplication C — the row idiom. Not duplication.**

`TaskAttributeCard` is used ten times inside the Task Editor
(`TaskEditorContent.kt:351, 369, 390, 474, 528, 539, 551, 585, 610` and
`TaskEditorSheetsHost.kt:328`) and has **no**
counterpart in Project Editor, whose "appearance" and "organization" rows are
`ColorSwatch` + `FilterChip` and whose "identity" rows are `OutlinedTextField`. The
two surfaces share an *interaction* (tap → sheet) but not a *component*. Making them
share one would mean re-expressing Project Editor as an attribute-row editor — which
the issue puts out of scope ("Refactoring Project Editor merely to make it resemble
Task Editor") and which would not remove code, only move it.

**Duplication D — the word "draft". Not duplication.**

Three mechanisms answer to it: `DraftStore` persistence (Task create),
debounced row-write via `TaskDraftSlot` (Task detail), debounced row-write via
`ProjectDetailDraftPersistence` (Project **detail** — a different surface from the
Project Editor, `ProjectDetailViewModel.kt:471`, `ProjectDetailDraftPersistence.kt:51`
with a 300 ms debouncer at `:63`). Project **Editor** has none of them. Sharing a
"draft editor" contract here would mean adopting a persistence lifecycle Project
Editor has never had — a product change, not an extraction.

### 3. The smallest reusable seam, if extraction were justified

If someone later justifies extraction, this is the smallest seam that removes real
duplication, and it is a `core/ui` one, not a task-editor one:

- **`core/ui/components/UnsavedChangesGuard.kt`** (new, ~40 lines): a composable
  taking `isDirty`, `isSaving`, `onBack`, and rendering
  `ImeAwareBackHandler` + `DiscardChangesDialog` + the `when` ladder. It would delete
  `TaskCreateScreen.kt:117-145` and `ProjectEditorScreen.kt:86-110` and replace them
  with one call each. It does **not** make the Task Editor reusable by Project Editor:
  it is a guard, not an editor.
- **One overlay holder in `core/ui/components`** instead of `OverlayState` +
  `DialogState`: merge `DialogState.kt` into `OverlayState.kt` (or the reverse) and
  migrate the consumers — 11 files use `rememberOverlayState` and 6 use
  `rememberDialogState` in `shared/src/commonMain` (including the two files that define
  them), among them `TaskCreateScreen.kt:90`,
  `SavedAgendaScreen.kt`, `ProjectEditorScreen.kt:131`, `TaskEditorContent.kt` and
  `TaskDetailContent.kt`. Both files' doc text already cross-references each other
  (`@see rememberDialogState` / `@see rememberOverlayState`), which is the tell that the
  split is historical rather than semantic.

**What a Task-Editor-shaped extraction would actually move**, so the cost is on record:
`TaskEditorContent.kt` (1049 lines), `TaskEditorModel.kt`, `TaskEditorCallbacks.kt`,
`TaskEditorSheetsHost.kt`, `TaskSaveBar.kt`, `TaskAttributeCard.kt`,
`TaskTitleRow.kt`, `TaskDescriptionField.kt`, `TaskEditorPlanningRows.kt`,
`TaskEditorPriorityRow.kt`, `TaskEditorDueDateRow.kt`, `TaskEditorEstimateRow.kt` —
into a new cross-feature module, plus a rename of every task-specific type
(`TaskEditorModel`, `TaskEditorCallbacks`, `TaskEditorSheet`) to a generic name. The
row set would have to be split into "generic attribute row" and "task row", because
priority, recurrence, workflow state, checklist, attachments, estimate, reminders and
relations have no Project Editor counterpart. The consumer count of the "generic" half
would be **one**: Project Editor's five editable properties (name, description, color,
icon, parent) versus the Task Editor's 27 model fields — and even the color and icon
rows differ, because the Task Editor has no color or icon property to render.

### 4. Recommendation

**Keep the features separate. No extraction, no new module, no new abstraction.**

- The Task Editor's boundary stays where it is: `feature/tasks/presentation/components/detail/`.
  It is a task-domain editor, and widening it would move task vocabulary into a shared
  module where only Project Editor would use the generic half.
- Project Editor already reuses the shared primitives it needs
  (`DiscardChangesDialog`, `ImeAwareBackHandler`, `rememberBridgedTextFieldState`,
  `TextFieldFlush`, `BottomSheetHost`, `TopAppBar`, `NotificationHost`, `ResultDialog`,
  `ColorSwatch` — all `core/ui`; `FieldOwnedText`/`StaticText` — `core-domain`'s
  `core/text`). There is nothing left for it to reuse that is not already in the core
  layer.
- If the duplication is worth spending on, spend it on the two `core/ui` items —
  `OverlayState`/`DialogState` and a shared unsaved-changes guard — as their own
  change. Neither is a Task Editor extraction.

**No production code or dependency changed.** This record is the deliverable.

## Consequences

- **The question is answered and closed for Project Editor.** The next feature that
  grows an editor is compared against this record, not against a re-reading of both
  editors.
- **Project Editor keeps its own lifecycle.** No `DraftStore` persistence, no
  autosave, no restore. If Project Editor should survive process death, that is a
  product decision to be made on its own (the machinery already exists in
  `DraftMviViewModel` + `DraftStore`), and it is a separate change.
- **The `core/ui` consolidation stays on the table as its own change.** It is not
  blocked by this decision; it was never a Task Editor question.
- **The Task Editor's own split stays as it is.** Two public entry points
  (`TaskEditorContent` / `TaskCreateEditorContent`) because the source kind is a
  compile-time property. A generic editor module would have to erase that distinction
  or reproduce it twice.
- **NoteEditor stays out.** It was not compared, per the issue's scope.

## Amendment, 2026-12-12: the shared rich-text engine is a different boundary

The decision above stands: the Task Editor and the Project Editor stay separate, and
there is no extraction between them.

It has to be read next to a decision that was made later and says something else.
The rich-text engine — the editor library, its session, its codec, its surfaces — now
lives in one shared package, `core/ui/rich`, and is used by the Notes editor and by
the Task *description*. That boundary is **not** the one this record is about, and it
does not make the Project Editor a rich-text editor consumer:

| | This record (Task ↔ Project) | The rich-text boundary (#3500) |
|---|---|---|
| What it decides | whether the two *editors* share a screen, a model and a save lifecycle | where the *editor library* is named from |
| What it shares | nothing | the state, the baseline, the dispatch, the conversions |
| What stays apart | the presentation, the draft, the validation, the navigation | the document, the save, the draft, the navigation, the URI routing |
| Who it concerns | Task Editor, Project Editor | Notes, Task description |

The Project Editor is a *form* editor: a name, a description, a colour, an icon, a
parent. Its description is a plain text field, and nothing in this amendment turns
it into a rich-text one — that would be a product decision, and it would be a fourth
editor to compare against both records above.

The two records answer different questions, and the reason the rich-text one exists
at all is that *two* real features had the same problem with the same semantics: the
Notes editor and the Task description both edited a rich-text document with the same
library, and they had grown two copies of the same mechanics. Project Editor is
neither of them.

See [2026-12-12-the-rich-text-engine-lives-behind-one-package.md](2026-12-12-the-rich-text-engine-lives-behind-one-package.md)
for that boundary, its dependency graph and the gate that holds it.

## Links

- Issue [#3311](https://github.com/gazon1/sing/issues/3311) — this decision
- [2026-11-14-create-and-edit-are-one-editor.md](2026-11-14-create-and-edit-are-one-editor.md) — create and edit share a renderer, not a ViewModel or a save lifecycle
- [2026-11-29-the-task-detail-screen-is-a-composition-root.md](2026-11-29-the-task-detail-screen-is-a-composition-root.md) — the detail screen composes; the coordinator owns the draft
- [2026-10-21-the-editor-owns-its-sheets-and-its-model.md](2026-10-21-the-editor-owns-its-sheets-and-its-model.md) — the editor owns its sheets and its model
- [2026-09-08-projects-ux-rework.md](2026-09-08-projects-ux-rework.md) — the Project Editor's current shape
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/components/detail/` — the Task Editor surface
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/projects/presentation/screen/ProjectEditorScreen.kt` — the Project Editor surface
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/components/OverlayState.kt`, `DialogState.kt` — the one genuine duplication, in `core/ui`
- `core-domain/src/commonMain/kotlin/com/singularity/todo/core/text/TextFieldSource.kt`, `FieldOwnedText.kt` — the text sources (`StaticText`, `OwnedText`, `FieldOwnedText`) both editors already share
