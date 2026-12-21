package com.singularity.todo.importer

import com.singularity.todo.core.backup.BackupFormat
import com.singularity.todo.core.backup.BackupPayloadEncoding
import com.singularity.todo.core.backup.JvmBackupCodec
import com.singularity.todo.core.files.FileSystem
import com.singularity.todo.core.files.JvmFileSystem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * What a publication left behind.
 *
 * @property leftoverBackups the copies of the previous files that could not be
 *   removed. The publication stands — the dataset is there and it is complete —
 *   but the copies are still on disk, and a run that leaves files behind has to
 *   say so rather than let the next run trip over them.
 */
internal data class PublicationResult(val leftoverBackups: List<LeftoverBackup> = emptyList())

/** A copy of a published file that the publication could not remove. */
internal data class LeftoverBackup(val path: String, val reason: String)

/**
 * Publishes a generated dataset at its final path.
 *
 * ## Why the output is staged
 *
 * The final path of a dataset is a promise: whatever is there is a complete,
 * verified dataset. A write that fails halfway — a full disk, a killed
 * process, a payload that does not fit — used to break that promise: a
 * half-written ZIP, a directory holding one of its two files, a sidecar that
 * describes a dataset nobody can read. A harness that found such a path would
 * take it for a fixture.
 *
 * So the bytes are written to a temporary sibling, verified there through the
 * same path the published artifact goes through, and only then moved into
 * place. The move is a rename on the same filesystem: the archive form puts
 * the new archive at the destination in one step, and the directory form
 * refuses to replace a destination that is there.
 *
 * ## What is promised, and what is not
 *
 * *One file* is published atomically: the rename that puts the new archive in
 * place is the rename the platform makes, so a reader finds either the old
 * archive or the new one, never a mixture of the two and never nothing at all.
 * The dataset *directory* is not promised that: Java NIO does not promise that
 * a directory rename is atomic, so the promise there is the one that is kept —
 * an existing destination is never replaced.
 * The previous archive stays at its path until that rename happens, so a
 * publication that fails — an ordinary error or a cancellation — leaves the
 * previous result exactly as it was.
 *
 * *A pair* — an archive and its sidecar — cannot be made atomic by one rename:
 * they are two paths, and two renames have a gap between them. The gap is
 * closed by reading, not by writing: the sidecar carries the checksum of the
 * payload, and a reader that finds a sidecar whose checksum is not the one of
 * the archive it holds refuses the pair instead of using one half of it. A
 * process killed between the two renames leaves a detectable mismatch, not a
 * silently mixed dataset; no automatic recovery is attempted, because a
 * recovery journal is a bigger thing than two files deserve.
 *
 * The two forms keep different policies, and both are decided under the
 * publication lock: the archive form replaces the archive that is already
 * there, the way it always did, and the directory form refuses a destination
 * that is already there, the way it always did.
 */
internal class SyntheticDatasetPublisher(
    private val fs: FileSystem = JvmFileSystem(),
    private val moveDirectory: (Path, Path) -> Unit = ::moveDirectoryWithoutReplace,
) {
    /**
     * Publishes the dataset as a native backup archive, with its sidecar.
     *
     * The archive budget is checked before anything is written: an oversized
     * dataset fails here rather than after a partial file exists.
     *
     * The archive and its sidecar are one unit, so the two go together: the
     * bytes of the sidecar and the path it goes to are given together or not
     * at all. A path without bytes would leave the sidecar that is already
     * there describing the archive that was there before — a pair that does
     * not match, at the place the dataset is supposed to be.
     *
     * The two paths are told apart as the files they are, not as the strings
     * they are written in: a sidecar that names the archive through `..` or
     * through a symlinked directory is refused before anything is written,
     * because a publication that writes one file twice leaves the second
     * half of the pair under the name of the first one. The filesystem is the
     * one that is asked whether two paths name one file: for the files that
     * are there, and for the files that are not, by the paths themselves.
     */
    suspend fun publishArchive(
        archive: SyntheticArchive,
        archivePath: String,
        sidecarBytes: ByteArray? = null,
        sidecarPath: String? = null,
    ): PublicationResult {
        SyntheticBackupValidator.ensureWithinArchiveBudget(archive.payloadBytes, archive.manifestBytes)
        val sidecar = sidecarBytes
        val sidecarTarget = sidecarPath
        require((sidecar == null) == (sidecarTarget == null)) {
            "the sidecar bytes and the sidecar path must be given together"
        }
        if (sidecarTarget != null) {
            require(!PublicationPaths.isSameFile(sidecarTarget, archivePath)) {
                "the archive and its sidecar must not be published at the same path: " +
                    "$archivePath and $sidecarTarget"
            }
        }
        val stagedArchive = PublicationPaths.temporarySiblingOf(archivePath)
        val stagedSidecar = sidecarTarget?.let { PublicationPaths.temporarySiblingOf(it) }
        return publishing(cleanup = { PublicationPaths.deleteStaged(fs, stagedArchive, stagedSidecar) }) {
            fs.ensureDir(PublicationPaths.parentDirOf(archivePath))
            JvmBackupCodec()
                .export(
                    archive.manifestBytes,
                    archive.payloadBytes,
                    BackupFormat.payloadEntryFor(BackupPayloadEncoding.JSON),
                    emptyList(),
                    stagedArchive,
                    fs,
                ).getOrThrow()
            verifyStagedArchive(stagedArchive)
            if (sidecar != null && stagedSidecar != null) {
                fs.writeBytes(stagedSidecar, sidecar)
                verifyStagedSidecar(stagedSidecar, archive)
            }
            val entries = mutableListOf(archivePath to stagedArchive)
            if (sidecarTarget != null && stagedSidecar != null) {
                entries.add(sidecarTarget to stagedSidecar)
            }
            publishPair(entries)
        }
    }

    /**
     * Publishes the dataset as a directory of JSON files, with its sidecar.
     *
     * The sidecar of the directory form lives inside the directory, so it is
     * staged with it: the whole form appears at the destination in one move,
     * and there is no window in which the directory is there without the file
     * that describes it.
     */
    suspend fun publishDirectory(
        archive: SyntheticArchive,
        directoryPath: String,
        sidecarBytes: ByteArray? = null,
    ): PublicationResult {
        val sidecar = sidecarBytes
        val staged = PublicationPaths.temporarySiblingOf(directoryPath)
        return publishing(cleanup = { PublicationPaths.deleteStaged(fs, staged) }) {
            fs.ensureDir(staged)
            fs.writeBytes(PublicationPaths.fileIn(staged, BackupFormat.ENTRY_MANIFEST), archive.manifestBytes)
            fs.writeBytes(PublicationPaths.fileIn(staged, BackupFormat.ENTRY_JSON_PAYLOAD), archive.payloadBytes)
            if (sidecar != null) {
                fs.writeBytes(PublicationPaths.fileIn(staged, SIDECAR_NAME), sidecar)
            }
            verifyStagedDirectory(staged)
            PublicationLock.withPublicationLock {
                publishStagedDirectory(staged, directoryPath)
                PublicationResult()
            }
        }
    }

    /**
     * Moves the staged directory onto its destination, without replacing one.
     *
     * The move is a rename within one filesystem — the staged directory is a
     * sibling of the destination — and it refuses a destination that is
     * already there. The refusal is the point: a dataset directory that is
     * replaced by accident loses the dataset that was there, and no reader
     * would notice that the two were not the same one.
     *
     * The move asks for no replacement, and there is no copy fallback: a
     * filesystem that cannot rename the staged directory refuses the
     * publication rather than publishing a directory that a reader could catch
     * half way.
     *
     * `ATOMIC_MOVE` is not asked for on purpose. The JDK does not promise that
     * an atomic move leaves an existing destination alone — on a POSIX
     * provider the rename replaces an *empty* target directory — while a move
     * without `REPLACE_EXISTING` refuses to replace anything at all. The
     * refusal is the promise this code keeps, and it is kept for the whole
     * way: the destination is looked for without following a symlink, so a
     * symlink that points nowhere is a destination that is there, and the move
     * itself refuses a destination that appeared after the look.
     *
     * What the Java NIO contract does not promise is that the rename itself is
     * atomic. The decision says so rather than claiming a guarantee the API
     * does not give.
     */
    private fun publishStagedDirectory(
        staged: String,
        directoryPath: String,
    ) {
        val stagedPath = Path.of(staged)
        val targetPath = Path.of(directoryPath)
        // Refuse to publish across two filesystems: a move across two is a
        // copy, and a copy is not atomic — the destination would go from
        // "absent" to "half there" in the middle of it. The staged path is
        // a sibling of the destination, so this is the case that must never
        // happen — and when it does, the publication fails before anything
        // at the destination is touched.
        requireSameFilesystem(stagedPath, targetPath)
        require(!Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) {
            "destination directory already exists: " + directoryPath
        }
        try {
            moveDirectory(stagedPath, targetPath)
        } catch (alreadyThere: FileAlreadyExistsException) {
            throw IllegalArgumentException("destination directory already exists: " + directoryPath, alreadyThere)
        }
    }

    /** Refuses a publication whose staged path is on another filesystem. */
    private fun requireSameFilesystem(
        stagedPath: Path,
        targetPath: Path,
    ) {
        val stagedStore = Files.getFileStore(stagedPath)
        val targetStore = Files.getFileStore(targetPath.parent ?: Path.of("."))
        require(stagedStore == targetStore) {
            "the staged dataset and its destination are on different filesystems: " +
                stagedStore.name() + " != " + targetStore.name()
        }
    }

    /**
     * Publishes the staged files onto their final paths.
     *
     * The publication holds the publication lock, the one lock of this CLI:
     * the archive and its sidecar are two places, and a run that writes to one
     * of them has to wait for the run that writes to the same place — whoever
     * wrote what there. One lock for every publication, and not one lock per
     * path, because a path is written in more than one way and two spellings
     * of one place are two locks of one file (see [PublicationLock]).
     *
     * The paths of one publication are checked before anything is written: two
     * paths that name one file — through `..`, through a symlinked parent
     * directory, or through a name that differs only in case where the file is
     * there — are a publication that writes one file twice, and it is refused
     * rather than published. The question is asked of the filesystem itself
     * for the files that are there, and answered by the paths for the files
     * that are not.
     *
     * The previous files are *copied* aside before they are replaced, not
     * moved: the file at the destination stays there, valid, until the rename
     * that replaces it happens. A publication that dies at any point — an
     * error, a cancellation, a killed process — therefore leaves the previous
     * result usable, and the copy is what the rollback puts back.
     *
     * The rollback runs whatever ended the publication, cancellation included:
     * a cancellation that skipped it would leave a published archive without
     * the sidecar that describes it. The failures of the rollback itself are
     * added beside the failure that caused it, so the caller reads the
     * original one.
     */
    private suspend fun publishPair(entries: List<Pair<String, String>>): PublicationResult {
        val destinations = entries.map { it.first }
        val sameFile =
            destinations.indices
                .flatMap { first -> (first + 1 until destinations.size).map { second -> first to second } }
                .firstOrNull { (first, second) ->
                    PublicationPaths.isSameFile(destinations[first], destinations[second])
                }
        require(sameFile == null) {
            "the paths of one publication must be different files: $destinations"
        }
        return PublicationLock.withPublicationLock {
            val backups = mutableListOf<Backup>()
            val replaced = mutableListOf<String>()
            val outcome = captureFailure { commit(entries, backups, replaced) }
            val failure = outcome.exceptionOrNull()
            if (failure != null) {
                // The rollback runs for a cancellation as well: a publication
                // that was cancelled after the archive was published has to be
                // undone, or the archive stays there without its sidecar. The
                // cancellation is rethrown afterwards, so it is not swallowed.
                rollback(failure, backups, replaced)
                throw failure
            }
            // The publication stands. The copies of the previous files are only
            // leftovers now, and one that cannot be removed is reported rather
            // than swallowed — the dataset is published, and the file that is
            // left behind is something the caller has to know about.
            PublicationResult(removeBackups(backups))
        }
    }

    /**
     * Copies the previous files aside and moves the staged ones into place.
     *
     * Every move is the rename the platform makes, so the file at the
     * destination is never absent and never half written: it is the previous
     * dataset until the rename, and the new one after it.
     *
     * The target is registered for the rollback *before* the move, because a
     * move that was carried out and whose call never came back — the caller
     * was cancelled in between — still replaced the file, and a rollback that
     * does not know about it would leave the new file there without the
     * sidecar that describes it. A move that failed as a whole is the other
     * case: the platform renames or it does not, and a rename that failed
     * leaves the target as it was, so the target is unregistered again and
     * the rollback leaves it alone.
     */
    private suspend fun commit(
        entries: List<Pair<String, String>>,
        backups: MutableList<Backup>,
        replaced: MutableList<String>,
    ) {
        entries.forEach { (target, _) -> backupExisting(target, backups) }
        entries.forEach { (target, staged) ->
            replaced.add(target)
            try {
                fs.move(staged, target)
            } catch (cancellation: CancellationException) {
                // The rename may have happened before the cancellation: the
                // target stays registered, and the rollback puts the previous
                // file back.
                throw cancellation
            } catch (failure: IOException) {
                // The move failed as a whole, so the rename did not happen
                // and the target still holds the previous dataset.
                replaced.remove(target)
                throw failure
            }
        }
    }

    /**
     * Copies the file at the destination aside, for the rollback.
     *
     * The copy leaves the original where it is: the file at the destination is
     * the previous dataset until the rename replaces it, and the copy is what
     * the rollback restores if the replacement is only half done.
     */
    private suspend fun backupExisting(
        target: String,
        backups: MutableList<Backup>,
    ) {
        if (!fs.exists(target)) return
        val backup = Backup(target = target, path = PublicationPaths.backupPathOf(target))
        val outcome = captureFailure { fs.writeBytes(backup.path, fs.readBytes(target)) }
        val failure = outcome.exceptionOrNull()
        if (failure != null) {
            discardPartialBackup(failure, backup.path)
            throw failure
        }
        backups.add(backup)
    }

    /**
     * Removes the half-written copy of a file, keeping its failure beside the original one.
     *
     * The removal is not cancellable: it happens because the publication was
     * cancelled, and a cleanup that the same cancellation could interrupt is
     * a cleanup that does not happen.
     */
    private suspend fun discardPartialBackup(
        failure: Throwable,
        path: String,
    ) {
        withContext(NonCancellable) {
            captureFailure { deleteOrFail(path) }.exceptionOrNull()?.let { failure.addSuppressed(it) }
        }
    }

    /**
     * Puts the previous files back, whatever ended the publication.
     *
     * The rollback is not cancellable: a rollback that a cancellation could
     * interrupt is a rollback that does not happen, and the publication it was
     * meant to undo is left half done. That is why the failures of the
     * rollback are kept beside the failure that caused it rather than
     * replacing it.
     */
    private suspend fun rollback(
        failure: Throwable,
        backups: List<Backup>,
        replaced: List<String>,
    ) {
        withContext(NonCancellable) {
            replaced.asReversed().forEach { target ->
                val backup = backups.firstOrNull { it.target == target }
                captureFailure {
                    if (backup != null) {
                        fs.move(backup.path, target)
                    } else {
                        deleteOrFail(target)
                    }
                }.exceptionOrNull()?.let { failure.addSuppressed(it) }
            }
            // The copies of the files that were not replaced are leftovers of
            // this invocation: nothing points at them any more.
            backups.forEach { backup ->
                if (replaced.none { it == backup.target }) {
                    captureFailure { deleteOrFail(backup.path) }.exceptionOrNull()?.let { failure.addSuppressed(it) }
                }
            }
        }
    }

    /**
     * Removes the copies of the previous files, and reports the ones that stay.
     *
     * A copy that cannot be removed is not a reason to undo a publication that
     * succeeded: the dataset is at its destination and it is complete. It is
     * a reason to say so, and to leave the file for a manual cleanup. The
     * removal is not cancellable — the publication is done, and the copies are
     * garbage either way.
     */
    private suspend fun removeBackups(backups: List<Backup>): List<LeftoverBackup> =
        withContext(NonCancellable) {
            val leftover = mutableListOf<LeftoverBackup>()
            backups.forEach { backup ->
                val outcome = captureFailure { deleteOrFail(backup.path) }
                val failure = outcome.exceptionOrNull()
                if (failure != null) {
                    leftover.add(LeftoverBackup(backup.path, failure.message ?: "the file could not be removed"))
                }
            }
            leftover
        }

    /**
     * Removes a path, and fails when it is still there afterwards.
     *
     * A removal is refused by returning false, not by throwing: the file is
     * still there, and a caller that reads the refusal as a success believes
     * the file is gone. That belief is what makes a rollback look like it
     * worked while the file the failed publication put there is still the one
     * at the destination — and a copy of the previous file that is still on
     * disk is a leftover nobody was told about.
     *
     * A path that is already gone is a removed path: the refusal of a removal
     * that had nothing to remove is not a failure.
     */
    private suspend fun deleteOrFail(path: String) {
        if (!fs.delete(path) && fs.exists(path)) {
            throw IOException("could not remove publication path: $path")
        }
    }

    /** Reads the staged archive back through the codec and validates it. */
    private suspend fun verifyStagedArchive(staged: String) {
        val read = JvmBackupCodec().import(staged, fs).getOrThrow()
        SyntheticBackupArchive.verifyDatasetBytes(
            read.manifestBytes,
            read.payloadEntries.getValue(BackupFormat.ENTRY_JSON_PAYLOAD),
        )
    }

    /** Reads the staged dataset files back and validates them. */
    private suspend fun verifyStagedDirectory(staged: String) {
        val manifestBytes = fs.readBytes(PublicationPaths.fileIn(staged, BackupFormat.ENTRY_MANIFEST))
        val payloadBytes = fs.readBytes(PublicationPaths.fileIn(staged, BackupFormat.ENTRY_JSON_PAYLOAD))
        SyntheticBackupArchive.verifyDatasetBytes(manifestBytes, payloadBytes)
        val stagedSidecar = PublicationPaths.fileIn(staged, SIDECAR_NAME)
        if (fs.exists(stagedSidecar)) {
            SyntheticBackupArchive.verifySidecarMatches(manifestBytes, payloadBytes, fs.readBytes(stagedSidecar))
        }
    }

    /**
     * Checks the staged sidecar against the payload it is published with.
     *
     * The sidecar is the generator's own record of what it made: the counts
     * and the checksum of the exact bytes that are about to be published. A
     * sidecar that describes anything else is refused before it can be
     * published next to a dataset it does not describe.
     */
    private suspend fun verifyStagedSidecar(
        staged: String,
        archive: SyntheticArchive,
    ) {
        SyntheticBackupArchive.verifySidecarMatches(
            archive.manifestBytes,
            archive.payloadBytes,
            fs.readBytes(staged),
        )
    }

    /**
     * Runs a publication, and removes the staged files it owns afterwards.
     *
     * The staged paths are this invocation's own — the name of each one
     * carries a UUID — so nothing another run is using is ever deleted. The
     * cleanup runs even when the publication was cancelled, and it is not
     * cancellable itself: a cleanup that a cancellation could interrupt is a
     * cleanup that does not happen. A cleanup failure does not replace the
     * failure that caused it: it is added beside it, so the original error is
     * what the caller reads.
     */
    private suspend fun <T> publishing(
        cleanup: suspend () -> Unit,
        body: suspend () -> T,
    ): T {
        val result = captureFailure { body() }
        val cleanupFailure =
            withContext(NonCancellable) {
                captureFailure { cleanup() }.exceptionOrNull()
            }
        val primary = result.exceptionOrNull()
        if (cleanupFailure != null) {
            if (primary != null) {
                primary.addSuppressed(cleanupFailure)
            } else {
                throw cleanupFailure
            }
        }
        return result.getOrThrow()
    }
}

/** A copy of a published file, kept for the rollback of a failed publication. */
private data class Backup(val target: String, val path: String)

/** The move that publishes a staged dataset directory. */
private fun moveDirectoryWithoutReplace(
    staged: Path,
    target: Path,
) {
    Files.move(staged, target)
}
