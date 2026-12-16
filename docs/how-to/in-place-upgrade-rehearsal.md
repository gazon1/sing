# In-place upgrade rehearsal — the record

> **Evidence, not a procedure.** This file records one rehearsal of one version
> pair: what was installed, what was planted, what was observed. The procedure a
> person follows before an update is in
> [`docs/how-to/backup-recovery-runbook.md`](backup-recovery-runbook.md);
> the repeatable guards are the tests named at the bottom of this file.

The question this rehearsal answers is the one a fresh-install test cannot:
does installing a newer build **over** an existing installation keep the data
that was already there? A fresh install proves the app starts; it says nothing
about a changed database path, a changed package identity, a changed
application-data directory, a broken Room migration chain, a moved attachments
directory, or a startup path that wipes an unreadable database and starts over.

The pair rehearsed is the one the readiness audit named: **v0.2.2** (the last
published stable release) → **v0.2.3-rc.7** (the last published prerelease).
The prerelease is the *new* side of the pair because it is the newest published
artifact — it is **not** the recommendation for a personal installation. See
[`docs/how-to/backup-recovery-runbook.md`](backup-recovery-runbook.md)
for which build to install.

## The artifacts

Both releases are the published GitHub Releases, not locally built copies. The
checksums are the ones the release itself published (`SHA256SUMS.txt`), and they
were verified against the downloaded bytes before anything was installed.

| Artifact | Release | SHA-256 |
|---|---|---|
| `singularity-0.2.2-android.apk` | v0.2.2 | `c92052e97f6a7acd27f7619836836f6647108d8faaaafc1d7f4037f472f5388c` |
| `singularity-0.2.3-rc.7-android.apk` | v0.2.3-rc.7 | `ab593c0b3b3760e320fefcc45b445fac3bf8471d612bc9c7e1e2ed26e87ddfbb` |
| `singularity-0.2.2-linux-x64.rpm` | v0.2.2 | `a7505009d81e10fe4f136224d4237728d7c771413b143f2ea399190b4324f0e8` |
| `singularity-0.2.3-rc.7-linux-x64.rpm` | v0.2.3-rc.7 | `44d786acce7107f5de62a524ab244eb926abd4f20066204c6480b479fce8dbc6` |

Package and application identities, which are the things that must not change
across a compatible update:

| Platform | Identity | Data directory |
|---|---|---|
| Android | application id `com.singularity.todo`, signing identity the project's | `/data/data/com.singularity.todo/` (the app's private storage) |
| Desktop | package `singularity-todo` (jpackage `.rpm`) | `~/.singularity-todo/` — `singularity-todo.db`, `attachments/`, `backups/`, `logs/` |

## The environment

| | Android | Desktop |
|---|---|---|
| Host | AOSP image, AVD `Api34Aosp` | Fedora Linux 44 (Workstation Edition), x86_64, kernel 7.2.10-200.fc44 |
| Runtime | Android 14 (API 34), x86_64 | OpenJDK 25.0.4.1 (Red Hat) |
| Room schema written by the old build | 54 | 54 |
| Room schema after the update | 56 | 56 |

The Android rehearsal ran on a **rooted AOSP** image because the fixture rows
have to be planted into the app's private database, and only root can write
there. A Play Store image is not rootable, so it cannot host this rehearsal;
the repeatable in-repo test does not need root, because it writes through the
app's own package.

The desktop rehearsal ran with `-Duser.home` pointed at a scratch directory,
so the operator's own `~/.singularity-todo` was never read or written. A
rehearsal that runs against the only copy of personal data is not a rehearsal.

## What was planted

The rows are the ones in `core-database/fixtures/released-v54.sql` — the same
file the in-repo tests read, so the rehearsal and the tests describe the same
database. The fixture holds a representative profile: a project under a parent
project, a task with a priority, a start date, a due date and a pin, a subtask
under it, a finished task, a deferred task, a tag, a dependency between two
tasks, a note pointing at both the task and the project, a note inside a note,
a reminder, a checklist row, a saved search, an agenda view, a time entry, and
an attachment whose row names a file the app owns.

The attachment file is `attachments/receipt.pdf`, 13 bytes, SHA-256
`d4ab755674d71f3bc90ab4501734472e471b835610efbb5934ddf128d48e9374`.

One thing is platform-specific and had to be rewritten per platform: the owner
id. The fixture carries the placeholder `u1`; the Android app's local owner is
`local:<uuid>` (kept in the app's own settings file), and the desktop app's local
owner is the literal `anonymous`. The planting scripts rewrote the placeholder
to the owner the platform actually uses, so the rows belonged to the profile
the app was showing.

## Android — what was done and what was observed

1. `adb install singularity-0.2.2-android.apk` — the previous release.
   `versionCode` 2002, `versionName` 0.2.2.
2. The app was launched, the "Continue without an account" path was taken, and
   the app created its own database at
   `/data/data/com.singularity.todo/databases/todo.db` at Room schema **54**.
3. The fixture rows were planted into that database, and the attachment file was
   written to `/data/data/com.singularity.todo/files/attachments/receipt.pdf`.
4. The app was relaunched and the **UI** showed the planted profile: the
   Upcoming screen listed *Pay the rent* (Sun 20 Dec) and *Call the plumber*
   (Sat 19 Dec), under the project *Kitchen*.
5. `adb install -r singularity-0.2.3-rc.7-android.apk` — the update. Same
   application id, same signing identity, higher `versionCode` (2008):
   `Success`. **No uninstall, no clear-data, no reseed.**
6. The app was relaunched. The database was migrated from Room schema **54** to
   **56**, the identity hash became the head schema's hash
   (`bf16665af36f45fcabe79cd40edbdd7d`), all four task rows kept their priority,
   due date, pin and parent, `pragma_foreign_key_check` reported **0** violations,
   and the attachment file's SHA-256 was unchanged.
7. The UI showed the same profile again — *Pay the rent*, *Call the plumber*,
   *Kitchen*.

The settings survived with it, and the way they are proved is the rows: the app's
own settings store still carried the **same local owner id** after the update
(`local:6db691ea-…`, read out of `files/user_settings.preferences_pb`), and the
rows the app showed are the rows planted under that id. An owner id that had been
lost would have been replaced by a new one, and the account would have been empty.

The refusal case was exercised on the same device: with the `tasks` table
dropped from the planted database, the app showed a **visible error screen** —
"Error code: 1, message: no such table: tasks", with a *Retry* button. The
database kept `user_version = 56` and the rows that were still there. Nothing
was wiped and no empty account appeared.

## Desktop — what was done and what was observed

1. The v0.2.2 RPM was unpacked and run; it created `~/.singularity-todo/` in the
   scratch home and a database at Room schema **54**.
2. The fixture rows were planted into that database (owner `anonymous`), and the
   attachment file was written to `~/.singularity-todo/attachments/receipt.pdf`.
3. The **previous release read the data back through its own repositories** —
   the MCP `list_tasks` tool of the v0.2.2 binary returned the four tasks with
   their hierarchy, tags, priorities, dates, pin and blockers.
4. The program was replaced in place by the v0.2.3-rc.7 program tree — the same
   thing `dnf upgrade singularity-todo` does to the program files, and the thing
   it does **not** do to `~/.singularity-todo`. (The rehearsal host has no
   passwordless root, so the package was unpacked and the program tree
   replaced rather than installed by DNF.) The desktop app's settings live in
   the same data directory (`user_settings.preferences_pb`,
   `state.preferences_pb`), which is not part of the package at all.
5. The new release opened the same database: Room schema **54 → 56**, the
   identity hash became the head schema's hash
   (`bf16665af36f45fcabe79cd40edbdd7d` — the same hash the Android rehearsal
   landed on, because it is the same schema), every row count was unchanged, the
   four task rows were unchanged, `pragma_foreign_key_check` reported **0**
   violations, and the attachment file's SHA-256 was unchanged.

## The repeatable guards

The rehearsal above is a one-off; the guards below run in CI-shaped commands
and are what keeps the claim true after the next release.

| Guard | Where | What it proves |
|---|---|---|
| `PreviousReleaseUpgradeTest` | `shared/src/jvmTest/.../core/database/` | A database at the released schema (v54) reaches the head schema through the real chain, with the rows, the links, the hierarchy, the non-default values and the attachment bytes — a database the chain cannot carry is **refused**, not replaced — and a user setting written in the desktop settings file before the upgrade is still there after it. |
| `AndroidDatabaseUpgradeTest` | `androidApp/src/androidTest/.../core/database/` | The same claim on a device, against the same exported schema and the same fixture file, and the same claim about the theme the user chose. |
| `PopulatedUpgradeTest` | `shared/src/jvmTest/.../core/database/` | The oldest supported schema (v5) and the version before the `tasks` table is rebuilt still reach the head. |

The fixture is one file for both tiers:
`core-database/fixtures/released-v54.sql` is read from the repository by the JVM
tier and from the test APK's assets by the Android tier. Two copies of a fixture
are two answers to "what did the database hold", and only one of them gets
updated when the answer changes.

The settings guard reads the production file of each tier —
`filesDir/user_settings.preferences_pb` on Android,
`.singularity-todo/user_settings.preferences_pb` on the desktop — and the
production repository over it, so what it checks is the app's own behaviour.
On Android the read is made from a store that was **not** open before the
upgrade: the app under test keeps its own store open on that file, and a store
that was already open would answer from memory and hide a lost file. The bytes
are copied byte for byte into the test's own directory and read there.

Run them with:

```bash
./gw :shared:jvmTest -Ptest.tags=slow --tests 'com.singularity.todo.core.database.PreviousReleaseUpgradeTest'
ANDROID_SERIAL=emulator-5554 ./gw :androidApp:connectedDebugAndroidTest \
  -Pandroid.injected.device.serial=emulator-5554 \
  -Pandroid.testInstrumentationRunnerArguments.class=com.singularity.todo.core.database.AndroidDatabaseUpgradeTest
```

## What this rehearsal does not cover

- **It does not make the prerelease a recommendation.** v0.2.3-rc.7 is the
  newest published artifact, not the stable one. The stable recommendation is
  v0.2.2 until a stable release follows.
- **It does not cover sync.** Both platforms were running without a server
  account, so every row was local-only. Nothing here says anything about a
  server-side account being carried across an update.
- **It does not cover a *failed* migration of a well-formed database.** The
  refusal case used an incomplete database on purpose. A migration that fails
  on a well-formed v54 database is a different defect, and the runbook's
  archive is the way back from it.
- **It does not cover Windows.** The desktop packages ship `.msi` as well, and
  the `.msi` was not rehearsed.
- **It does not cover the Fedora DNF path end to end.** The program replacement
  was the same operation DNF performs; the DNF metadata, the GPG signature and
  the repository download were not part of this rehearsal. The release smoke
  covers those.

## Links

| Question | File |
|---|---|
| What a person does before and after an update | [`docs/how-to/backup-recovery-runbook.md`](backup-recovery-runbook.md) |
| Where the update comes from | [`docs/how-to/update-channels.md`](update-channels.md) |
| What is in an archive | [`docs/architecture/backup.md`](../architecture/backup.md) |
| The migration chain and the schema versions | `core-database/src/commonMain/kotlin/com/singularity/todo/core/database/AppDatabase.kt` |
| Why the rehearsal runs the way it does | ADR `2026-12-14-the-upgrade-rehearsal-runs-on-a-rooted-image-and-a-scratch-home.md` |
| Issue #3488 (this rehearsal) and #3489 (the runbook) | <https://github.com/gazon1/sing/issues/3488>, <https://github.com/gazon1/sing/issues/3489> |
