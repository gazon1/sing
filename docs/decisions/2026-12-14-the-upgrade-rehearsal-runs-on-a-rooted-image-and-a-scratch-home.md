---
title: The upgrade rehearsal runs on a rooted image and a scratch home
date: 2026-12-14
status: accepted
---

## Context

The in-place upgrade rehearsal (#3488) has to do two things that are awkward on
purpose:

- **Plant a known profile into an installed release build.** The rows have to be
  in the app's *own* database, in the app's *own* data directory, because that is
  the thing the update has to preserve.
- **Not touch the only copy of personal data.** The desktop rehearsal runs on the
  operator's own machine, and the operator has an account in this app.

The rehearsal installs the *published* artifacts — v0.2.2 and v0.2.3-rc.7 — so
that the thing being tested is the thing a person would install. A published
release build is not debuggable: `run-as` cannot reach its private directory, and
its own database is not writable by anything but the app.

Three ways around that were tried or considered:

| Approach | Why it was not used |
|---|---|
| Seed the profile through the app's debug seed activity | The activity is in the *debug* build. The rehearsal is about the published artifact, and the debug build is not the artifact under test. |
| Seed through the app's own UI | Possible, but it is hours of typing per field and it produces a profile nobody can reproduce byte for byte. The fixture exists so that the rehearsal and the tests describe the same database. |
| Use a Google Play system image | The Play images are not rootable, so nothing outside the app can write into the app's data directory at all. The AOSP image is rootable and therefore the only one that can host the rehearsal. |

On the desktop side the data directory is `~/.singularity-todo/`, and the
rehearsal must not read or write the operator's own account.

## Idea

1. **Root the AOSP emulator and plant the fixture with the device's own
   `sqlite3`.** The AVD `Api34Aosp` runs rooted; `adb shell sqlite3` writes the
   fixture into the app's database as `root`, which the app's own permissions do
   not allow and the app does not know about.
2. **Point the desktop app at a scratch home.** The jpackage launcher reads
   `java-options` from its own `.cfg`, so `-Duser.home=<scratch>` moves the whole
   data directory — `singularity-todo.db`, `attachments/`, `backups/`, `logs/` --
   out of the operator's home and into a directory that is thrown away afterwards.
3. **Let the in-repo tests do the reproducible part.** The JVM tier and the device
   tier both carry the same fixture file through the real migration chain, and
   they need no root and no scratch home: they write through the app's own
   package.

## Decision

**Option 1 and option 2 — the rehearsal plants through root on a rooted AOSP
image, and the desktop rehearsal runs against a scratch home.**

The rehearsal installs the published APKs with `adb install -r` (the new one over
the old one — the same operation a person performs), plants the fixture rows
through the device's `sqlite3` as the app's own local owner, and reads the result
back through the app's own repositories and its own screens.

The desktop rehearsal runs the published program with `-Duser.home` pointing at a
scratch directory, so the operator's `~/.singularity-todo` is never opened.

The rehearsal script lives outside the repository — it is an operator's tool, not
a test — and what it observes is recorded in
`docs/how-to/in-place-upgrade-rehearsal.md`.

## Rationale

The point of the rehearsal is the *artifact*, so the artifact decides the method.
A published release build cannot be written into from outside; that is a property
of the release build, not a limitation to work around with a different build.
Root on an AOSP image is the only way to reach the app's private storage while
still running exactly what was published.

The scratch home is the same argument from the other side. The desktop app reads
its data directory from `user.home`, and the operator's home is where their own
account is. A rehearsal that opens it is a rehearsal that can destroy the thing
the runbook exists to protect — so the data directory is moved, not copied, and
the copy that is moved is the one the rehearsal writes into.

Root also buys a second thing: the fixture can be planted as the app's *own*
local owner. The app's owner id is a per-install UUID, and rows planted under any
other owner are rows the app does not show. The rehearsal reads the id out of the
app's own settings file and plants under it.

## Consequences

- The rehearsal needs a **rooted AOSP** AVD. A Play image cannot host it, and
  an AVD that cannot be rooted cannot plant anything. `Api34Aosp` is the one that
  works.
- The **instrumented tier and the rehearsal cannot share an emulator state**.
  `:androidApp:connectedDebugAndroidTest` uninstalls the app under test before it
  installs its own, so a rehearsal that has just installed the published APK is
  gone the moment the instrumented suite runs — the app and its data with it.
  The rehearsal is re-run after the device tier, or the device tier is re-run
  after the rehearsal; the order is not negotiable.
- The **desktop rehearsal never touches `~/.singularity-todo`**. A run of the
  rehearsal against the operator's real home would be the data-loss event this
  whole piece of work exists to prevent.
- The fixture's owner placeholder is rewritten per platform: the Android app's
  local owner is `local:<uuid>`, the desktop app's is the literal `anonymous`.
  The fixture file itself keeps the placeholder, and the rewriting is the
  rehearsal's job — the same one file, two answers to the same question is the
  rule the fixtures follow.
- The repeatable part of the claim does **not** need root: the JVM and device
  tests plant the same fixture through the app's own package, and they are what
  keeps the claim true after the next release.

## Links

- #3488 — the issue this rehearsal answers.
- `docs/how-to/in-place-upgrade-rehearsal.md` — the record of the
  rehearsal: the version pair, the checksums, the observations.
- `docs/how-to/backup-recovery-runbook.md` — the procedure a person follows.
- `core-database/fixtures/released-v54.sql` — the fixture both tiers read.
