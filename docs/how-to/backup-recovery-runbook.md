# Personal recovery runbook

This runbook is for one person: the person whose account lives in this app and who
wants it to survive a new phone, a reinstall, a failed migration or a lost disk.

It is deliberately a *procedure*, not a reference. The reference — what the archive
holds, table by table — is
[`docs/architecture/backup.md`](../architecture/backup.md).

## What the archive is

One **ZIP file**. Inside it:

| Entry | What it is |
|---|---|
| `manifest.json` | The header: container version, app version, creation time, payload schema version, per-entity counts, SHA-256 checksum of the payload. |
| `payload.json` | The content: the rows of your account, as JSON. |
| `attachments/` | The bytes of your attachments, one file each. |

Two version numbers travel in that file, and they mean different things:

- **Container version (currently 1)** — the ZIP layout: which entries exist and how
  they are named.
- **Payload schema version (currently 9)** — the *shape of the content*: which
  fields a task record carries, how an enum is spelled, whether the payload can say
  a row was removed.

Neither of them is the **Room schema version** (currently 56). The Room version
describes the app's own tables on disk; the payload version describes the archive
file. They move independently: an app can add a table without changing the archive
format, and a new field in an archive can be added without a database migration.
Do not compare them, and do not read one as the other.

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
      `payload.json` and `attachments/`, and the payload checksum in the manifest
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

## Sync is not a backup

Sync replicates your account to the project's Supabase backend, and it only carries
what sync carries. It is not an archive: it has no file you own, and it is not the
thing to restore from when you move a device. Keep using it, and keep making
archives anyway.

## What Android's own backup does *not* do

Android's Auto Backup and device-to-device transfer are configured in
`androidApp/src/main/res/xml/backup_rules.xml` and `data_extraction_rules.xml`. They
include shared preferences (minus the encrypted session store), the attachment files
and the settings datastore. They **do not include the Room database** — the `database`
domain is not in the rules at all.

So the OS-level backup moves your attachments and your settings, and it leaves your
tasks, notes and projects behind. The app's own export is the only thing that carries
the data. This is why the app's archive is the thing to copy off the device.

## Updating the app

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

### Desktop

- Desktop is packaged with jpackage (`.deb`, `.rpm`, `.msi`) under the package name
  `singularity-todo`.
- The data lives under `~/.singularity-todo/` — `singularity-todo.db`, `attachments/`,
  `backups/`, `logs/`. Upgrading the package replaces the program; it does not
  touch that directory, and it must not.
- Before a desktop upgrade that carries a database migration, take an archive and do
  the restore drill. If the migration goes wrong, the archive is the way back.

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
