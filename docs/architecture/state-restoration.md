# State restoration: what survives which boundary

> Reference. The inventory behind issue [#3273](https://github.com/gazon1/sing/issues/3273):
> which state the app keeps, which boundary each state has to survive, and where the
> current mechanisms stop.
>
> This document mixes two kinds of statement, and they are kept apart on purpose:
> **the guarantees** (what each mechanism promises, and which boundary it crosses) are
> the architectural contract and do not go stale; **the counts** are a point-in-time
> inventory of one tree — the one at commit `2c2b602408` — and do. A count that
> matters (the `0`s) is one to re-check, not one to quote later. No line numbers are
> part of the contract: names of files and symbols are, line numbers are not.

The decision that came out of this inventory is in
[`docs/decisions/2026-11-28-the-app-does-not-need-a-state-keeper-abstraction.md`](../decisions/2026-11-28-the-app-does-not-need-a-state-keeper-abstraction.md):
**do not adopt a generic state-keeper contract.** The three mechanisms the app already
has cover every boundary the app currently promises; the one gap that is real is
small, local, and belongs in the screens that own it.

## The mechanisms that already exist

| Mechanism | Where it lives | What it restores | Android | JVM Desktop |
|---|---|---|---|---|
| Compose `rememberSaveable` | `feature/`, `core/ui/components/FormState.kt` | the values a screen explicitly marks as saveable | yes — a rotation and a process death | the window provides a registry, but nothing drives a save cycle and the registry is in-memory, so in practice a plain `remember` |
| Compose's own savers (`TextFieldState.Saver`) | every `rememberTextFieldState` call site | the text of a text field | yes | as above |
| Nav3 saved state (`navSavedStateConfig()`, `navKeySaver`) | `feature/nav/Nav3SavedState.kt`, `feature/nav/Nav3StateFactory.android.kt` | the selected route and every back stack | yes — `rememberNavBackStack(config, key)` | no — `rememberInMemoryNavBackStack`, `feature/nav/Nav3StateFactory.jvm.kt` |
| `DraftStore` (DataStore Preferences, JSON per key) | `core/draft/DraftStore.kt` | an editor's draft | yes — survives process death | yes — survives a desktop restart |
| Room + DataStore domain persistence | `core/database/`, feature repositories | domain data | yes | yes |

`SavedStateHandle` is available in common code (`androidx.lifecycle:lifecycle-viewmodel-savedstate:2.11.0`
ships it in `commonMain`), and the Nav3 decorators that could feed it are already
applied (`feature/nav/Nav3State.kt` — the `ViewModelStore` decorator first, the
`SaveableStateHolder` decorator last). That makes it an **available integration
path**, not a working restoration guarantee: a ViewModel still has to take the
handle, put state in it, and read it back. The app uses `SavedStateHandle` in **0**
places and `SavedStateRegistry` in **0** places in production code — the only mention
of either in the whole tree is a comment in `feature/nav/Nav3State.kt`.

## Where the state lives today

Counts below are the point-in-time inventory of the tree at `2c2b602408`; the
mechanisms and the boundary they cross are the contract.

| Owner | Count in `feature/` production code | Examples |
|---|---|---|
| ViewModel `StateFlow` | the bulk of the screen state | search query (`SearchViewModel._queryString`), agenda selection (`AgendaViewModel`: `isSelectionMode`, `selectedTaskIds`), calendar anchor/view mode (`CalendarViewModel.CalendarState`), notes filter and sort (`NotesListViewModel`) |
| plain `remember { … }` in a composable | **107** sites in **52** files | sheet bodies (`RecurrencePickerSheet.kt`), pickers (`RelatedTaskPickerSheet.kt`), screen-local flags (`TaskCreateScreen.kt`) |
| `rememberSaveable` | **30** occurrences in **11** files | `TaskDetailContent.kt` (AI and time-entry sheets), `StatisticsScreen.kt`, `SettingsScreen.kt`, `ImageViewerScreen.kt`, `LoginFormState.kt` |
| `rememberDialogState` / `rememberOverlayState` | **10** / **18** call sites | `TaskDetailContent.kt`, `TaskCreateScreen.kt`, `core/ui/components/DialogState.kt`, `core/ui/components/OverlayState.kt` |
| `DraftStore` (DataStore) | 2 editor base classes + 2 direct users | `TaskCreateViewModel`, `NoteEditor` (both `DraftMviViewModel`), `AgendaViewModel`, `CalendarViewModel` |
| Room / DataStore | all domain data | tasks, notes, projects, tags, settings |

The two shared holders save their active sheet: it is kept in a `rememberSaveable`,
encoded as the name of the sheet's class, so a sheet survives a configuration
change for every one of those call sites. The decision is in
[`docs/decisions/2026-11-28-a-sheet-is-restored-by-the-name-of-its-class.md`](../decisions/2026-11-28-a-sheet-is-restored-by-the-name-of-its-class.md).

One of those rows decides the whole question:

- **The editor sheets that promise the user their work is safe do not use them.** The draft
  path (`DraftMviViewModel`) is a separate, explicit mechanism with its own lifecycle —
  restore-then-autosave, a 500 ms debounce, an explicit save that moves the checkpoint,
  a discard that keeps the autosave as a safety net. It is not state restoration in the
  `rememberSaveable` sense, and a generic keeper would have to reproduce all of it to be
  useful.

## The survival matrix

Boundaries, and what crosses each one today:

| State class | recomposition | nav away + back | config change (rotation) | process death | app restart | desktop restart |
|---|---|---|---|---|---|---|
| Navigation: selected route, back stacks | ✅ | ✅ | ✅ (Nav3 saved state) | ✅ (Android) | ✅ (Android) | ❌ (in-memory stack) |
| Screen state in a ViewModel (query, filter, selection) | ✅ | ✅ (the ViewModel is entry-scoped) | ✅ (the ViewModel outlives the Activity) | ❌ | ❌ | ❌ |
| Transient screen UI marked `rememberSaveable` | ✅ | ❌ | ✅ | ✅ (Android) | ✅ (Android) | ❌ |
| Editor sheet (the shared `DialogState` / `OverlayState` holders) | ✅ | ❌ | ✅ | ✅ (Android) | ✅ (Android) | ❌ |
| Transient screen UI in a plain `remember` | ✅ | ❌ | ❌ | ❌ | ❌ | ❌ |
| Text-field content (`rememberTextFieldState`) | ✅ | ❌ | ✅ (Compose's own saver) | ✅ (Android) | ✅ (Android) | ❌ |
| Editor draft (`DraftStore`) | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| Domain data (Room / DataStore) | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |

Some honest notes about the Desktop column. The first three are separate facts — the
old wording, "the desktop has no saved state", collapsed them into one:

- **Availability: the desktop provides a registry.** The skiko platform composition
  locals provide a `DisposableSaveableStateRegistry`
  (`androidx/compose/ui/platform/CompositionLocals.skiko.kt`), so
  `LocalSaveableStateRegistry.current` is not null. The application window reaches it
  through `Window` → `ComposeWindow` → `ComposePanel` → `ComposeContainer` →
  `ComposeScene` → `ProvidePlatformCompositionLocals`; the desktop test harness reaches
  the same provider, which is why the test can stand in for the app.
- **Saving: the registry works.** `rememberSaveable` registers its value and
  `performSave()` returns it. The registry is backed by
  `androidx.savedstate:savedstate-desktop`, a real implementation — the
  `savedstate-compose-desktop` artifact is not the empty stub an older ADR called it.
- **Persistence: nothing restores it.** The AWT layer exposes `saveState()` and a
  `savedState` parameter, but the `Window` composable the app uses never wires them,
  and nothing in the app persists the saved values. A saveable value therefore does
  not outlive the composition it was created in, and nothing at all survives a desktop
  restart except what was persisted.

  `desktopApp/src/jvmTest/kotlin/com/singularity/todo/core/ui/components/DesktopSaveableStateTest.kt`
  pins all three, including that the registry it observes is the platform's own. An
  earlier reading of this tree claimed the registry was absent altogether, and the
  test proved that wrong.
- **What survives a desktop restart is what was persisted**: the domain data and the
  drafts. In-memory state is not persistence, and no amount of a saveable-state
  contract would change that.

The app states its own promises in two Maestro flows, and both are honoured today:
`Maestro/flows/lifecycle/03-rotate-in-editor.yaml` ("rotating while the task editor is
open keeps it usable") and `Maestro/flows/lifecycle/01-kill-restart-persist.yaml`
("data survives a process kill and a plain relaunch"). Neither names a transient
screen flag.

## The gaps

The one real gap is closed. What is left is a fact about the platform and a
per-screen decision, not a hole in the mechanisms.

### Closed — the editor sheets lost their open state on a rotation

`TaskDetailContent.kt` opens the task's editor sheets through
`rememberDialogState<TaskEditorSheet>()`, and `TaskCreateScreen.kt` does the same.
The two sheet flags on the *same screen* — `showAiSheet` and `showTimeEntrySheet` —
are `rememberSaveable`. So a rotation used to keep the AI sheet open and close the
recurrence, scheduling, priority, project and tag sheets under the user's finger.

The two shared holders now save their active sheet — by the name of the sheet's
class — so the sheet comes back with the screen. The reproducer
`desktopApp/src/jvmTest/kotlin/com/singularity/todo/core/ui/components/DialogStateRestorationTest.kt`
drives the real holder against a real saved-state registry and rebuilds the
composition the way a rotation does; it asserts that the open sheet comes back,
and that a sheet the build cannot decode comes back as no sheet.

Decision: [`docs/decisions/2026-11-28-a-sheet-is-restored-by-the-name-of-its-class.md`](../decisions/2026-11-28-a-sheet-is-restored-by-the-name-of-its-class.md).

The decode was also checked against an **obfuscated release build**, because a
minified debug build proves nothing about renaming (AGP runs R8 on a debuggable
variant with a global `-dontobfuscate`). In the release build every class name
moves — `TaskEditorSheet$Date` becomes `izc` — and the decode still works: the
object's own field is found by its type, and the name that is saved is the name
the build gives the class at runtime. A sheet stayed open across a rotation on
that build, and **no ProGuard keep rule was needed**.

The decode checks the **hierarchy**, not only the name: a saved name that
points at a class of another sheet hierarchy — a class that exists, and is a
sheet all the same — is refused. The two holders know the type they expect at
runtime (`rememberDialogState` and `rememberOverlayState` are `reified`), so the
class is compared with that type, and a class that is not an instance of it is
dropped like a name that resolves to nothing. The call sites are unchanged by
this: they still write `rememberDialogState<TaskEditorSheet>()`.

Two things the fix does not do, on purpose:

- **The in-progress state inside those sheets goes with them.** The recurrence rule
  being built (`RecurrencePickerSheet.kt`), the time entry fields
  (`TimeEntryEditorSheet.kt`) and the scheduling fields (`TaskSchedulingSheet.kt`)
  are plain `remember` as well. Fixing the holder restored the sheet; it did not
  restore what the user typed into it. That is a decision per sheet.
- **A sheet that carries a payload is not restored.** A name names the sheet's
  class, not its arguments, so a sheet like `SavedAgendaDialog.Copy(viewId)` comes
  back as no sheet — the same state it was in before the fix, and the safe
  direction. No screen asks for it yet.

### Not a gap: ViewModel-owned screen state after process death

The search query, the agenda selection and the notes filter are lost when the process
dies: no ViewModel in the app takes a `SavedStateHandle`, and the Nav3 entry decorators
alone cannot restore a `MutableStateFlow`. That is a fact, not a demonstrated defect —
nothing in the app promises it, no flow asserts it, and no user story asks for it.
Restoring it is a per-screen decision (`SavedStateHandle` is already on the classpath
in common code, so the integration path is open), not a framework question. It becomes
a gap the day a flow or an issue asks for it, and it is listed as such in the follow-up
issue ([#3294](https://github.com/gazon1/sing/issues/3294)) rather than fixed here.

The same holds for the dismissed nudges in `StatisticsScreen.kt`, which are
deliberately plain `remember` (ADR `2026-10-20-a-transient-state-carries-what-the-user-chose.md`),
and for the desktop, where nothing but the persisted state survives a restart.

## The options, in the order the issue asks for them

| Option | What it would be | Verdict |
|---|---|---|
| **1. Use what exists** — Nav3's saved state, Compose's `rememberSaveable` and its savers, `SavedStateHandle` from common code | no new API; each gap is fixed where the state lives | **chosen.** It covers every boundary the app promises, and it is the smallest change that does. |
| **2. A small app-level adapter** — one `StateKeeper`-like holder in `:shared` wrapping `rememberSaveable` / `SavedStateHandle` | a new module or a new core class | **rejected.** It would be a second name for `rememberSaveable` on Android and for nothing on the desktop; there is no caller that cannot already write `rememberSaveable` in the screen that owns the state. |
| **3. A framework-neutral `StateKeeper` contract** — a lifecycle-agnostic API with serialization, key scope, consume-once and unregister rules | a new module, a new contract, a new set of rules | **rejected.** No consumer has been demonstrated, the contract would have to reproduce the draft lifecycle to be worth anything, and it would add a retention authority next to the three that already work. |

The decision, its rationale and the conditions that would reopen it are in the ADR.

## Links

- Issue: https://github.com/gazon1/sing/issues/3273
- Follow-up: https://github.com/gazon1/sing/issues/3294
- Decision: `docs/decisions/2026-11-28-the-app-does-not-need-a-state-keeper-abstraction.md`
- MVI boundary: `docs/architecture/mvi-library-boundary.md`
- Draft lifecycle: `docs/decisions/2026-11-26-the-draft-keeps-one-value-and-one-snapshot.md`
- Saved state contract: `docs/decisions/2026-09-29-saved-state-config-must-be-per-graph.md`
- Route survives the rotation: `docs/decisions/2026-11-25-the-selected-tab-survives-the-configuration-change.md`
- Desktop nav stack is in-memory: `docs/decisions/2026-09-16-nav3-desktop-in-memory-no-savedstate.md`
  (its premise — "the desktop registry is always null" — is corrected in that ADR)
