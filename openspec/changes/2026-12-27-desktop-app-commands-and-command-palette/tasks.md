# Tasks — Desktop app commands and the command palette

Status: **accepted**

## Stage 1 — the model

- [x] `shared/core/commands/CommandId.kt` — the stable identity
- [x] `shared/core/commands/CommandShortcut.kt` — the shortcut as a token, with its
      modifiers and the name a person reads
- [x] `shared/core/commands/AppCommand.kt` — id, title, keywords, shortcut
- [x] `shared/core/commands/CommandAction.kt` — availability as a question, the
      action, and whether the command navigates
- [x] `shared/core/commands/CommandScope.kt` — the holder, the local, the
      publishing composable
- [x] `shared/core/commands/CommandDispatcher.kt` — the one execution path
- [x] `shared/core/commands/CommandSearch.kt` — the ranking rules
- [x] `shared/commonTest/core/commands/CommandSearchTest.kt`
- [x] `shared/commonTest/core/commands/CommandDispatcherTest.kt`

## Stage 2 — the publishers

- [x] `shared/feature/tasks/presentation/commands/TaskCommands.kt` — the seven task
      commands, each delegating to the coordinator intents or the editor sheets
- [x] The title and the description say that they own the keyboard while they
      hold the focus
- [x] The rich-text editor surface says the same
- [x] `task.title.edit` — the keyboard's way of the tap that turns the title
      into a field; the request is a counter the title row watches, because the
      command runs outside the row's composition

## Stage 3 — the Desktop adapters

- [x] `shared/jvmMain/shell/commands/DesktopCommandKeys.kt` — the key tokens and
      the key event that is a shortcut
- [x] `shared/jvmMain/shell/commands/DesktopGlobalCommands.kt` — the app four
      commands
- [x] `shared/jvmMain/shell/commands/CommandPalette.kt` — the overlay
- [x] `shared/jvmMain/shell/DesktopShellNav3.kt` — the scope, the dispatcher, the
      palette, the focus registry and the shortcut handling
- [x] `shared/jvmMain/shell/DesktopShortcutDispatch.kt` — the seam the window
      reads the key through, and the shell answers through
- [x] `desktopApp/main.kt` — the window's preview handler asks the seam; the
      quit chord is resolved by the keymap

## Stage 4 — the focus lifecycle

- [x] `shared/commonMain/core/ui/focus/KeyboardOwner.kt` — who owns the keyboard
- [x] `shared/commonMain/core/ui/focus/FocusRestore.kt` — the registry the palette
      gives the focus back through
- [x] `shared/commonMain/core/ui/focus/FocusOverlay.kt` — whether an overlay is
      borrowing the focus, so a field the overlay blurred stays a field
- [x] The palette asks for the focus of its search field once, not on every
      recomposition
- [x] The hand-back is made before the palette leaves the composition, and the
      fallback is the shell's own menu button
- [x] The palette's own shortcut is the one that does not stand down while a
      field owns the keyboard

## Stage 5 — the strings and the tags

- [x] `composeResources/values/strings.xml` and `values-ru/strings.xml` — the
      command titles, in both bundles
- [x] `core/ui/TestTags.kt` — the palette tags, and the row tag that names a
      command rather than a position
- [x] `Maestro/TAGS.md` — regenerated

## Stage 6 — the tests

- [x] `desktopApp/jvmTest/shell/commands/CommandPaletteTest.kt` — the palette
      opens, filters, navigates, runs, closes and gives the focus back
- [x] `desktopApp/jvmTest/shell/commands/CommandPaletteFocusTest.kt` — the focus
      goes back to the control the palette was opened from, the fallback is the
      shell's own control, and a navigating command leaves the focus alone
- [x] The task commands are absent with no task on screen
- [x] A shortcut stands down while a field owns the keyboard
- [x] The shortcut and the palette reach the same screen
- [x] `desktopApp/jvmTest/test/helpers/DesktopWindowShortcuts.kt` — the harness
      is the window in a test: it holds the seam and asks it before the tree
- [x] `desktopApp/jvmTest/shell/commands/TaskTitleEditCommandTest.kt` — the
      shortcut opens the title, and the palette opens it and keeps the caret

## Stage 7 — the documents

- [x] `docs/decisions/2026-12-27-the-command-model-is-one-thing-with-many-adapters.md`
- [x] `docs/architecture/desktop-commands.md` — the shortcut table and the
      conflict audit

## Stage 8 — the keymap runtime and the typed model

- [x] `shared/jvmMain/shell/commands/DesktopKeymap.kt` — the scopes of the app,
      the configuration that is published, and the resolved action that goes to
      the dispatcher
- [x] `shared/jvmMain/shell/commands/DesktopKeymapBindings.kt` — the one table of
      the chords, read by the menu, the palette and the resolver
- [x] `shared/core/commands/CommandKey.kt` — the typed identity, the payload-less
      command and the typed handler
- [x] `shared/core/commands/CommandEntry.kt` — the projection the palette consumes
- [x] `shared/jvmMain/shell/commands/CommandPalette.kt` — the palette draws the
      projection and runs the command it names
- [x] `CommandShortcut`, `DesktopCommandKeys` and the app's own matcher are gone
- [x] `shared/jvmTest/shell/commands/DesktopKeymapTest.kt` — the adapter and the
      integration
- [x] `shared/commonTest/core/commands/CommandEntryTest.kt` — the projection
- [x] `docs/decisions/2026-12-28-the-keyboard-belongs-to-the-keymap-runtime.md`
- [x] `docs/architecture/desktop-commands.md` — the scopes, the typed model and the
      projection

## Stage 9 — the corrections

- [x] The scheduling commands read the date when the command runs: the payload
      of a scheduling command is the day the command means, and the date is
      resolved at the moment the command runs, so a screen that stays open
      across the local midnight writes the day the command ran on
- [x] The commands that open the date and the priority sheet take the focus
      for themselves: a sheet is a surface of its own, and it owns the focus
      while it is up
- [x] `desktopApp/jvmTest/shell/commands/TaskScheduleCommandTest.kt` — the day
      a scheduling command writes is the day it runs on, across the local
      midnight
- [x] `desktopApp/jvmTest/shell/commands/CommandPaletteModalSheetTest.kt` — a
      sheet opened from the palette keeps the focus, and a palette dismissed
      without a command still gives the focus back
