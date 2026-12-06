---
title: "OverlayState and DialogState are one holder; consolidate onto OverlayState and drop its unused overflow and snackbar members"
date: 2026-12-05
status: accepted
tags: [research, ui, compose, architecture, state-restoration]
issue: "#3377"
---

# OverlayState and DialogState are one holder; consolidate onto OverlayState and drop its unused overflow and snackbar members

## Context

[#3377](https://github.com/gazon1/sing/issues/3377) asks for an audit of the two
overlay holders in `core/ui/components` before anything is consolidated or
migrated. The audit below is read off the current tree (`7ea0d09319`); nothing in
production changed to produce it.

The two definitions:

- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/components/OverlayState.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/components/DialogState.kt`

and the seam they share:

- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/components/SheetRestore.kt` (expect)
- `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/ui/components/SheetRestore.kt` (actual)

### API and observable behavior

| | `OverlayState<S>` | `DialogState<T>` | Same? |
|---|---|---|---|
| active sheet property | `sheet: S?` | `active: T?` | no — different name |
| show | `show(sheet)` (also closes the overflow menu) | `show(dialog)` | yes, once overflow is gone |
| dismiss | `dismissSheet()` | `dismiss()` | no — different name |
| overflow menu | `isOverflowOpen`, `toggleOverflow()`, `dismissOverflow()` | — | extra |
| dismiss everything | `dismissAll()` | — | extra |
| snackbar host | `snackbarHostState: SnackbarHostState` (eagerly created, **not** saved) | — | extra |
| remember function | `rememberOverlayState<S>()` = `rememberSaveable(saver = overlayStateSaver(S::class))` | `rememberDialogState<T>()` = `rememberSaveable(saver = dialogStateSaver(T::class))` | yes |
| saver | `overlayStateSaver` | `dialogStateSaver` | yes — same body, different type |

The two savers are **behaviorally identical**: both save the binary class name of the
active sheet (or `null`), and both restore by constructing a fresh holder and calling
`show(resolved)`. They differ only in the holder type they build and the property
name they read.

### Save/restore semantics — identical on both sides

Both savers go through the same `SheetRestore` seam:

- `sheetClassName(sheet)` — the sheet's binary class name (`Outer$Inner`), the name
  `Class.forName` resolves.
- `sheetByClassName(className, expected)` — resolve the name; refuse it unless the
  class is an instance of the hierarchy the holder expects; then take the static field
  whose type is the class itself (a Kotlin `object`, `data object` included); else
  `null`.

Consequences, identical for both holders:

| Saved value | Restored as |
|---|---|
| a Kotlin `object` / `data object` | the same sheet |
| a payload-carrying `data class` | **no sheet** — the payload cannot be rebuilt from a name |
| a name this build cannot resolve | no sheet |
| a class from another sheet hierarchy | no sheet (refused by the hierarchy check) |
| no sheet open | no sheet |

Restore never throws, and it never shows a sheet of the wrong type. The holder knows
the type it expects because the remember function is `reified`.

The one behavioural difference between the two holders is not in the saver: it is
`OverlayState`'s overflow menu, which is not saved at all and does not exist on
`DialogState`.

### Why two holders exist

[`2026-10-03-mvi-refactor-residuals-mr-a`](2026-10-03-mvi-refactor-residuals-mr-a.md)
records that `DialogState` was deleted and all four call sites migrated to
`OverlayState` (`.active` → `.sheet`, `.dismiss()` → `.dismissSheet()`). That code
commit (`738aea5c08`) is **not** an ancestor of `main` — only the ADR text landed.
`DialogState.kt` was then moved into the `:shared-ui` module by the `:shared-ui` split
(`d12571d91e`) and moved back by the `:shared-ui` merge-back (`eb26442474`) — both
commits are pure renames of the file. The duplication is the residue
of a migration whose code was lost, not of two designs that were argued for.

## Idea

Three options, as the issue frames them:

1. **Consolidate** onto one holder.
2. **Retain both**, with an explicit responsibility boundary written down.
3. **Merge into a new third holder** with a new name (`SheetState`, `Overlay`), so
   neither existing name has to win.

## Decision

**Option 1 — consolidate onto `OverlayState`. One holder, one saver, one test suite.**

`DialogState` is removed by an atomic migration of every consumer (scope below).
The consolidated holder keeps only the responsibility it actually has — *which sheet
is open* — and the overflow-menu and snackbar-host members are **removed**, because no
production call site uses them.

Proposed target API:

```kotlin
@Stable
class OverlayState<S : Any> {
    val sheet: S?
    fun show(sheet: S)
    fun dismissSheet()
}

@Composable
inline fun <reified S : Any> rememberOverlayState(): OverlayState<S>
```

The save/restore contract stays exactly as it is today (name-based, payload-free,
never throws) — see
[`2026-11-28-a-sheet-is-restored-by-the-name-of-its-class`](2026-11-28-a-sheet-is-restored-by-the-name-of-its-class.md).
This decision does **not** change what is restored; it changes how many holders there
are. The payload question is deliberately left open: this record fixes the *scopes*
(consolidation and payload restoration are two changes, below), not the serialization
contract, which is designed when the payload work starts.

Option 3 was rejected: a third name would touch all nine `OverlayState` call sites and
every type reference for no behavioural gain, and would leave the same duplication one
rename away from being written again.

## Rationale

### 1. One concept, two implementations

The audit found no responsibility that `DialogState` holds and `OverlayState` does
not. The two are the same holder with different names for the same three members
(`sheet`/`active`, `show`, `dismissSheet`/`dismiss`) plus two extras that nothing
uses. Their savers are the same function twice. Keeping both means every future change
to restore semantics has to be made in two places, and one of them will be forgotten —
which is exactly what happened to `738aea5c08`.

### 2. The overflow menu is not part of this abstraction

The overflow API (`toggleOverflow`, `isOverflowOpen`, `dismissOverflow`) has **zero
production call sites**. The only production touch of the overflow machinery is
`popup.dismissAll()` at `ProjectDetailBody.kt:319,322`, where `popup` is an
`OverlayState<QuickAddSheet>` used as a plain sheet holder and `dismissAll()` is
exactly `dismissSheet()`.

Every real overflow menu in the app uses a local flag instead:
`ArchiveScreen.kt:196`, `AgendaContent.kt:466`, `SavedAgendaCard.kt:102`,
`SavedSearchesRow.kt:224`, `TaskCard.kt:173`, `TaskDetailTopBar.kt:158`,
`ProjectDetailTopBar.kt:83`, `ViewModeDropdown.kt:78`,
`AiProviderSettingsScreen.kt:114,219`, `NotesListScreen.kt:366`,
`EditorToolbar.kt:421`.

An overflow menu is not an overlay sheet; it is a transient popup that should close
when the user taps elsewhere and should not survive leaving the screen. The holder's
cross-coordination ("opening the overflow closes the sheet") encodes a policy that no
screen actually wants.

### 3. The snackbar host is not part of this abstraction either

`OverlayState.snackbarHostState` has **zero production call sites**. Fifteen
composables create their own `remember { SnackbarHostState() }`
(`AgendaScreen.kt:87`, `SavedAgendaListScreen.kt:76`, `NotesListScreen.kt:127`,
`TaskDetailContent.kt:93`, `BackupScreen.kt:134`, `ProjectDetailContent.kt:63`,
`SearchScreen.kt:107` and `:141`, `TaskCreateScreen.kt:79`, `TagsScreen.kt:71`,
`SettingsScreen.kt:109`, `CalendarScreen.kt:46`, `ProposalsScreen.kt:56`,
`AttachmentAnnotationPanel.kt:67`, `NotificationHost.kt:89` — the last two are a
panel and a host component, not screens). `TaskDetailEditor.kt:178` reads
`context.snackbarHostState` — the host created by `TaskDetailContent.kt:93`, not the
holder's.

The holder's own copy is worse than unused: it is created eagerly for every overlay
holder in the app, it is not saved, and no screen owns it — so a screen that *did* adopt
it would get a snackbar host that does not survive a rotation, while the neighbouring
one does. Removing the member removes that trap. **No screen's snackbar behaviour
changes**: each keeps the host it already creates.

### 4. The payload asymmetry is real and is not fixed by merging

The holders are equally restorable; their *consumers* are not equally restorable.
Every `DialogState` consumer uses a payload-free hierarchy (`ActiveDialog` = 3
`data object`s, `TaskEditorSheet` = 17 `data object`s), so those sheets survive a
rotation today. Several `OverlayState` consumers carry payloads
(`BackupDialog.Push`, `BackupDialog.CloudRestore`, `TagDialog.Rename`,
`SearchDialog.Rename`, `SavedAgendaDialog.Copy`, `SavedAgendaDialog.Delete`,
`ActiveSheet.PickParent`, `NoteEditorSheet.InternalPicker`) and therefore **do not**
survive one: the name-based saver cannot rebuild a payload.

Merging the holders does not change that, and the decision does not pretend otherwise.
Restoring payloads is a separate requirement with a separate design (a saver that can
encode a payload, not just a name); it is owned by
[#2263](https://github.com/gazon1/sing/issues/2263) and is listed there.

The payloads are not alike, and that is what the separate design has to answer.
`BackupDialog.Push(val backupId: BackupId)` and `SavedAgendaDialog.Copy(val viewId: SavedAgendaViewId)`
carry an identifier; `SavedAgendaDialog.Delete(val viewId: SavedAgendaViewId, val viewName: String?)`
carries an identifier and a name; `SearchDialog.Rename(val pair: Pair<SavedSearchId, String>)` carries an
id and a string; `ActiveSheet.PickParent(val current: ProjectId?)` carries one nullable id;
`NoteEditorSheet.InternalPicker(val query: String = "")` carries a string that has a default;
`BackupDialog.CloudRestore(val remote: RemoteBackup)` carries a small, self-contained listing of a
bucket object (`ref`, `name`, `updatedAtEpochMillis`, `sizeBytes`); and
`TagDialog.Rename(val tag: Tag)` carries a whole domain model — `Tag` is an id, a name, a colour,
timestamps, a group, an owner and the sync fields `serverVersion` and `hlc`
(`core-domain/.../feature/tags/Ids.kt`). A restoration design therefore has
to answer per type: write a small self-contained value into the saved state, or save an id and read
the object back from the repository. Writing a whole domain model into saved instance state is not
among the answers.

### 5. Call-site inventory — every consumer and what it actually uses

Verified in `shared/src/commonMain` against `7ea0d09319`.

| Consumer | Holder | Sheet hierarchy | Payload? | Restorable today | Overflow | Snackbar |
|---|---|---|---|---|---|---|
| `SavedAgendaListScreen.kt:79` | Overlay | `SavedAgendaDialog` (Copy, Delete) | yes | no | — | — |
| `BackupScreen.kt:135` | Overlay | `BackupDialog` (Push, CloudRestore, Authorize) | 2 of 3 | Authorize only | — | — |
| `NoteEditorScreen.kt:298` | Overlay | `NoteEditorSheet` (External, InternalPicker, AiAction) | InternalPicker | External, AiAction | — | — |
| `NotePreviewScreen.kt:115` | Overlay | `NotePreviewSheet` (2 objects) | no | yes | — | — |
| `ProjectDetailContent.kt:62` | Overlay | `ActiveSheet` (11 members; `PickParent` carries) | PickParent | 10 of 11 | — | — |
| `ProjectDetailBody.kt:286` | Overlay | `QuickAddSheet.Picker` | no | yes | `dismissAll()` only | — |
| `ProjectEditorScreen.kt:131` | Overlay | `EditorSheet` (2 objects) | no | yes | — | — |
| `SearchScreen.kt:143` | Overlay | `SearchDialog` (Filter, Save, Rename) | Rename | 2 of 3 | — | — |
| `TagsScreen.kt:74` | Overlay | `TagDialog` (Add, Rename) | Rename | Add only | — | — |
| `SavedAgendaScreen.kt:111` | Dialog | `ActiveDialog` (3 objects) | no | yes | — | — |
| `TaskCreateScreen.kt:90` | Dialog | `TaskEditorSheet` (17 objects) | no | yes | — | — |
| `TaskDetailContent.kt:104` | Dialog | `TaskEditorSheet` | no | yes | — | — |
| `TaskEditorContent.kt:974,1010,1047` | Dialog | `TaskEditorSheet` | no | n/a — `@Preview` only | — | — |

Type-level references that are not call sites:
`SearchScreen.kt:407`, `ProjectDetailContent.kt:271,327`,
`SavedAgendaListScreen.kt:159` and `core/ui/detail/PickerSheetHost.kt:21,26` take an
`OverlayState<S>`; `TaskDetailContent.kt:220`, `TaskEditorContent.kt:210,661,754,842`,
`TaskDetailEditor.kt:193` and `SavedAgendaScreen.kt:181` take a `DialogState<T>`.
(`PickerSheetHost` itself has no production call site.)

**Outside `commonMain`** — six desktopApp test files mount `TaskEditorContent` and so
pass `sheets = rememberDialogState<TaskEditorSheet>()`: `TaskEditorSlotsOrderTest.kt:131`,
`TaskEditorProjectRowTest.kt:36,62`, `TaskEditorBannerSlotTest.kt:58`,
`TaskDetailFontScaleTest.kt:386`, `TaskDetailTitleAndCompletionTest.kt:615`,
`TaskEditorContentFlushTest.kt:142` (that one calls `rememberDialogState()` with the
type inferred). They are not production call sites, but they are consumers of the
holder, and the migration moves them too.

### 6. The reported counts

PR #3374 reported `rememberOverlayState` in **11 files** and `rememberDialogState` in
**6 files** "including their definitions". The file counts are right; the call-site
reading behind them is not:

- `rememberOverlayState`: **9 production call sites in 9 files**. With the definition
  (`OverlayState.kt:113`) and the `@see` cross-reference (`DialogState.kt:70`) that
  is 11 hits in 11 files — so "11 files" counts the definition and the cross-reference
  as files.
- `rememberDialogState`: **6 call sites in 4 files** — 3 runtime
  (`SavedAgendaScreen.kt:111`, `TaskCreateScreen.kt:90`, `TaskDetailContent.kt:104`)
  and 3 inside `@Preview` blocks in `TaskEditorContent.kt`. With the definition
  (`DialogState.kt:73`) and the `@see` (`OverlayState.kt:110`) that is 6 files.

Both counts are about `shared/src/commonMain`. The six desktopApp test files listed
above are consumers too: they are not part of the `commonMain` inventory the issue
asks for, but they are part of the migration scope.

(`docs/architecture/state-restoration.md` carries a `10`/`18` row for the two
remember functions; it is explicitly a snapshot of an older tree (`2c2b602408`) and
does not describe the current tree. It is left alone rather than half-updated — every
other row in that table belongs to the same snapshot.)

### 7. Why the migration is atomic

`shared` is an internal module of this app: there is no published API and no external
consumer of `core/ui/components`. A deprecation shim (a `typealias`, or keeping
`DialogState` as a thin wrapper) would keep two names alive for one holder — the thing
this decision removes — and would leave the next reader unsure which one to use. The
migration is therefore one change that touches every consumer at once, with no
compatibility window to maintain.

## Migration scope and compatibility strategy

One change, in one commit. **Nineteen files** — the two core files, the production
consumers, the six desktopApp test consumers, the four test files, and the skill file
that teaches the old API.

**Core**

1. `core/ui/components/OverlayState.kt` — delete `isOverflowOpen`, `toggleOverflow()`,
   `dismissOverflow()`, `dismissAll()`, `snackbarHostState`; keep `sheet`,
   `show`, `dismissSheet`, `rememberOverlayState`, `overlayStateSaver`. Fix the
   class KDoc: its example calls `overlay.dismiss()` — a method the class never had —
   and `overlay.toggleOverflow()`, which goes with the overflow member.
2. `core/ui/components/DialogState.kt` — **deleted**, together with the `@see`
   cross-reference it carries to `rememberOverlayState` and the one `OverlayState.kt`
   carries back.

**Production consumers (3 runtime files + 1 preview file)**

3. `feature/agenda/presentation/screen/SavedAgendaScreen.kt` — `rememberDialogState` →
   `rememberOverlayState`; `.active` → `.sheet`; `.dismiss()` → `.dismissSheet()`; the
   `DialogState<ActiveDialog>` type reference at `:181` and the import at `:29`.
4. `feature/tasks/presentation/screen/TaskCreateScreen.kt` — same three renames.
5. `feature/tasks/presentation/screen/TaskDetailContent.kt` — same three renames, and
   the `TaskDetailContext.sheets` parameter type at `:220` —
   `DialogState<TaskEditorSheet>` → `OverlayState<TaskEditorSheet>`.
6. `feature/tasks/presentation/components/detail/TaskEditorContent.kt` — the same
   three renames in the three `@Preview` blocks, plus the `DialogState` type
   references at `:210,661,754,842`.
7. `feature/tasks/presentation/screen/TaskDetailEditor.kt:193` — the parameter type
   `DialogState<TaskEditorSheet>` → `OverlayState<TaskEditorSheet>`.

**One behavioural rename**

8. `feature/projects/presentation/screen/ProjectDetailBody.kt:319,322` —
   `popup.dismissAll()` → `popup.dismissSheet()` (same behaviour: the overflow was
   never open).

**Desktop test consumers (6 files)**

9. `desktopApp/src/jvmTest/.../detail/TaskEditorSlotsOrderTest.kt:131`,
   `TaskEditorProjectRowTest.kt:36,62`, `TaskEditorBannerSlotTest.kt:58`,
   `TaskDetailFontScaleTest.kt:386`, `TaskDetailTitleAndCompletionTest.kt:615`,
   `TaskEditorContentFlushTest.kt:142` — each mounts `TaskEditorContent` and passes
   `sheets = rememberDialogState<TaskEditorSheet>()`; they switch to
   `rememberOverlayState` and follow the type of `TaskEditorContent.sheets`
   (`TaskEditorContent.kt:210`).

**Tests**

10. `shared/src/commonTest/.../OverlayStateTest.kt` — remove the six
    overflow/snackbar-only tests (the only caller of `s.toggleOverflow()` is among
    them), strip the `assertFalse(s.isOverflowOpen)` assertions from the three that
    remain (one of them is named after the overflow), and port the two
    cases only `DialogStateTest` covered (switching, and payload retention through
    `show`). Left as it stands, the file would not compile.
11. `shared/src/jvmTest/.../DialogStateTest.kt` — **deleted**.
12. `desktopApp/src/jvmTest/.../DialogStateRestorationTest.kt` — **deleted**, after
    its *other hierarchy → no sheet* case is ported (below).
13. `desktopApp/src/jvmTest/.../OverlayStateRestorationTest.kt` — gains the ported
    *other hierarchy → no sheet* case; loses the *overflow menu stays closed* case
    with the overflow member.

**Documentation**

14. `.agents/skills/singularity-todo-sheet-extraction/SKILL.md:43` — "Pattern A"
    teaches `rememberDialogState<ActiveSheet>()` and `sheets.active`; it becomes
    `rememberOverlayState<ActiveSheet>()` and `sheets.sheet`.

Compatibility: **atomic**. `shared` has no external consumers, so no deprecation
window and no shim is needed; source compatibility is preserved inside the app by
migrating every consumer in the same change — production, previews and tests alike.
The only public-surface change is `core/ui/components`, which nothing outside the
app imports.

### Two scopes, deliberately not one

The work ahead splits into two changes with two different reasons to exist, two
different risk profiles and two different owners. They are deliberately **not** one
change:

| | Scope A — holder consolidation | Scope B — payload restoration |
|---|---|---|
| What | delete `DialogState`, drop the unused members, rename at the consumers (the 19 files above) | make a payload-carrying sheet survive a rotation |
| Why | one concept, two implementations — the duplication is the residue of a lost migration | the name-based saver cannot rebuild a payload |
| Risk | mechanical: every consumer moves at once, no behaviour changes | a design: it decides what a payload *is* in the saved state |
| Owner | this record | [#2263](https://github.com/gazon1/sing/issues/2263) |
| Needs the other | nothing | not Scope A — but the consolidated holder is the natural place for it |

Scope A is safe to implement on its own and changes no behaviour: it removes a
duplicate, the unused overflow API and the unused snackbar host. Scope B changes what is written into saved
instance state, so it is a different change with its own design, its own tests and
its own review; folding it into Scope A would make a mechanical rename carry the
risk of a serialization contract nobody has designed yet.

Both scopes shipped together in one pull request (#3390), at the requester's
instruction to deliver the whole change as one commit. What the separation above
protects was kept anyway: Scope A has this record, Scope B has its own
([2026-12-06](2026-12-06-overlay-payload-saved-state-contract.md)), and each scope
was reviewed on its own head, with the defects of the earlier rounds fixed and
re-reviewed before the next round began.

That is an explicit override of the boundary
[#3383](https://github.com/gazon1/sing/issues/3383) sets — *no payload-restoration
implementation in this change* — and it is a decision, not an accident. The pull
request is the unit that is reviewed and merged, and the two scopes keep what the
separation above protects: their own records, their own files (`OverlayCodec.kt` and
the per-hierarchy codecs are Scope B's alone), their own tests and their own risk
profile, so either half can be read and reviewed on its own.

What the override does not give is a commit-level rollback. The implementation commit
carries both halves, because the change was asked for as one commit, so reverting one
half is a revert of the code rather than of a commit. The override is recorded on
[#3383](https://github.com/gazon1/sing/issues/3383) itself, where the boundary is
written.
Scope B needs no new dependency: `rememberSaveable` and `Saver` are already here,
and so is kotlinx.serialization — `shared` depends on `libs.kotlinx.serialization.json`
(`shared/build.gradle.kts:218`) and `@Serializable` is used across `commonMain`. What
Scope B must **not** invent: a reflection-based serializer of its own, a serialization
format of its own, or a new state-keeper abstraction
(see [`2026-11-28-the-app-does-not-need-a-state-keeper-abstraction`](2026-11-28-the-app-does-not-need-a-state-keeper-abstraction.md)).

What Scope B still has to decide, per payload type: whether the saved state carries a
serialized value or an id, and what it restores to. An API such as
`rememberOverlayState(serializer: KSerializer<S>)` is a candidate for the first kind,
not a decision — the payload types have to be checked first, and `TagDialog.Rename`'s
`Tag` is not a value that should be written into saved state as it is.

## Tests required before and during the migration

Already in place (they are what makes the audit possible, and they stay — minus the
cases the removed members take with them):

- `OverlayStateTest` (`fast`) — show, dismiss, and the overflow coordination (the
  overflow cases go with the overflow member).
- `DialogStateTest` (`fast`) — the same holder under the other name: show, dismiss,
  switching, payload retention.
- `OverlayStateRestorationTest` (`slow`, desktop) — the sheet returns, an undecodable
  name yields no sheet, and the overflow menu stays closed.
- `DialogStateRestorationTest` (`slow`, desktop) — the sheet returns, an undecodable
  name yields no sheet, and **a sheet of another hierarchy yields no sheet**.

The two restoration suites are not the same set: the *other hierarchy* case exists
only in `DialogStateRestorationTest`, and the *overflow stays closed* case only in
`OverlayStateRestorationTest`. The migration therefore **ports** the hierarchy case
into `OverlayStateRestorationTest` and **drops** the overflow case; it does not
delete a file and call the coverage unchanged.

During the migration:

1. **No coverage is lost.** Every case in `DialogStateTest` and
   `DialogStateRestorationTest` must exist in the `OverlayState` suites before the
   files are deleted — including the *other hierarchy → no sheet* case, which today
   exists only in `DialogStateRestorationTest`. `DialogStateTest`'s "show replaces
   previous dialog" is the *overlay switching* case the issue asks for, and
   `OverlayStateTest` does not have it today — it is ported, not dropped.
   `OverlayStateTest` also loses its overflow assertions, so its three surviving
   tests are edited, not only the six that are removed.
2. **Restoration** stays covered by one suite: sheet returns / undecodable name → no
   sheet / other hierarchy → no sheet, plus the dismissal case the fast suite owns.
3. **Dismissal** is covered by the fast suite (`dismissSheet` clears the sheet).
4. **Payload behaviour** is asserted at the holder level (`show` keeps the payload in
   memory — it is only *restore* that cannot rebuild it) and documented as
   not-restorable in the holder's KDoc.
5. **Mounted-screen restoration** (rotation with an open sheet, on a real screen) is
   [#2264](https://github.com/gazon1/sing/issues/2264)'s job and is **not** duplicated
   here. The migration changes the type the test mounts, not the requirement: write it
   against the consolidated holder. If that test is to assert a payload coming back,
   it waits for Scope B — see the relationship section.

## Relationship to the existing restoration work

- [#2263](https://github.com/gazon1/sing/issues/2263) — *"Give DialogState the same
  rotation survival as OverlayState, or remove it"*. This audit answers the first
  branch: `DialogState` **already has** the same survival — the savers are the same
  function. So the branch that remains is *remove it*, which is what this decision
  takes, and #2263 stays open as the implementation vehicle for the removal **and** for
  the payload-carrying restoration requirement it lists — the removal is Scope A
  above, the payload requirement is Scope B. Its body is stale (it still
  describes `DialogState` as a plain `remember`); the removal PR should correct it
  rather than leave two contradictory statements of the same holder's behaviour.
- [#2264](https://github.com/gazon1/sing/issues/2264) — the mounted-screen restoration
  test. Untouched by this decision, but **its dependency on #2263 has to be
  stated**: a mounted-screen test that asserts a *payload-carrying* sheet comes back
  *with its payload* depends on Scope B, and cannot be written before Scope B
  lands. A test that asserts only that a payload-free sheet comes back may land
  right after Scope A. The sequence is therefore **Scope A → Scope B → #2264**, with
  the test written against the consolidated holder either way.
- [#1452](https://github.com/gazon1/sing/issues/1452) — the earlier process-death
  decision for `OverlayState`. The name-based saver stands; this decision does not
  reopen it.
- [`2026-11-28-a-sheet-is-restored-by-the-name-of-its-class`](2026-11-28-a-sheet-is-restored-by-the-name-of-its-class.md) —
  unchanged. This decision keeps the contract and removes the duplicate.
- [`2026-11-28-the-app-does-not-need-a-state-keeper-abstraction`](2026-11-28-the-app-does-not-need-a-state-keeper-abstraction.md) —
  unchanged. One holder is not a keeper abstraction.
- [`2026-10-03-mvi-refactor-residuals-mr-a`](2026-10-03-mvi-refactor-residuals-mr-a.md) —
  records a migration whose code was lost. Repeating it, this time on a branch that
  reaches `main`, is the point.

## Consequences

- The app has one overlay holder, one saver, one restoration suite. The two holders
  can no longer drift, and the lost migration of `738aea5c08` is not repeated.
- Removing the overflow and snackbar members changes no production behaviour: zero
  call sites use them. Every screen keeps the overflow flag and the
  `SnackbarHostState` it already owns.
- Sheets that carry a payload still do not survive a rotation. That gap is unchanged
  by this decision and stays owned by #2263.
- A holder that owns an overflow menu or a snackbar host would be a *different*
  abstraction, with its own consumers. It does not exist today and is not created by
  this decision.
- Until the migration lands, the tree still has two holders. The decision is recorded;
  the migration follows in one atomic change.
- The work ahead is **two changes, not one**: the holder consolidation (Scope A —
  implementable now, mechanical, no behaviour change) and the payload restoration
  (Scope B — owned by #2263, a design in its own right). The first does not wait for
  the second, and the second is not smuggled into the first.
- The final serialization contract will be recorded in its own decision record when
  Scope B is designed — per payload type, whether the saved state carries a value or
  an id, and what it restores to. This record deliberately does not fix it: the
  payload types have to be checked first, and an API such as
  `rememberOverlayState(serializer)` is a candidate, not a decision.
- #2264's mounted-screen test inherits that dependency: asserting a payload comes
  back waits for Scope B; asserting a payload-free sheet does not.

## Links

- [#3377](https://github.com/gazon1/sing/issues/3377) — this audit.
- [#2263](https://github.com/gazon1/sing/issues/2263) — DialogState rotation survival
  or removal in favour of OverlayState.
- [#2264](https://github.com/gazon1/sing/issues/2264) — mounted-screen restoration
  test for an open sheet.
- [#1452](https://github.com/gazon1/sing/issues/1452) — the earlier OverlayState
  process-death decision.
- [PR #3374](https://github.com/gazon1/sing/pull/3374) — the audit that found the pair.
- [`2026-11-28-a-sheet-is-restored-by-the-name-of-its-class`](2026-11-28-a-sheet-is-restored-by-the-name-of-its-class.md)
- [`2026-11-28-the-app-does-not-need-a-state-keeper-abstraction`](2026-11-28-the-app-does-not-need-a-state-keeper-abstraction.md)
- [`2026-10-03-mvi-refactor-residuals-mr-a`](2026-10-03-mvi-refactor-residuals-mr-a.md)
- [`2026-11-29-the-task-detail-screen-is-a-composition-root`](2026-11-29-the-task-detail-screen-is-a-composition-root.md)
