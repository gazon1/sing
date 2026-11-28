---
title: "A sheet is restored by the name of its class"
date: 2026-11-28
status: accepted
tags: [saved-state, state, rotation, ui]
issue: 3294
---

## Context

Issue #3294 asked for the editor sheets to survive a configuration change. The task
detail and the task create screen open their sheets through
`rememberDialogState<TaskEditorSheet>()`, and that holder was a plain `remember`:
a rotation closed the sheet under the user's finger, while the two sheet flags on
the same screen (`showAiSheet`, `showTimeEntrySheet`) are `rememberSaveable` and
did survive.

The gap has one owner. 28 call sites use the two shared holders —
`rememberDialogState` (10) and `rememberOverlayState` (18) — and the previous ADR
(`2026-11-28-the-app-does-not-need-a-state-keeper-abstraction.md`) decided that
the fix belongs in the holders, not in the call sites: one saver there closes the
gap once instead of 28 times.

What the fix had to encode was the sheet itself. The sheets a screen opens are
sealed hierarchies — `TaskEditorSheet` is a sealed interface of sixteen `data
object`s — so the name of a sheet's class names the sheet. Not every sheet is
like that: some carry a payload (`SavedAgendaDialog.Copy(viewId)`,
`SearchDialog.Rename(tag)`), and a name alone cannot rebuild those.

## Idea

1. **Save the sheet by the name of its class.** The holder's active sheet is
   saved as the binary name of its class and read back when the composition is
   rebuilt.
2. **Make the restore total.** A name this build cannot decode — a sheet with a
   payload, a class that no longer exists — restores as "no sheet" instead of
   throwing, the way `navKeySaver` does it (`feature/nav/Nav3SavedState.kt`).
3. **Ask the call sites for a codec.** Give `rememberDialogState` a parameter
   that names the sheets, so the decode never has to guess.

## Decision

**Idea 1 with idea 2. The holders save the sheet by its class name, and the
restore falls back to "no sheet".**

`DialogState` and `OverlayState` keep their active sheet in a
`rememberSaveable`, encoded as the binary name of the sheet's class. The decode
resolves that name to the class and reads the static field of the class's own
type — the field a Kotlin `object` holds itself in. Anything the decode cannot
resolve comes back as no sheet: the holder shows nothing rather than a sheet
with a payload nobody can reconstruct, and it never throws.

Idea 3 was rejected. A codec parameter would move the decision to 28 call sites
— the thing the previous ADR ruled out — and it would make the holder's contract
depend on every sheet type in the app.

**The decode checks the hierarchy.** A name is not enough: it names a class, and
a class can belong to another sheet hierarchy — the class the sheet had before
the hierarchy changed, or a class of a different holder entirely. The holder
knows the type it expects at runtime, because `rememberDialogState` and
`rememberOverlayState` are `reified`: `T::class` is the token the decode
compares the resolved class with. A class that is not an instance of it is
dropped like a name that resolves to nothing — the sheet closes, and nothing
throws.

The token is not a codec, and it costs the call sites nothing: it comes from
the type argument every call site already writes. The alternative — a `KClass`
parameter — was rejected for the reason idea 3 was: it would ask 28 call sites
for something they already say. The `reified` holder is the same pattern the
navigation stack uses for the same reason
(`2026-09-16-nav3-type-asymmetry-adr.md`).

## Rationale

- **The class name is the sheet's identity.** A sealed hierarchy of `data
  object`s has exactly one instance per subclass, so the class names the sheet
  uniquely, and the name survives a rebuild. The sheet types are already sealed
  interfaces; the holder does not have to change them, and no sheet has to grow
  a serializable form.
- **A payload-carrying sheet cannot be restored, and pretending otherwise would
  be worse.** `SavedAgendaDialog.Copy(viewId)` is a `data class`: a name names
  the class but not the argument. Restoring it would show a sheet about a
  different item, so the decode refuses it and the sheet closes — the same thing
  that happened before the fix, and the safe direction. The in-progress state
  inside a sheet (the recurrence rule being built, the time entry fields) is a
  plain `remember` and stays one: the issue keeps it out of scope, and it needs
  a decision per sheet.
- **The decode is total on purpose.** A build that renames or drops a sheet
  class must not crash the screen that shows it. The fallback is "no sheet",
  which is the state the user would have been in anyway, and it mirrors
  `navKeySaver`, where a route this build does not know falls back to the
  default instead of throwing. "Total" includes a name that points at a class
  of another sheet hierarchy: the class exists, the cast cannot catch it — `T`
  is erased — so the hierarchy is checked against the type the holder expects,
  and the name is refused like any other name this build cannot decode.
- **The field is found by its type, not by its name.** R8 renames fields, and
  this app already has a release build that broke on exactly that: the
  `BuildConfig` read reflects on a field that R8 removed
  (`androidApp/proguard-rules.pro`). A Kotlin object's own static field is
  found by the type it holds, which no shrinker changes. The *class* name is
  whatever the build calls the class at runtime, so the name saved and the name
  resolved always agree within a build; across an app update they may not, and
  the decode falls back to "no sheet".
- **No new dependency.** The decode uses `java.lang.reflect`, which the JVM and
  Android both have. `kotlin-reflect` would have been the shorter way to ask a
  sealed hierarchy for its subclasses, but it is not a declared dependency of
  `:shared`, and its answer comes from the Kotlin metadata — which a minified
  release build is free to strip.

### The decode was checked against an obfuscated build

A minified **debug** build proves nothing about renaming. AGP runs R8 on a
debuggable variant with a global `-dontobfuscate` and `-dontoptimize` (the flag
is in the build's own `configanalyzer` output), so a debug APK that shrinks to
half its size still carries every original class name. The check has to run on
the release variant, which renames everything: there
`TaskEditorSheet$Date` becomes `izc`, and the object's own static field
`INSTANCE` becomes `a`.

The decode survives that, and it survives it for the reason it was built the way
it was: the field is found by its **type** (`Lizc;` still declares a static field
of type `Lizc;`), and the class name that is saved is the name the build gives
the class **at runtime**, so the name written and the name resolved agree inside
one build. A sheet opened in the task editor was still open after the activity
was recreated by a rotation — `WindowManager: finishDrawing of relaunch` in the
log, twice — on the obfuscated build, with the release R8 configuration
(`proguard-android-optimize.txt` + `androidApp/proguard-rules.pro`).

**No ProGuard keep rule is needed for this**, and none was added. Two things
were checked rather than assumed:

- **R8 removes what nothing opens.** `TaskEditorSheet.Time`, `.StartTime` and
  `.TimeEntry` are never passed to `show()` — only the host's `when` mentions
  them — so R8 drops all three from the release build. A saved name pointing at
  one of them resolves to nothing, and the sheet comes back closed: the
  documented fallback, not a crash. No screen can open those three sheets
  today, so nothing observable changes.
- **Across an app update the names move.** The obfuscated name of a class is a
  function of the whole program, so a new release can rename the sheet class the
  saved name points at. The decode then finds nothing and the sheet comes back
  closed. That is the same "not guaranteed across an app upgrade" the KDoc
  states, not a new failure mode.

## Consequences

- **The editor sheets survive a rotation.** The reproducer
  (`desktopApp/src/jvmTest/.../DialogStateRestorationTest.kt`) asserts that the
  open sheet comes back, and that a sheet the build cannot decode comes back as
  no sheet. `OverlayStateRestorationTest.kt` does the same for
  `rememberOverlayState`, which has its own saver: the object sheet comes back,
  a payload-carrying sheet comes back as no sheet, and the overflow menu stays
  closed.
- **The decode was verified against an obfuscated release build**, not only
  against a JVM test — see "The decode was checked against an obfuscated build"
  above. No ProGuard rule was needed and none was added.
- **The state survives process death on Android too**, because the saved value
  is a name in the saved instance state. On the desktop nothing changes: the
  window's registry is in-memory and the app drives no save-and-restore cycle,
  so a desktop restart still restores nothing (that boundary is a property of
  the platform, and the previous ADR documents it).
- **A sheet that carries a payload closes on a rotation.** It closed before the
  fix as well, so nothing regresses; restoring it properly needs a codec per
  sheet, and no screen asks for it yet.
- **The overflow menu of `OverlayState` is not restored.** A menu that was open
  when the screen went away is not a menu the user came back to; the sheet is.
- **The holder's contract is now "a sealed hierarchy of objects".** A holder
  whose sheet type is not an object restores no sheet — the fallback, not a
  crash.
- **The two holders are `inline` and `reified` now.** That is what gives the
  decode the type it checks the hierarchy against, and it is what keeps the 28
  call sites unchanged: they still write `rememberDialogState<TaskEditorSheet>()`
  and nothing else. The pattern is the one the navigation stack already uses
  (`2026-09-16-nav3-type-asymmetry-adr.md`).
- **A sheet of another hierarchy is refused, not restored.** The reproducer
  asserts it: a saved name that points at a class of another sheet hierarchy
  comes back as no sheet. Before the check, that name produced a singleton of
  the wrong type, and the screen that used it threw a `ClassCastException`.

## Links

- Issue: https://github.com/gazon1/sing/issues/3294
- Decision: `docs/decisions/2026-11-28-the-app-does-not-need-a-state-keeper-abstraction.md`
- Inventory: `docs/architecture/state-restoration.md`
- Total restore, by example: `feature/nav/Nav3SavedState.kt` (`navKeySaver`)
- Reproducer: `desktopApp/src/jvmTest/kotlin/com/singularity/todo/core/ui/components/DialogStateRestorationTest.kt`
- Second reproducer: `desktopApp/src/jvmTest/kotlin/com/singularity/todo/core/ui/components/OverlayStateRestorationTest.kt`
- R8 and reflective reads: `androidApp/proguard-rules.pro`
