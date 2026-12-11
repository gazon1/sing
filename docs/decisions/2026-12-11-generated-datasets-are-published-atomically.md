---
title: "Generated datasets are published atomically"
date: 2026-12-11
status: accepted
---

# Generated datasets are published atomically

## Context

The synthetic dataset generator of #3090 publishes its output at a path the
harness later reads. That path was, until #3428, not a promise of anything:

- The archive form wrote through the final path. `SyntheticBackupArchive.write()`
  called `JvmBackupCodec.export()` with the destination, and the codec opens the
  destination for writing — a write that failed half way left a truncated archive
  and destroyed the previous valid one.
- The directory form staged `manifest.json` and `payload.json` in a temporary
  sibling and moved the directory into place, but the generator sidecar
  (`dataset.json`) was written *after* the directory was visible, and the
  verification ran against the published artifact rather than against the staged
  one.
- The sidecar of the archive form was written next to the archive, directly. The
  archive and the sidecar were therefore two independent writes: a failure of the
  second left the first published, and an interleaved run could leave a sidecar
  that describes another dataset.
- The existence check that guarded the directory form was racy: `exists()`
  followed by `ATOMIC_MOVE` is not a no-replace guarantee, and the JDK's
  behaviour for an existing target under `ATOMIC_MOVE` is provider-specific.
  `exists()` also follows a symlink, so a destination symlink that points
  nowhere looked like a destination that was not there.

The result was that a harness could find a path that looked like a fixture and
was not one: half an archive, a directory without its sidecar, or a sidecar that
describes a payload the archive next to it does not contain.

The project already had the pattern the archive form needed:
`BackupExporter.export()` writes to a temporary sibling and publishes it with
`FileSystem.move()`. The codec was not to be changed — it also serves
destinations that have no sibling path to stage in.

## Idea

Make a generated dataset a complete, verified publication unit.

The bytes are written to a temporary sibling, verified there through the same
path the published artifact goes through, and only then moved into place. The
move is a rename on the same filesystem, so the final path goes from "absent" to
"complete" in one step, and a failure anywhere before the move leaves the
destination as it was.

The two forms keep the policies they already had — the archive form replaces,
the directory form refuses an existing destination — and both policies are now
decided under a lock, so a concurrent run cannot slip between the check and the
move.

## Decision

The generator publishes through one publisher, `SyntheticDatasetPublisher`.

**Staging.** Both forms stage into a unique temporary sibling of the
destination — `<destination>.<uuid>.tmp` — so two runs that publish to the same
place never stage into the same file. The archive form stages the archive and
its sidecar as two siblings; the directory form stages the two core files and
the sidecar *inside* the staged directory, so the whole form appears at the
destination in one move.

**Verification before publication.** The staged archive is read back through
`JvmBackupCodec` and validated; the staged directory is read file by file and
validated; the staged sidecar is checked against the payload it is published
with — the checksum and the actual counts of the exact bytes. The check is one
function, `SyntheticBackupArchive.verifySidecarMatches`, and both forms make it
before anything is published. A dataset that does not validate is never
published.

**The previous files are copied aside, not moved.** A replacement copies the
file at the destination to `<destination>.<uuid>.backup` and leaves the original
where it is; the staged file then replaces it with the atomic rename of
`FileSystem.move()`. The archive at the destination is therefore never absent,
not even for the length of the publication: a reader finds the previous archive
until the rename, and the new one after it. The copy is what the rollback puts
back when the replacement is only half done — a failed sidecar replacement
restores the previous archive *and* the previous sidecar.

**The rollback runs for a cancellation too.** Whatever ended the publication —
an ordinary error or a cancellation — the previous pair is put back. The rollback
is not cancellable, because a rollback that a cancellation could interrupt is a
rollback that does not happen. The failures of the rollback itself are added
beside the failure that caused it, so the caller reads the original one.

**A pair of files is not one atomic thing, and the guarantee says so.** An
archive and its sidecar are two paths, and two renames have a gap between them.
The gap is closed by reading: the sidecar carries the checksum of the payload,
and a reader that finds a sidecar whose checksum is not the one of the archive
it holds refuses the pair instead of using one half of it
(`SyntheticBackupArchive.verifySidecarMatches`, and `verify --sidecar` on the
command line). A missing sidecar is refused the same way. A process killed
between the two renames therefore leaves a *detectable* mismatch, not a silently
mixed dataset — and there is **no** automatic recovery of the previous pair after
such a kill: that would need a recovery journal with a transaction identifier,
which is a bigger thing than two files of a test fixture deserve. The rollback
covers the failures a process can report; the checksum covers the ones it cannot.

**The directory form refuses to replace its destination.** The staged directory
is renamed onto its destination, and the rename is asked for *no replacement*.
`ATOMIC_MOVE` is not asked for on purpose: the JDK does not promise that an
atomic move leaves an existing destination alone — on a POSIX provider the
rename replaces an *empty* target directory — while a move without
`REPLACE_EXISTING` refuses to replace anything at all. The refusal is the
promise, and it is kept the whole way: the destination is looked for without
following a symlink, so a symlink that points nowhere is a destination that is
there, and the move itself refuses a destination that appeared after the look.
What the Java NIO contract does *not* promise is that the rename is atomic;
this decision says so rather than claiming a guarantee the API does not give.
There is no copy fallback: a filesystem that cannot rename the staged directory
fails the publication rather than publishing a directory a reader could catch
half way.

**One sidecar per output.** The sidecar of the archive form is named after the
*whole* output: `dataset.zip` gets `dataset.zip.manifest.json`, `dataset` gets
`dataset.manifest.json`. A name that drops the extension gives two different
outputs one sidecar, and two publications that write the same sidecar are two
publications of one path that do not know they are one publication. The archive
and its sidecar may not be published at the same file at all: two different
artifacts of one publication do not share one file. The paths are told apart
as the *files* they are and not as the strings they are written in: `..` is
resolved, a relative name is made absolute and a symlinked parent directory is
resolved through the symlinks on the way to it — the nearest ancestor that
exists is the one that is resolved, so a symlink above a directory that is not
there yet is resolved as well. For the files that are there,
the filesystem itself is asked whether two paths name one file — it is the one
that knows whether the names it holds differ only in case; for the files that
are not there yet, the paths themselves are compared. A publication whose two
paths name one file is refused before it writes anything: it would write one
file twice, and the second half of the pair would end up under the name of the
first one.

**One lock for every publication, two layers.** A publication writes more than
one path — the archive and its sidecar — and the lock covers all of them: the
archive of one run and the sidecar of another must not end up at the same place,
describing different datasets. The lock is one lock for the whole CLI and not
one lock per destination, because a destination is written in more than one
way, and two spellings of one place that are not told apart are two locks of
one file — the archive of one run under the sidecar of another. One lock has no
such gap: it is the same lock for every publication, however the paths are
written, and the identity of the paths of one publication is checked as the
files they are. The price is that two publications of two different
destinations take their turn as well; a CLI publishes one dataset at a time,
and the staging of the bytes — the part that takes the time — happens before
the lock.

The threads of one JVM are
serialized by a coroutine `Mutex` — a mutex is owned by a coroutine, not by a
thread, so it survives a suspension; a thread-owned lock does not, and the
publication that released it on another thread fails with
`IllegalMonitorStateException`. The processes of one machine are serialized by
an OS file lock: one file in the system temp directory that guards the
publications of the machine. The wait for that lock is the wait of the operating
system — the lock is released when the other process is done — and it runs on a
thread of the IO pool, where a blocking wait belongs. The wait is
interruptible: a cancelled publication interrupts the thread that waits, closes
the channel and stops waiting, instead of parking a thread until the other
process is done.

**Cleanup.** Only the temporary paths of the current invocation are removed —
the names carry a UUID — on success, on failure and on cancellation, and the
cleanup itself is not cancellable. A cleanup failure does not replace the failure
that caused it: it is added beside it as a suppressed exception. The copies of
the previous files are removed after the publication succeeded; a copy that
cannot be removed is *reported* (`PublicationResult.leftoverBackups`) and left
for a manual cleanup, because a copy that cannot be deleted is no reason to undo
a publication that succeeded.

**A refused removal is a failure.** The filesystem says that a file it could
not remove is still there by *returning false*, not by throwing, so a removal
that only looked at the exception would call that refusal a success. The
publisher asks the filesystem whether the path is still there when a removal
returns false, and says so when it is: the half-written copy of a previous file
that could not be cleaned up, the file the rollback had to remove after a failed
replacement, and the copy of a previous file that is left behind after a
publication that succeeded are all failures of the removal, reported the same
way the other failures are — beside the failure that caused them, never instead
of it.

**The budgets stay apart.** The native archive budget is checked before anything
is written in the archive form, and it is not applied to the directory form: a
dataset directory is a fixture, not a backup (ADR
`2026-11-25-generated-datasets-live-in-a-directory-not-in-an-archive.md`).

## Rationale

The final path of a fixture is an input to a measurement. A harness that finds
a half-written archive does not measure the dataset it thinks it measures; it
measures a truncated one, and the report says nothing about it. The promise
that the path holds a complete dataset is therefore worth enforcing at the
write, not at the read.

The staging pattern is the one the project already uses for the archive the app
exports (`BackupExporter.export()`): a temporary sibling plus `FileSystem.move()`.
Reusing it keeps one way of publishing a file in this codebase, and leaves the
codec alone — the codec also serves destinations with no sibling to stage in,
and its direct-write behaviour is correct there.

The two forms keep different policies on purpose. Replacing an archive is what
the archive form has always done, and a measurement that regenerates the same
dataset should not have to delete the old file first. A dataset directory is a
directory of named files that a reader walks into; replacing it silently would
swap a dataset under a reader that is mid-run, and no checksum would say so —
the sidecar is inside the directory, so it would be replaced together with it.
Refusing is the honest answer: the run fails and says why.

Copying the previous files aside rather than moving them costs a copy of the
archive and buys one thing: the archive at the destination is never absent.
That matters because the pair cannot be renamed together — the alternative,
moving the previous pair aside and renaming the new one in, has a window in
which neither half of the pair is at its path, and a process killed in that
window leaves nothing to recover from. The copy is the recovery material, and
it is what the rollback uses.

The checksum is the piece that makes a two-file publication safe to read. The
archive and its sidecar cannot be renamed together, so the only thing that can
make a mismatched pair detectable is a value both of them carry: the payload
checksum, which the manifest holds and the sidecar repeats. A reader that
checks it before using the pair is safe against every interleaving the two
renames allow. It cannot make the pair *atomic*, and this decision does not
claim it does: the honest guarantee is that a mixed pair is detected, and that
an ordinary failure or a cancellation puts the previous pair back.

The lock exists because the check is not a lock. `exists()` followed by a move
is a race by construction, and the issue that found the gap was explicit about
it: the precheck is not a no-replace guarantee. One publication lock serializes
the publishers that matter — the ones that go through this publisher — across
processes as well as across threads, and makes the check and the move one step.

The seam is the project's own `FileSystem` port, not a new abstraction: the
test injects failures into the write, the move and the delete the publisher
actually performs. No transaction framework was built for a command that
publishes two files.

## Consequences

- A dataset at its final path is complete and verified, or it is not there. A
  failed write, an oversized archive, a failed verification, a failed sidecar
  write, a failed move and a cancellation all leave the previous result usable.
- The archive form replaces; the directory form refuses an existing destination
  and says so. Both are documented in `import-cli/README.md`.
- The archive at its path is never absent while it is being replaced, and the
  previous pair is restored when the replacement fails — by an error or by a
  cancellation.
- The archive and its sidecar are still two files. The guarantee is that a
  reader can tell a mixed pair apart, not that the pair cannot be mixed for an
  instant, and not that a killed process is rolled back: there is no recovery
  journal, so a kill between the two renames leaves a mismatch that the
  checksum reports and a human has to clean up.
- Every publication is serialized by one lock, so two concurrent runs take
  their turn instead of interleaving — two runs that publish to different
  destinations as well, which is the price of a lock that does not have to
  tell the destinations apart.
- Every path of a publication is covered by that one lock, not only the
  archive: two publications that share one path — the archive of one and the
  sidecar of another — take their turn, and there is no order of locks that two
  publications could disagree about, so they cannot deadlock each other.
- The sidecar of the archive form is named after the whole output, so two
  different outputs never write one sidecar, and the archive and the sidecar of
  one publication may not be published at the same file — however the two paths
  are written.
- A publication on a destination whose staged sibling is on another filesystem
  fails before it touches the destination, instead of copying into place.
- A filesystem that cannot rename the staged dataset directory fails the
  publication; there is no copy fallback. The move of a dataset directory is
  not promised to be atomic — what is promised is that an existing destination
  is never replaced, whether it is a directory, a file, or a symlink that points
  nowhere.
- The cleanup of the staged paths can fail; the failure is surfaced beside the
  failure that caused it, never instead of it. A copy of a previous file that
  cannot be removed is reported and left behind. A removal the filesystem
  refuses counts as a failure in all three places: the cleanup of a half-written
  copy, the rollback that removes what a failed replacement published, and the
  removal of the copies of the previous files.
- `JvmBackupCodec` is unchanged, `ArchiveBudget` is unchanged, the backup
  schema is unchanged, and the app's restore path is unchanged.

## Links

- Issues: https://github.com/gazon1/sing/issues/3428, https://github.com/gazon1/sing/issues/3429
- Publisher: `import-cli/src/main/kotlin/com/singularity/todo/importer/SyntheticBackupPublication.kt`
- The lock: `import-cli/src/main/kotlin/com/singularity/todo/importer/PublicationLock.kt`
- The paths: `import-cli/src/main/kotlin/com/singularity/todo/importer/PublicationPaths.kt`
- Generator: `import-cli/src/main/kotlin/com/singularity/todo/importer/SyntheticBackupArchive.kt`
- CLI: `import-cli/src/main/kotlin/com/singularity/todo/importer/ImporterCli.kt`
- Publication tests: `import-cli/src/test/kotlin/com/singularity/todo/importer/SyntheticBackupPublicationTest.kt`
- The pattern this reuses: `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupExporter.kt`
- Previous decision: `docs/decisions/2026-11-25-generated-datasets-live-in-a-directory-not-in-an-archive.md`
