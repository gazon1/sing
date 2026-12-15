package com.singularity.todo.core.seed

import co.touchlab.kermit.Logger
import com.singularity.todo.core.attachments.Attachment
import com.singularity.todo.core.attachments.AttachmentFactory
import com.singularity.todo.core.attachments.AttachmentId
import com.singularity.todo.core.attachments.AttachmentRepository
import com.singularity.todo.core.attachments.AttachmentStorage
import com.singularity.todo.core.attachments.AttachmentType
import com.singularity.todo.core.attachments.FileAttachmentSpec
import com.singularity.todo.core.attachments.annotation.AttachmentAnnotation
import com.singularity.todo.core.attachments.annotation.AttachmentAnnotationId
import com.singularity.todo.core.attachments.annotation.AttachmentAnnotationRepository
import com.singularity.todo.core.attachments.annotation.TextRange
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.files.MimeTypes
import com.singularity.todo.core.ids.nextId
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.tasks.domain.model.TaskId
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * The file a seeded task carries, and the note written against that file.
 *
 * ## An attachment is a row and a file
 *
 * The two have to agree: the row carries the path of the file and the checksum of
 * its bytes. A fixture that had a row without a file would restore a record of a
 * file that is not there, and the restore would have nothing to check the bytes
 * against - so the bytes are written here, through the same storage the restore
 * writes through.
 *
 * ## The file that was there before
 *
 * The seed writes the file again when the task already has one under that name:
 * the fixture's bytes are the bytes the fixture wants. That makes the write a
 * replacement, and a replacement that fails halfway is how an account loses a
 * file it still has.
 *
 * So the bytes the account had are kept before the write, and put back when the
 * write does not land. The file is not left as the seed wrote it - the row says
 * what the file holds, and a row that was not written must not describe a file
 * that was.
 *
 * A row can point at a file the seed is not going to write over - the file was
 * written under another name - and the write then leaves that file behind with
 * nothing pointing at it. So the file the row pointed at is taken away with the
 * write: the row lands pointing at the file the seed wrote, and the old file is
 * litter.
 *
 * ## The moments of the row
 *
 * A row the account already had keeps the moment it was made and gets a new
 * moment of being changed: the content was replaced, and that is a change. A row
 * that is new gets both moments from now. The checksum and the size are always
 * the ones of the bytes that are on the disk.
 *
 * The moment is the one the store keeps. The row is written in milliseconds,
 * and the take-back tells the row it wrote from that moment - so the moment the
 * seed writes is the moment it reads back, to the millisecond the store holds.
 */
internal class SeedAttachmentWriter(
    private val attachments: AttachmentRepository,
    private val storage: AttachmentStorage,
    private val annotations: AttachmentAnnotationRepository,
    private val currentUser: ProfileAwareCurrentUser,
    private val log: Logger = Logger.withTag("SeedAttachmentWriter"),
) {
    /**
     * Writes the file [fileName] with [content] as bytes, and files it as the
     * seeded task's attachment.
     *
     * The copy of the file the account had is kept until the caller says the
     * write landed: a seed that writes the file and then fails at the note
     * against it has to put the account's file back, and the copy is what it
     * puts back.
     *
     * @return what this call made, and what it can take back.
     * @throws IllegalArgumentException when the file or the row cannot be written.
     */
    suspend fun writeTextAttachment(
        taskId: TaskId,
        fileName: String,
        content: String,
    ): SeedAttachmentWrite =
        AttachmentStorage.pathLock.withLock {
            writeTextAttachmentLocked(taskId, fileName, content)
        }

    private suspend fun writeTextAttachmentLocked(
        taskId: TaskId,
        fileName: String,
        content: String,
    ): SeedAttachmentWrite {
        // The name is checked before anything is written: the seed writes
        // text, and a name the app reads as an image or as a document would
        // leave a file whose bytes are not what its type says — a fixture
        // that cannot be opened, and a restore that checks the bytes of a
        // picture against the bytes of a sentence.
        SeedContentRules.validateFileName(fileName)

        // -- preparation --
        // The *file* the task already has under this name is written again
        // rather than a second one beside it: the fixture's bytes are the
        // bytes the fixture wants, and two files with one name are two rows a
        // flow would have to count around.
        //
        // A row of another kind is not a file the seed replaces, whatever it
        // is called: a link to a page can carry the name of a file, and the
        // seed takes the row of that name and writes its file over it — the
        // link the account had is gone, and it is gone for a name that says
        // nothing of what the row holds. So the row the seed writes over is a
        // row that holds a file.
        val existing =
            attachments
                .watchByTask(taskId)
                .first()
                .firstOrNull { it.type == AttachmentType.File && it.title == fileName }
        val id = existing?.id ?: AttachmentId.generate()
        val bytes = content.encodeToByteArray()
        // The extension the file is stored under is the extension the file is
        // already stored under: the seed writes over the file the row points
        // at, not over a second file beside it.
        val extension = extensionOf(existing?.localPath, fileName)
        val target = storage.localPathFor(taskId.value, id.value, extension)
        // The file the row points at. It is the file this write replaces when it
        // is the very file the write is about to write over, and it is a file
        // the write leaves alone otherwise - a row whose file lives elsewhere
        // keeps the bytes it had.
        val replaced = existing?.localPath != null && existing.localPath == target

        // The file the row pointed at, when it is not the file this write writes
        // to. A row can point at a file the seed does not write over - the file
        // was written under another name, or the row came from an archive whose
        // path is not this device's - and then the write leaves that file
        // behind with nothing pointing at it: a file the profile grew on every
        // seed and nothing ever removed. So the file is taken away with the
        // write: the row lands pointing at the new file, and the old one is
        // litter.
        val stale =
            existing?.localPath?.takeIf { it != target }?.takeIf { path ->
                storage.fileExists(path)
            }

        // The copy of the file the account already had, taken before anything is
        // written. A copy that cannot be taken is a file the seed must not
        // replace: there would be no way to put the original back.
        val backup =
            if (replaced) {
                copyOfTheFileTheAccountHad(
                    taskId.value,
                    id.value,
                    extension,
                    target,
                    lockPaths = false,
                ).getOrThrow()
            } else {
                null
            }

        // The file is written first, and the copy of the account's file is
        // taken away when the file is not: a write that was cut short before
        // the file was written leaves the copy behind, and a copy is a file
        // the profile grows on every failed seed.
        val path =
            capturingCancellation(
                onCancellation = { cancellation -> releaseTheCopy(backup, cancellation, lockPaths = false) },
            ) {
                storage
                    .saveBytes(taskId.value, id.value, bytes, extension)
                    .getOrElse { error ->
                        // The file was not written, so the copy is not needed any
                        // more - but the failure that stopped the seed is the one
                        // the caller has to see.
                        releaseTheCopy(backup, error, lockPaths = false)
                        throw error
                    }
            }

        // The row and the file are two writes, and the row is the one that says
        // the file exists. So the file is only kept when the row landed, and the
        // `finally` is what puts it back when it did not: a write that failed,
        // and a write that was cut short, both leave the account's file as it
        // was.
        var landed = false
        var failure: Throwable? = null
        var writtenRow: Attachment? = null
        try {
            // A cancellation is a failure of the seed like any other: it is
            // kept, so the take-back can add its own failures to it, and it is
            // thrown on, so the caller still sees the very cancellation.
            val written =
                capturingCancellation(onCancellation = { failure = it }) {
                    runCatchingCancellable {
                        val checksum = storage.computeChecksum(path).getOrThrow()
                        // The moment the row carries is the moment the *store*
                        // can hold: the row is written in milliseconds, and a
                        // moment finer than that is lost on the way in. The
                        // take-back recognises the row it wrote by that
                        // moment, so the moment it writes is the moment it will
                        // read back.
                        val now = Instant.fromEpochMilliseconds(Clock.System.now().toEpochMilliseconds())
                        // The row is named before it is written, so a write that is
                        // cut short after the row was committed still knows which
                        // row it wrote: the take-back tells the row the seed
                        // wrote from the row the account had by what is in them.
                        val row = attachmentRow(id, taskId, fileName, path, bytes, checksum, existing, now)
                        writtenRow = row
                        createAttachment(row, lockPaths = false).getOrThrow()
                    }
                }
            if (written.isFailure) {
                failure = written.exceptionOrNull()
                // The failure of the write is the seed's failure, and it is
                // raised as it was raised: the seed says what went wrong, not
                // that something went wrong.
                written.getOrThrow()
            } else {
                landed = true
            }
        } finally {
            if (!landed) {
                // The row comes first: the row is what says the file exists,
                // and a row that points at a file that is not there is worse
                // than a file that is not there.
                writtenRow?.let { row ->
                    reconcileTheRow(id, existing, row, failure, lockPaths = false)
                }
                giveBackTheFile(backup, path, failure, lockPaths = false)
            }
        }
        return SeedAttachmentWrite(id, path, existing, backup, stale)
    }

    private fun attachmentRow(
        id: AttachmentId,
        taskId: TaskId,
        fileName: String,
        path: String,
        bytes: ByteArray,
        checksum: String,
        existing: Attachment?,
        now: Instant,
    ): Attachment =
        AttachmentFactory.file(
            taskId = taskId,
            userId = currentUser.current,
            id = id,
            file =
                FileAttachmentSpec(
                    localPath = path,
                    mimeType = mimeTypeOf(fileName),
                    fileSizeBytes = bytes.size.toLong(),
                    checksum = checksum,
                    title = fileName,
                    // A seeded row is a file, whatever its mime type says: the seed
                    // writes text into the storage, and the type says where the row
                    // came from rather than what it holds.
                    type = AttachmentType.File,
                    // A row that was there keeps the moment it was made: the seed
                    // replaced its content, and that is a change of the content, not
                    // a new row.
                    createdAt = existing?.createdAt,
                ),
            now = now,
        )

    /**
     * Writes [note] against the first [quote] characters of the attachment
     * [attachmentId].
     *
     * ## What makes a note the same note
     *
     * A note is identified by what it says *and* where it points at: the same
     * text at another anchor is another note, and the production model says
     * so. The seed's anchor is the file's first line, so the note the seed
     * writes and the note the account wrote are the same note only when both
     * the text and the anchor agree — and the same seed run twice asks for
     * the same note at the same place, so it is written once and not a second
     * time.
     *
     * @return the note this call wrote, or null when the file already carried
     *   it - a note the account wrote is the account's, and it is not taken
     *   back when a later write of the same seed fails.
     * @throws IllegalArgumentException when the note cannot be written.
     */
    suspend fun writeAnnotation(
        attachmentId: AttachmentId,
        quote: String,
        note: String,
    ): AttachmentAnnotationId? {
        require(quote.isNotEmpty()) { "an annotation needs a quote to point at" }
        val range =
            TextRange(
                attachmentId = attachmentId,
                start = 0,
                end = quote.length,
                quote = quote,
            )
        // The note the file already carries is the note of the same text at
        // the same anchor: the same text at another anchor is another note,
        // and the seed's own note is then still missing.
        if (annotations.watchForAttachment(attachmentId).first().any { isTheNoteTheSeedWrote(it, range, note) }) {
            return null
        }
        // The note is written under the same guard as the rest of the content:
        // a write that is cut short after the row was committed leaves a note
        // behind, and only the write that named the note knows which one it is.
        var landed = false
        var failure: Throwable? = null
        try {
            // A cancellation is a failure of the seed like any other: it is
            // kept, so the take-back can add its own failures to it, and it is
            // thrown on, so the caller still sees the very cancellation.
            val written =
                capturingCancellation(onCancellation = { failure = it }) {
                    runCatchingCancellable { annotations.create(range, note).getOrThrow() }
                }
            if (written.isFailure) {
                failure = written.exceptionOrNull()
                // The failure of the write is the seed's failure, and it is
                // raised as it was raised: the seed says what went wrong, not
                // that something went wrong.
                written.getOrThrow()
            } else {
                landed = true
            }
            return written.getOrThrow().id
        } finally {
            if (!landed) {
                takeBackTheNote(attachmentId, range, note, failure)
            }
        }
    }

    /**
     * Takes away the note this call wrote, when the write did not land.
     *
     * The note is found by what it says and where it points at: a write that
     * was cut short after the row was committed leaves the note the seed
     * wrote, and the note the account wrote is at another anchor or says
     * something else — a note the account wrote is the account's.
     *
     * The failure that stopped the seed is the one the caller has to see, so a
     * take-back that fails is added to it rather than raised on its own.
     */
    private suspend fun takeBackTheNote(
        attachmentId: AttachmentId,
        range: TextRange,
        note: String,
        error: Throwable?,
    ) {
        withContext(NonCancellable) {
            val written =
                annotations
                    .watchForAttachment(attachmentId)
                    .first()
                    .firstOrNull { isTheNoteTheSeedWrote(it, range, note) } ?: return@withContext
            annotations.delete(written.id).onFailure { failure -> error?.addSuppressed(failure) }
        }
    }

    /**
     * Whether the note is the one this call writes.
     *
     * A note is identified by its text and by the span of the file it points
     * at: the same text at another anchor is another note, and the production
     * model keeps both. So the seed's note and the note the account wrote are
     * the same note only when both the text and the anchor agree — which is
     * the one rule the check for an existing note and the take-back of a note
     * this call wrote both go by.
     */
    private fun isTheNoteTheSeedWrote(
        candidate: AttachmentAnnotation,
        range: TextRange,
        note: String,
    ): Boolean =
        candidate.note == note &&
            candidate.range.start == range.start &&
            candidate.range.end == range.end &&
            candidate.range.quote == range.quote

    /**
     * Puts the row of the attachment back the way the account had it.
     *
     * The row is read first, because the take-back has to tell three rows from
     * one another: the row the account had, the row the seed wrote, and a row
     * that is not there at all. A row that holds what the seed wrote is the
     * row the seed made — it is taken away, or the account's row is put back
     * over it. A row that holds what the account had is left alone: the write
     * never landed, and the account's row is as it was.
     *
     * The failure that stopped the seed is the one the caller has to see, so a
     * take-back that fails is added to it rather than raised on its own.
     */
    private suspend fun reconcileTheRow(
        id: AttachmentId,
        previous: Attachment?,
        written: Attachment,
        error: Throwable?,
        lockPaths: Boolean,
    ) {
        withContext(NonCancellable) {
            val current = attachments.get(id) ?: return@withContext
            if (!isTheRowTheSeedWrote(current, written)) return@withContext
            if (previous != null) {
                createAttachment(previous, lockPaths).onFailure { failure -> error?.addSuppressed(failure) }
            } else {
                attachments.delete(id).onFailure { failure -> error?.addSuppressed(failure) }
            }
        }
    }

    /**
     * Whether the row holds what this write wrote.
     *
     * The moment of the change, the path of the file and the checksum of its
     * bytes are what the seed wrote: a row that holds all three is the row the
     * seed wrote, and a row that does not is the account's.
     *
     * The moments are compared in the precision the store keeps them in. A
     * moment finer than a millisecond does not survive the write: the row
     * comes back with the millisecond it was stored as, and a comparison that
     * asked for the finer one would never match - the take-back would decide
     * that the row it wrote was somebody else's, and leave it behind pointing
     * at a file that is not there.
     */
    private fun isTheRowTheSeedWrote(
        current: Attachment,
        written: Attachment,
    ): Boolean =
        current.updatedAt.toEpochMilliseconds() == written.updatedAt.toEpochMilliseconds() &&
            current.localPath == written.localPath &&
            current.checksum == written.checksum

    /**
     * Takes back what a call to [writeTextAttachment] made.
     *
     * The row comes first and the file after: the row is what says the file
     * exists, so a row that points at a file that is not there is worse than a
     * file that is not there. A row the account had is put back the way it was
     * - the content it held and the moment it was made - and a row this call
     * made is taken away.
     *
     * The file is put back the way the account had it: the copy the write kept
     * of it is moved over the file the seed wrote, and a file the seed made is
     * taken away.
     *
     * The failure that stopped the seed is the one the caller has to see, so a
     * take-back that fails is added to it rather than raised on its own.
     */
    suspend fun giveBack(
        write: SeedAttachmentWrite,
        error: Throwable?,
    ) {
        withContext(NonCancellable) {
            AttachmentStorage.pathLock.withLock {
                val previous = write.previous
                if (previous != null) {
                    createAttachment(previous, lockPaths = false)
                        .onFailure { failure -> error?.addSuppressed(failure) }
                } else {
                    attachments.delete(write.id).onFailure { failure -> error?.addSuppressed(failure) }
                }
                giveBackTheFile(write.backup, write.path, error, lockPaths = false)
            }
        }
    }

    /**
     * Takes away the copy of the file the account had.
     *
     * The write landed, so the file on the disk is the one the row describes
     * and the copy is litter. A copy that cannot be taken away is reported and
     * not thrown: the write has already landed, and there is nothing the
     * caller can do about a file it cannot remove.
     */
    suspend fun releaseTheCopy(
        write: SeedAttachmentWrite,
        error: Throwable?,
    ) {
        releaseTheCopy(write.backup, error)
        // The file the row pointed at before this write, when this write did
        // not write over it: the row points at the new file now, and a file
        // nothing points at is litter. A file that cannot be taken away is
        // reported and not thrown - the write has already landed.
        write.stale?.let { path ->
            AttachmentStorage.pathLock.withLock { storage.deleteFile(path) }.onFailure { failure ->
                error?.addSuppressed(failure)
                log.w(failure) { "The file the row pointed at, $path, was not taken away" }
            }
        }
    }

    /**
     * The copy of the file the account already had, or null when it had none.
     *
     * The copy is taken before the file is written, and it is a copy of the
     * bytes as they are now - a copy of a file that was already replaced is a
     * copy of nothing.
     */
    private suspend fun copyOfTheFileTheAccountHad(
        taskId: String,
        id: String,
        extension: String,
        target: String,
        lockPaths: Boolean = true,
    ): Result<String?> =
        withPathLock(lockPaths) {
            if (!storage.fileExists(target)) {
                Result.success(null)
            } else {
                val path = storage.scratchPathFor(taskId, id, extension, nextId())
                storage.copyFile(target, path).map { copied -> if (copied) path else null }
            }
        }

    /**
     * Puts the file back the way the account had it.
     *
     * A file the account had is replaced by the copy that was kept of it; a
     * file the seed made is taken away. A file that cannot be given back is
     * reported and added to the failure that stopped the seed: the failure
     * that matters is the one the caller has to see, and the give-back that
     * did not work is information about it.
     */
    private suspend fun giveBackTheFile(
        backup: String?,
        path: String,
        error: Throwable?,
        lockPaths: Boolean = true,
    ) {
        withContext(NonCancellable) {
            if (backup == null) {
                withPathLock(lockPaths) { storage.deleteFile(path) }.onFailure { failure ->
                    error?.addSuppressed(failure)
                    log.w(failure) { "The file the seed wrote at $path was not taken away" }
                }
            } else {
                withPathLock(lockPaths) { storage.moveFile(backup, path) }.onFailure { failure ->
                    error?.addSuppressed(failure)
                    log.w(failure) { "The file at $path was not put back the way the account had it" }
                }
            }
        }
    }

    /**
     * Takes away the copy of the file the account had.
     *
     * The write landed, so the file on the disk is the one the row describes
     * and the copy is litter. A copy that cannot be taken away is reported and
     * not thrown: the write has already landed, and there is nothing the
     * caller can do about a file it cannot remove.
     */
    private suspend fun releaseTheCopy(
        backup: String?,
        error: Throwable?,
        lockPaths: Boolean = true,
    ) {
        if (backup == null) return
        withContext(NonCancellable) {
            withPathLock(lockPaths) { storage.deleteFile(backup) }.onFailure { failure ->
                error?.addSuppressed(failure)
                log.w(failure) { "The copy of the file at $backup was not taken away" }
            }
        }
    }

    private suspend fun createAttachment(
        attachment: Attachment,
        lockPaths: Boolean,
    ): Result<Attachment> =
        if (lockPaths) {
            attachments.create(attachment)
        } else {
            attachments.createAssumingPathLock(attachment)
        }

    private suspend fun <T> withPathLock(
        lockPaths: Boolean,
        block: suspend () -> T,
    ): T = if (lockPaths) AttachmentStorage.pathLock.withLock { block() } else block()

    private companion object {
        /** The extension of a file name that carries none. */
        const val DEFAULT_EXTENSION = "txt"

        /** The MIME type of a file the seed wrote and the app has no type for. */
        const val TEXT_PLAIN = "text/plain"

        /**
         * The extension the file is stored under.
         *
         * The row's own path wins: the seed writes over the file the row
         * points at. A row that has no file - an attachment of the app's own
         * making, or one whose bytes are gone - is written under the extension
         * its name says.
         */
        fun extensionOf(
            localPath: String?,
            fileName: String,
        ): String =
            localPath
                ?.substringAfterLast('.', "")
                ?.takeIf { it.isNotEmpty() }
                ?: (MimeTypes.extensionOf(fileName) ?: DEFAULT_EXTENSION)

        /**
         * The MIME type of [fileName] - the type of what the seed writes.
         *
         * The seed writes text, so the row says text: the registry is the
         * app's own ([MimeTypes]), and a name it knows is typed the way the
         * app types it - as long as that type is a text type. A name the app
         * does not know is a text file here, and a name it knows as an image
         * or as a document is refused before the file is written: a text
         * under such a name is a file the app cannot open.
         */
        fun mimeTypeOf(fileName: String): String {
            val extension = MimeTypes.extensionOf(fileName) ?: DEFAULT_EXTENSION
            val mime = MimeTypes.fromExtension(extension)
            return if (mime.startsWith("text/")) mime else TEXT_PLAIN
        }
    }
}

/**
 * What a call to [SeedAttachmentWriter.writeTextAttachment] made, and what it
 * can take back.
 *
 * The four things it holds are what the write touched: the row it filed the
 * file under, the file it wrote, the row as it was before the write, and the
 * copy of the file the account had. A row that was not there before is null in
 * [previous], and a file that was not there before is null in [backup].
 */
internal class SeedAttachmentWrite(
    /** The row the file is filed under. */
    val id: AttachmentId,
    /** The file the write wrote. */
    val path: String,
    /** The row as it was before the write, or null when the write made it. */
    val previous: Attachment?,
    /** The copy of the file the account had, or null when it had none. */
    val backup: String?,
    /**
     * The file the row pointed at before this write, when this write did not
     * write over it - null when there was none, or when it is the file the
     * write replaced.
     */
    val stale: String?,
)
