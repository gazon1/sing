# Personal recovery runbook

This runbook is for one person: the person whose account lives in this app and who
wants it to survive a new phone, a reinstall, a failed migration or a lost disk.

It is deliberately a *procedure*, not a reference. The reference — what the archive
holds, table by table — is
[`docs/architecture/backup.md`](../architecture/backup.md).

## Which build to install

The recommendation is the last **stable** release. A prerelease is newer, not
better: it is a rehearsal, and the runbook below is the thing that makes a
rehearsal survivable.

| | Android | Fedora Desktop |
|---|---|---|
| Artifact | `singularity-<version>-android.apk` from the GitHub Release | the signed RPM from the project's DNF repository (`singularity-todo`) |
| Application id / package | `com.singularity.todo` | `singularity-todo` |
| Supported runtime | Android 8.0 (API 26) and newer | Fedora, x86_64 — the package carries its own Java runtime, so no JDK has to be installed |
| Data directory | the app's private storage (`/data/data/com.singularity.todo/`) | `~/.singularity-todo/` |

The current stable release is **v0.2.2**. Its artifacts and their SHA-256:

| File | SHA-256 |
|---|---|
| `singularity-0.2.2-android.apk` | `c92052e97f6a7acd27f7619836836f6647108d8faaaafc1d7f4037f472f5388c` |
| `singularity-0.2.2-linux-x64.rpm` | `a7505009d81e10fe4f136224d4237728d7c771413b143f2ea399190b4324f0e8` |

Every release publishes its own `SHA256SUMS.txt` next to the assets, and the
release page shows the digest of every file. If you downloaded a file by hand,
compare its checksum with that one before installing it.

`v0.2.3-rc.7` is also published — it is the newest artifact, and it is a
prerelease. It is **not** the recommendation, and it is not the stable channel:
Obtainium ignores prereleases by default, and a prerelease is a rehearsal of the
next release rather than a release. Install the stable one, unless you are
deliberately testing what comes next.

## Installing the app

### Android

The supported install path is [Obtainium](https://github.com/ImranR98/Obtainium),
which installs the APK from the project's GitHub Releases and keeps it updated:

1. Install Obtainium from its verified release.
2. Add the source `https://github.com/gazon1/sing`.
3. Select the `singularity-<version>-android.apk` asset.
4. Let Android show its package-install confirmation.

If you would rather install the APK by hand, open the downloaded `.apk` file in
the phone's file manager and confirm the installation — Android asks for
permission to install from unknown sources the first time. The result is the
same application id, and the next release replaces it in place.

### Fedora Desktop

The supported install path is the project's signed DNF repository:

```bash
sudo curl --fail --silent --show-error \
  --proto '=https' --proto-redir '=https' --location --max-redirs 0 \
  --output /etc/yum.repos.d/singularity-todo.repo \
  https://raw.githubusercontent.com/gazon1/sing/gh-pages/rpm/singularity-todo.repo
sudo dnf install singularity-todo
```

DNF verifies the package's signature and the repository metadata's signature
before it installs anything. The `.deb` on the release page is there for other
distributions; Fedora gets the RPM from the repository.

## What the archive is

One **ZIP file**. Inside it:

| Entry | What it is |
|---|---|
| `manifest.json` | The header: container version, app version, creation time, payload schema version, per-entity counts, SHA-256 checksum of the payload. |
| `payload.pb` | The content: the rows of your account, in Protobuf. Every new archive carries it here. |
| `payload.json` | The content of an archive written before the rollout: JSON then, Protobuf during the rollout. Such archives are still restored — the manifest says which encoding the bytes are in. |
| `attachments/` | The bytes of your attachments, one file each. |

Four version numbers travel in that file, and they mean different things:

- **Container version (currently 2)** — the ZIP layout: which entries exist and how
  they are named. Version 1 is the layout with the content in `payload.json`,
  version 2 is the layout with it in `payload.pb`.
- **Payload schema version (currently 9)** — the *shape of the content*: which
  fields a task record carries, how an enum is spelled, whether the payload can say
  a row was removed.
- **Payload wire version (currently 1)** — the shape of the Protobuf encoding
  itself. It moves when the schema file changes, and it is not the version of the
  rows: an archive of rows in a newer shape is refused, and so is an archive whose
  bytes are written in a newer wire shape.
- **App version** — which build wrote the archive. It is written down for the
  person reading the file and takes no part in reading it.

None of them is the **Room schema version**. The Room version describes the
app's own tables on disk — 58 in the current source tree, and on disk right now:
the published v0.2.2 wrote 54 and v0.2.3-rc.7 writes 56. The payload version
describes the archive file. They move independently: an app can add a table
without changing the archive format, and a new field in an archive can be added
without a database migration. Do not compare them, and do not read one as the
other.

None of these numbers is the version of the application either. An app can be
released twice without the archive format changing at all, and the archive format
can change without a new release of the app — that is what the wire version is
for.

The archive carries **your account's content** — tasks, notes, projects, tags,
reminders, saved views, attachments and chat history, among others. It does **not**
carry pending AI suggestions or staged calendar imports. Settings are a separate
export ("Export settings"), not part of the archive. The exact per-table list is in
[`docs/architecture/backup.md`](../architecture/backup.md) — read that before you
assume a table travelled.

## Before you rely on a backup

Run this checklist once, **before** any bulk migration or a big upgrade. The point
is to find out that your backup does not work while there is still time to fix it.

- [ ] Create a backup through the app (Settings → *Backup* tab → *Create backup*);
      the app asks the platform where to save it, so choose a folder you control.
      The file is named `singularity_backup_<timestamp>.zip`.
- [ ] Copy the file **off the device** (cable, cloud drive, SD card). A file that only
      exists in the app's own storage is not a backup.
- [ ] Verify the copy: the file opens as a ZIP, it contains `manifest.json`,
      `payload.pb` (or `payload.json` in an archive made before the rollout) and
      `attachments/`, and the payload checksum in the manifest
      matches the payload (the restore refuses a mismatch, so a successful restore
      is itself the proof).
- [ ] Restore it into a **separate profile** or a **test install** and compare:
      task count, note count, project and tag counts, and the attachment files.
      The manifest carries the counts the archive was made with — compare against them.
- [ ] Only then start the migration or the upgrade.

## The recovery drill, end to end

1. **Create** the backup in the app; pick a destination you control — the app asks
   the platform where to write the file, so the choice is yours.
2. **Copy** it off the device.
3. **Verify** it: open the ZIP, check the three entries, check the checksum.
4. **Restore** it into a separate profile, or into a second install of the app next
   to your real one, so a bad restore cannot damage the data you still have.
5. **Compare** the entity counts and the attachments against the manifest's counts
   and against what you remember having.
6. **Only then** upgrade the real install, or move to the new device.

## Keep doing it

A backup you never test is a hypothesis, not a backup. Do the drill on a schedule —
monthly is a reasonable floor for an account you care about — and keep the last few
archives, not just the last one. A monthly drill costs ten minutes; a recovery costs
the account.

## Which profile am I using, and what is local-only

The app holds several **profiles** — one set of tasks, notes, projects and tags
each. The profile switcher (*Profiles*, in the app's menu and in Settings on both
platforms) shows which one is active, and everything you see belongs to the
profile that is selected at that moment. A restore into a disposable profile
therefore cannot touch your real one: pick a profile that is not yours, and the data lands
somewhere else.

Not everything is synced, and the difference matters:

- **Local-only data** is everything the app creates while it runs **without a
  server account**. It lives in this installation's own database, on this
  device, and nothing sends it anywhere. If the device is lost, that data is
  lost with it unless you made an archive.
- **Synced data** is what the app replicates to the server you connect it to.
  Sync moves the account between devices you control; it is a second copy, not
  an archive, and it is only as good as the server and the account behind it.

Which one you have is visible on the login screen: an install that has not been
given a server asks "Connect your server" on every start, and the path that
keeps it local is *Continue without an account*. If you are unsure which profile
holds your real tasks, look before you restore anything.

## Sync is not a backup

Sync replicates your account to the project's Supabase backend, and it only carries
what sync carries. It is not an archive: it has no file you own, and it is not the
thing to restore from when you move a device. Keep using it, and keep making
archives anyway.

## When a restore refuses the archive

A restore that refuses an archive **changes nothing**: not a task, not a note, not
an attachment file. The refusal happens before the first row is written, so the
account you already have is exactly as it was. That is worth knowing before you
read the reasons below: a refusal is not a half-done restore, it is a refusal.

The app names the reason. Here is what each one means and what you can do:

| What the app says | What happened | What to do |
|---|---|---|
| "That archive's format is newer than this app" | the container version of the file is newer than this build reads | install a newer build of the app, or restore on a device that has one |
| "That archive does not hold the contents its manifest promises" | the archive does not carry the entry its own manifest says carries the payload | the copy is damaged — copy the file again from the source |
| "That archive holds its contents under more than one name" | the archive carries the payload twice, under two names | the copy is damaged or was edited — copy it again |
| "That archive's format and its contents do not go together" | the container version and the encoding of the payload are not a pair this build reads | the file is not a backup this app wrote; do not force it |
| "That archive's data is newer than this app" | the shape of the rows is newer than this build reads | same: a newer build, or an older archive |
| "That archive is too old for this app to restore" | the archive is older than the oldest shape this build still reads | use the build that wrote it, or an archive made by a newer build |
| "That archive's data format is newer than this app" | the payload's own wire version is newer than this build reads | a newer build; the archive itself is fine |
| "That archive says it is written in a format this app does not read" | the manifest names an encoding nobody knows | the file was not written by this app; do not force it |
| "That archive's contents do not match its manifest" | the bytes do not hash to what the manifest says | the copy is damaged — copy the file again from the source |
| "That archive's manifest does not match what it carries" | the manifest's counts disagree with the rows inside | the copy is damaged or was edited — copy it again |
| "That archive's contents are damaged" | the rows could not be read | the copy is damaged — copy it again from the source |
| "That file is not a Singularity backup" | the archive was written by another app | check that you picked the right file |
| "This backup could not be made because the account's data does not hold together" | the export refused: a link in the account points at a row that is not there | the export was refused and the previous archive is still there; fix the account (a task with a tag that was deleted, for example) and export again |
| "That archive carries data that belongs to another profile" | the archive holds a chat row that another profile already owns | restore into the profile the archive was made from |

Two of these are worth distinguishing, because they look alike from the outside:
the **archive format** version is about the container (the ZIP layout), the
**row schema** version is about what a task record looks like, and the **wire
version** is about how those records are written in the Protobuf encoding. The
app says which one it is; the reference is in
[`docs/architecture/backup.md`](../architecture/backup.md).

## Restoring from an archive written before the Protobuf rollout

Archives written before the rollout are JSON, and they still restore: the app
reads them, restores them, and **writes the next archive in Protobuf**. Nothing
has to be converted by hand, and nothing has to be thrown away.

The procedure is the ordinary one:

1. Copy the old archive off the device, as usual.
2. Restore it into a **separate profile** first, and compare the counts in the
   manifest with what you see.
3. Restore it into the real profile when the test restore looks right.
4. Make a **new** archive with the current build. That one is written in
   Protobuf, and it is the one to keep from now on.

An old archive and a new archive are not interchangeable: a build that only knows
JSON cannot read a new archive, and a new build reads both. So the archive you
make after the restore is the one that travels with the next device.

## What Android's own backup does *not* do

Android's Auto Backup and device-to-device transfer are configured in
`androidApp/src/main/res/xml/backup_rules.xml` and `data_extraction_rules.xml`. They
include shared preferences (minus the encrypted session store), the attachment files
and the two settings stores (`user_settings.preferences_pb` and
`calendar_sync.preferences_pb` — the DataStore files sit at the root of the app's
private files directory). They **do not include the Room database** — the `database`
domain is not in the rules at all.

The rules list what is included, and a listed include turns the platform's
"back up everything" default off. Two stores are left out on purpose: the
settings-format marker (`state.preferences_pb`), which the app re-derives on the
restored device, and the active-profile id (`profile_state.preferences_pb`), which
names a profile that lives in the database that is *not* restored.

So the OS-level backup moves your attachments and your settings, and it leaves your
tasks, notes and projects behind. The app's own export is the only thing that carries
the data. This is why the app's archive is the thing to copy off the device.

## Updating the app in place

The sequence below is the one to follow. Every step of it is a thing you can do
from the app and the package manager — no shell, no database, no developer
tools.

1. **Make an archive and copy it off the device** (the drill above). Do this
   *before* the update, not after: after the update, the data may already be in
   a new shape.
2. **Update the app in place.** Never uninstall it — see below.
3. **Launch the app and look at it.** The profile you were using should still be
   there, with its tasks, projects, notes and attachments.
4. **Keep the previous artifact** until step 3 has passed for you. An installer
   that is kept around costs one file; a lost account costs the account.

### Android

- The application id is `com.singularity.todo`, and the signing identity is the
  project's. An update is an update only when the id **and** the signing identity
  match; a differently signed build installs as a second app instead of replacing
  the first one, and the two do not share data.
- `versionCode` must increase with every release. Android refuses an install whose
  `versionCode` is not higher than the one already on the device.
- Do **not** uninstall to force an update. Uninstalling deletes the app's private
  storage — including the Room database and the attachments — and Android's backup
  rules do not carry the database, so the data is simply gone. Uninstall is not an
  update strategy; it is a data-loss strategy.
- Do **not** clear the app's storage, and do not use *Restore defaults* in the
  system settings. Both remove the database the app updates in place.

The manual steps: download the newer APK, open it on the phone, and confirm the
install. Android replaces the app and keeps its data, because the application
id and the signing identity are the same. With Obtainium, the update is the
download and the confirmation — the same thing, without the manual step.

### Desktop

- Desktop is packaged with jpackage (`.deb`, `.rpm`, `.msi`) under the package name
  `singularity-todo`.
- The data lives under `~/.singularity-todo/` — `singularity-todo.db`, `attachments/`,
  `backups/`, `logs/`. Upgrading the package replaces the program; it does not
  touch that directory, and it must not.
- Before a desktop upgrade that carries a database migration, take an archive and do
  the restore drill. If the migration goes wrong, the archive is the way back.

The manual step is one command:

```bash
sudo dnf upgrade singularity-todo
```

It replaces the program files and leaves `~/.singularity-todo/` alone. Close the
app first — an update over a running app is not an update, it is a race.

## Known limitations

Honest list of what is *not* covered, so that nothing here is read as a promise:

- **The stable recommendation is v0.2.2.** The newer published artifact is a
  prerelease, and prereleases are not the supported channel: Obtainium ignores
  them by default and the DNF repository serves them as ordinary versions with
  a `~` in the version number.
- **There is no in-app updater.** The update is a download and a confirmation
  on Android, and a `dnf upgrade` on Fedora. Nothing in the app checks for a new
  version and nothing in the app installs one; the blocked-version screen links
  to the release page instead.
- **A sync account is not verified end to end for personal use.** The
  cross-device path depends on a Supabase project you run yourself; the
  in-place upgrade rehearsal was done without a server account, so every row in
  it was local-only.
- **Android's own backup does not carry the database** — see the section above.
  The app's own archive is the only thing that carries tasks, notes and
  projects.
- **A restore is only as good as the archive it came from.** The importer
  refuses a broken archive rather than restoring half of it, and an export that
  cannot be read end to end fails instead of publishing a file that looks fine.
- **Windows was not rehearsed.** The desktop packages ship an `.msi` as well;
  the `.rpm` is the rehearsed path.
- **A failed migration on a well-formed database is not covered by the
  rehearsal.** The refusal case was an incomplete database on purpose. If an
  update does break a well-formed database, the archive from step 1 is the way
  back.

## Before a bulk migration

Bulk migrations are the case where a backup earns its keep. Before starting one:

- [ ] Create an archive and complete the whole drill above (create → copy off-device
      → verify → restore into a test install → compare counts and attachments).
- [ ] Keep that archive somewhere the migration cannot reach. A backup inside the
      filesystem being migrated is not a backup.
- [ ] Note the counts you expect, so that "the restore worked" is a comparison and
      not a feeling.
- [ ] Only after the test install restores cleanly should the real migration run.

## Where the details live

| Question | File |
|---|---|
| What is in the archive, table by table | [`docs/architecture/backup.md`](../architecture/backup.md) |
| How the archive format versions | `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupFormat.kt` |
| Android backup rules | `androidApp/src/main/res/xml/backup_rules.xml`, `data_extraction_rules.xml` |
| Update channels | [`docs/how-to/update-channels.md`](update-channels.md) |
| What an in-place upgrade was observed to do | [`docs/how-to/in-place-upgrade-rehearsal.md`](in-place-upgrade-rehearsal.md) |
| What sync does and does not carry | [`docs/architecture/sync.md`](../architecture/sync.md) |
| How a release is packaged and signed | [`docs/how-to/rustore-release.md`](rustore-release.md) |
