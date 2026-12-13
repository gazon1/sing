---
title: "The Settings host composes features through their entry points"
date: 2026-12-13
status: accepted
tags: [architecture, settings, composition, features]
issue: 3511
---

## Context

`feature/settings/SettingsScreen.kt` is the Settings destination: the tabs, the
settings preferences, the rail and the sheet that pick a tab. Twelve of its
tabs show content that belongs to another feature — the backup list, the tags
list, the tag groups, the calendar sync settings, the sync settings, the
account section — and the host reached into those features for it:

```kotlin
val tagsVm: TagsViewModel = koinViewModel()
TagsScreen(viewModel = tagsVm, onOpenTag = { ... })
```

The host resolved other features' ViewModels, imported their screens and their
intent types, and wired their file pickers. That reach is what the issue
("spike(settings): define ownership of the cross-feature Settings host")
names as the ambiguity: the placement — the destination lives in the settings
feature — is one defensible answer, but the *reach* is another question, and
the reach is what let the settings feature change another feature's behaviour
without that feature's tests running.

Two candidate answers were on the table:

- **A.** The Settings host is an application-shell concern. The shell owns the
  container; the settings feature owns its preferences and its tabs; every
  feature's section arrives through an explicit slot or a small public entry
  point.
- **B.** The Settings host stays in the settings feature, and every other
  feature publishes one public entry point that owns its own ViewModel and its
  own wiring. The host composes those entry points and names nothing else of
  the features it composes.

## Inventory

Every cross-feature import and every Koin lookup the host had, and what each one
is:

| Import / lookup | Feature | Classification | After |
|---|---|---|---|
| `CalendarSyncSettingsScreen` | calendarSync | public entry point — resolves its own ViewModel | unchanged |
| `SyncSettingsScreen` | sync | public entry point — resolves its own ViewModel | unchanged |
| `AccountSettingsScreen` | profile | public entry point — resolves its own ViewModel | unchanged |
| `AccountSettingsScreenPreviewContent` | profile | a preview shape, not an entry point | `AccountSettingsPreview` |
| `TagsScreen`, `TagsViewModel` | tags | implementation details | `TagsSettingsEntry` |
| `TagGroupsScreen`, `TagGroupsViewModel`, `TagGroupsIntent`, `TagGroupsUiState` | tags | implementation details | `TagGroupsSettingsEntry` |
| `BackupScreen`, `BackupViewModel`, `BackupIntent` | backup | implementation details | `BackupSettingsEntry` |
| `AppDestination`, `AgendaStartRoute`, `NavCallbacks` | nav | the application's routing vocabulary | unchanged |
| `koinViewModel<FileRevealer>`/`koinInject<FileRevealer>`, `OnboardingSettingsRepository`, `SharePort`, `rememberAppFilePicker`, `toFilePickerResult`, `FilePickPurpose` | core | core ports, not features | the file pickers and the share port moved with the backup tab |
| `koinViewModel<SettingsViewModel>` | settings | its own | unchanged |

## Idea

- **A.** Move the host to the shell (`feature/nav` / `shell`).
- **B.** Keep the host in the settings feature; make every cross-feature tab
  an entry point of the feature that owns it.
- **C.** Keep the host where it is and register the tabs dynamically, so a
  feature can add a settings tab without touching the settings feature.

## Decision

**B.** The Settings destination belongs to the settings feature, and the
features it shows arrive through their own public entry points.

The settings feature keeps what is settings: the tab taxonomy, the tab
selection and its save/restore, the rail and the sheet, the settings
preferences and their persistence keys, and the settings ViewModel. It keeps
none of the other features' internals: no other feature's ViewModel, no other
feature's state or intent type, no other feature's data layer.

Each feature that contributes a section publishes one entry point that owns the
section's ViewModel and the section's wiring:

- `feature/backup/BackupSettingsEntry.kt` — the backup ViewModel and the file
  pickers and the share port the backup tab needs;
- `feature/tags/TagsSettingsEntry.kt` — the tags ViewModel;
- `feature/tags/presentation/TagGroupsSettingsEntry.kt` — the tag groups
  ViewModel;
- `feature/profile/presentation/AccountSettingsPreview.kt` — the account
  section as it draws without a Koin graph;
- `feature/calendarSync`, `feature/sync` and `feature/profile` already had
  entry points of this shape (`CalendarSyncSettingsScreen`,
  `SyncSettingsScreen`, `AccountSettingsScreen`), and were left as they are.
- `feature/settings/SettingsScreen.kt` publishes `SettingsPreview` — the settings
  screen as it draws without a Koin graph — so the screen that composes the
  sections can be rendered where no graph exists.

The host may still name the application's routing vocabulary
(`AppDestination`, `AgendaStartRoute`, `NavCallbacks`): a destination's
navigation is the shell's shared language, not another feature's internals.

## Rationale

- **The Settings destination is a product screen, not a frame.** The shell
  composes destinations; it does not know what tabs a destination has. Moving
  the host to the shell would move the tab taxonomy and the settings
  preferences' owner with it, and the shell would have to know every feature
  that has a settings section — the coupling the issue asks to remove, in a
  different direction.
- **A registry is the wrong answer to a fixed list.** C is the shape that
  makes sense when features come and go at runtime. This list is fixed and
  written in one place; a registry would add a lookup, a discovery mechanism
  and a lifetime question (who owns the ViewModel of a tab that nobody is
  showing?) in exchange for nothing.
- **The reach was the actual defect, not the placement.** A feature's tab is
  a section of *that* feature's settings; the feature that owns the section
  owns its screen, its state and the file pickers around it. When the host
  resolved `TagsViewModel` itself, the tags feature's screen could not be
  changed without the settings feature's compile, and the settings feature
  could reach into the tags feature's state without the tags feature's tests
  running. The entry point makes the boundary the one the tests can see.
- **The lifecycle did not have to change to fix the ownership.** A ViewModel
  resolved by `koinViewModel()` belongs to the composition it is resolved in,
  not to the file that asks for it. Moving the resolution into the feature's
  entry point keeps the same owner — the Settings destination's entry — so the
  ViewModel is still released when the destination leaves the back stack.
- **The previews had to keep working without Koin.** A preview cannot resolve
  a ViewModel, so the sections that need one are substituted through
  `previewOverrides`. The substitutions now come from the owning features
  (a published preview shape), so a preview of a section cannot drift from the
  section it stands for.

## Consequences

- `feature/settings/SettingsScreen.kt` imports no other feature's ViewModel,
  state type or intent type. A gate holds that line:
  `SettingsHostTakesNoFeatureInternalsTest`.
- The gate is read with Konsist — the tool the project already uses for its
  architecture rules. The scope finds the production files and hands out their
  import directives; the rule is a comparison of the qualified names those
  directives carry. There is no parser of this project's own behind it: the
  earlier version of this gate read the source text itself, and the rules it
  could express (a regex over import lines, over comments, over fully qualified
  references, over aliases, over wildcards) were rules about *text*, not about
  dependencies.
- The rule is one: the settings feature may name the backup, tags and profile
  features only through their published entry points, and through the preview
  shapes those features publish. Everything else of those features — their
  ViewModels, their state, event and intent types, their screens, their data
  and domain packages — is their own business. The list of names is exact: a
  rename or a new section trips the gate and forces the change to be made
  deliberately, in the same commit that makes it.
- The entry points and the preview shapes are two lists, not one. A preview
  shape is a way to DRAW a section; an entry point is a way to compose one.
  Keeping them apart says which is which, and it keeps the preview from
  becoming the production path by accident.
- An allowance is not an obligation. The host may compose the sections it
  needs, and the gate does not ask for the ones it does not: a rule that
  required every allowed name to be imported would forbid a feature from
  dropping a section it no longer offers.
- The rule lives in `SettingsDependencyPolicy`, apart from the test that reads
  the production sources through it, and the gate proves the rule twice over:
  the controls run it over synthetic imports (a rule that has never been seen
  to fire is a rule that has stopped working, and a rule that refuses
  everything is as useless as one that accepts everything), and the production
  check runs the same rule over the real settings sources.
- Konsist reads *import directives*. A fully qualified use of a forbidden type —
  `com.singularity.todo.feature.tags.TagsViewModel()` written out at the call
  site — is not an import directive, so it walks past this gate. That hole is
  the compiler's to close, not a test's: the durable answer is a Gradle module
  boundary with the internals marked `internal`, so the fully qualified call
  does not compile. Until such a boundary exists, the gate holds the line
  where the dependency is actually written down — in the import list.
- The whole settings screen renders without a Koin graph, and the desktop test
  drives it the way a person does: it lists its sections, the user picks one,
  the picked section draws. The screen is the thing that regresses — a section
  that reaches for a ViewModel again, a tab the `when` no longer covers, an
  override that stops being applied — and a screen that is only painted is not
  a screen that is used. The assertions are the user's: the name on the rail
  and the content the section draws. The number of nodes that carry a word, and
  where the tree puts them, are the implementation's business.
- The preview draws the account and tag-group sections from the shapes their
  features publish. The tags and backup features publish no preview shape, so
  the preview names those sections instead of drawing them, and the desktop
  test claims nothing about them: the backup screen is the backup feature's
  business, and its own tests are where that is proved. A test that counted a
  placeholder as a feature's UI would prove a word on a screen.
- The tags, tag groups and backup sections are reached through one public
  entry point each. A change to how the backup tab is wired is a change in the
  backup feature, and it is tested there.
- The settings feature still imports a few *domain* types of other features
  (`TaskId`, `NoteId`, `TaskPriority`, the saved agenda views port) because its
  own preferences are expressed in them. Those are shared vocabulary, not
  another feature's internals; the gate does not reach for them, and this
  decision does not claim they are free.
- The tab taxonomy, the tab selection, the navigation, the shell header
  override and the settings persistence are unchanged. Nothing about the
  person using the app moves; what moves is which file reaches for the tags
  ViewModel.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/settings/SettingsScreen.kt`
  — the host
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/backup/BackupSettingsEntry.kt`
  — the backup section's entry point
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tags/TagsSettingsEntry.kt`
  — the tags section's entry point
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tags/presentation/TagGroupsSettingsEntry.kt`
  — the tag groups' entry point
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/profile/presentation/AccountSettingsPreview.kt`
  — the account section's preview shape
- `shared/src/jvmTest/kotlin/com/singularity/todo/arch/SettingsDependencyPolicy.kt`
  — the rule: what the settings feature may name in the features it composes
- `shared/src/jvmTest/kotlin/com/singularity/todo/arch/SettingsHostTakesNoFeatureInternalsTest.kt`
  — the gate
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/feature/settings/SettingsPreviewWithoutKoinTest.kt`
  — the screen rendered with no Koin graph
- gazon1/sing#3511
