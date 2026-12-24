package com.singularity.todo.core.backup

import com.singularity.todo.core.attachments.AttachmentDao
import com.singularity.todo.core.attachments.annotation.AttachmentAnnotationDao
import com.singularity.todo.core.database.AgendaViewDao
import com.singularity.todo.core.database.ChecklistDao
import com.singularity.todo.core.database.NoteDao
import com.singularity.todo.core.database.ProfileDao
import com.singularity.todo.core.database.ProjectDao
import com.singularity.todo.core.database.ProjectInheritedTagGroupDao
import com.singularity.todo.core.database.ProjectReminderDao
import com.singularity.todo.core.database.ReadSnapshot
import com.singularity.todo.core.database.ReminderDao
import com.singularity.todo.core.database.SavedSearchDao
import com.singularity.todo.core.database.TagDao
import com.singularity.todo.core.database.TagGroupDao
import com.singularity.todo.core.database.TaskDao
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.files.FileSystem
import com.singularity.todo.core.ids.nextId
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.feature.ai.chat.data.ChatConversationDao
import com.singularity.todo.feature.ai.chat.data.ChatMessageDao
import com.singularity.todo.feature.timetracking.data.TimeEntryDao
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.time.Clock

/**
 * Writes an archive.
 *
 * The repository's half of the contract with the exporter: it asks for an archive at a
 * path and gets a result. The port exists so the repository can be tested without the
 * exporter's twenty-odd database dependencies — a repository that cannot be tested is a
 * repository whose decisions nobody checks.
 */
interface ArchiveExporter {
    /** Writes the archive described by [options]. */
    suspend fun export(options: ExportOptions): Result<BackupResult>
}

class BackupExporter(
    private val taskDao: TaskDao,
    private val noteDao: NoteDao,
    private val projectDao: ProjectDao,
    private val tagDao: TagDao,
    private val reminderDao: ReminderDao,
    private val projectReminderDao: ProjectReminderDao,
    private val checklistDao: ChecklistDao,
    private val tagGroupDao: TagGroupDao,
    private val projectTagGroupDao: ProjectInheritedTagGroupDao,
    private val savedSearchDao: SavedSearchDao,
    private val timeEntryDao: TimeEntryDao,
    private val profileDao: ProfileDao,
    private val attachmentDao: AttachmentDao,
    private val annotationDao: AttachmentAnnotationDao,
    private val agendaViewDao: AgendaViewDao,
    private val chatConversationDao: ChatConversationDao,
    private val chatMessageDao: ChatMessageDao,
    private val snapshot: ReadSnapshot,
    private val codec: BackupCodec,
    private val clock: Clock,
    private val fs: FileSystem,
    /**
     * Where the backup keeps its own bookkeeping.
     *
     * The export writes the change that follows the snapshot, and the bookkeeping
     * is what tells it what the last export's rows looked like — so the next
     * export can say what changed. It is the backup's own state and nobody
     * else's: see [BackupCursorStore].
     */
    private val cursors: BackupCursorStore,
    private val backupDir: String,
) : ArchiveExporter {
    /**
     * The entry the payload of an export is written in.
     *
     * The payload of a new archive is Protobuf, and it goes into the entry of
     * the layout that carries it: `payload.pb`. The name of the entry says what
     * the bytes are, the way `payload.json` said it before — and the manifest
     * says it too, and is what the reader is routed by.
     */
    private val payloadEntryName = BackupFormat.payloadEntryFor(BackupPayloadEncoding.PROTOBUF)

    override suspend fun export(options: ExportOptions): Result<BackupResult> =
        runCatchingCancellable {
            val now = clock.now().toEpochMilliseconds()
            val userId = options.userId ?: throw IllegalStateException("userId required")
            val ownerId = (options.ownerId ?: options.ownerUserId)?.value

            // 1. Read the account — every row of it, in one snapshot.
            //
            // The archive used to read its tables one after another, each on
            // its own, and only the transcript in a transaction: the archive
            // was a picture of twenty moments, and a link read after the row
            // it names could name a row the archive does not carry. The reads
            // now share one transaction, so the archive is a picture of one
            // moment of the account. See [ReadSnapshot] for what the
            // transaction does and does not promise.
            //
            // The transaction covers the reads and nothing else: the copying
            // of the attachment files and the writing of the archive happen
            // outside it, so a slow disk does not hold the account's state.
            val payload = snapshot.read { readAccount(userId.value, ownerId) }

            // 2. The payload must hold together before it is published.
            //
            // A link that names a row the archive does not carry is a row the
            // restore cannot put anywhere, and the restore would write it
            // without saying so. The export refuses the archive instead: the
            // previous archive stays where it is, and the person is told.
            val problems = BackupPayloadConsistency.problems(payload)
            if (problems.isNotEmpty()) {
                throw BackupPayloadError.InconsistentSnapshot(problems)
            }

            // 3. Serialize payload
            //
            // The payload is written in Protobuf: the bytes are the mirror of
            // the rows in `backup.proto`, and the manifest says so, so the
            // reader is routed by that name and never by what the bytes look
            // like.
            val payloadBytes = BackupPayloadProtobuf.encode(payload)

            // 4. Build manifest
            val manifest =
                BackupDomain.buildManifest(
                    appVersion = options.appVersion,
                    nowEpochMillis = now,
                    userId = userId,
                    payloadBytes = payloadBytes,
                    counts = BackupDomain.countsOf(payload),
                    payloadEncoding = BackupPayloadEncoding.PROTOBUF,
                )
            val manifestBytes =
                StableJson
                    .encodeToString(BackupManifest.serializer(), manifest)
                    .encodeToByteArray()

            // 5. Point at the attachment files
            //
            // Paths, not bytes: the codec copies each file into the zip in pieces,
            // so an attachment is never whole in memory here — reading it with
            // `fs.readBytes` would be the one place the account's largest files
            // are held at once.
            val attachmentEntries = mutableListOf<Pair<String, String>>()

            if (options.includeAttachments) {
                for (att in payload.attachments) {
                    val path = att.localPath
                    if (path != null) {
                        attachmentEntries.add("${att.id}.dat" to path)
                    }
                }
            }

            // The bytes of the attachment files and the bytes the rows
            // describe are read at two different moments: the rows in the
            // snapshot, the files after it. A file that was rewritten in
            // between carries bytes its row does not describe, and the
            // archive would hold a row and a file that disagree — an archive
            // that restores without the attachments it says it has.
            //
            // So the copy is watched, and the archive is refused when the
            // bytes that went into it are not the bytes the rows name. The
            // refusal happens while the archive is still being written, so
            // nothing is published and the archive that was there before
            // stays there.
            // Only the files that are actually copied are expected: an export
            // without attachments copies none, and expects nothing of them.
            val copiedPaths = attachmentEntries.mapTo(mutableSetOf()) { it.second }
            val expectations =
                BackupPayloadConsistency.attachmentExpectations(payload).filterKeys { it in copiedPaths }
            val copied = mutableMapOf<String, CopiedFileDigest>()
            val digesting =
                DigestingFileSystem(fs) { path, digest ->
                    copied[path] = digest
                    val problems =
                        expectations[path].orEmpty().mapNotNull { expectation ->
                            BackupPayloadConsistency.attachmentProblem(expectation, digest)
                        }
                    if (problems.isNotEmpty()) {
                        throw BackupPayloadError.InconsistentSnapshot(problems)
                    }
                }

            // 6. Write the archive, then publish it.
            //
            // Two kinds of destination, two kinds of promise — and the
            // difference is the destination's own, not the archive's.
            //
            // A **file** on the device's own disk is written under a temporary
            // sibling and moved over the destination only once it is whole.
            // The destination is then either the old archive or the new one,
            // never half of each other. An export that fails half way — an
            // attachment that is not on the disk, a disk that fills up — used to
            // leave the destination file behind, and the next scheduled push
            // uploads exactly that file: it is the newest one in the directory,
            // and it is not a backup.
            //
            // A **document** in somebody else's provider has no sibling to write
            // beside it and no rename to make. There the archive is built in
            // the app's own storage, checked there, and only then copied into
            // the document — a document that is new. The copy into a provider's
            // document is not atomic, and nobody pretends it is: what the
            // staging buys is that the archive is whole, and checked, before
            // the document is touched at all.
            val byteSize =
                if (isDocumentDestination(options.destPath)) {
                    publishToDocument(
                        options,
                        manifestBytes,
                        payloadBytes,
                        attachmentEntries,
                        expectations,
                        copied,
                        digesting,
                    )
                } else {
                    publishToFile(
                        options,
                        manifestBytes,
                        payloadBytes,
                        attachmentEntries,
                        expectations,
                        copied,
                        digesting,
                    )
                }

            // The change that follows this snapshot.
            //
            // It is written after the snapshot, never before: the bookkeeping says
            // what the last export's rows looked like, and it may only say that
            // once the snapshot the change follows is on the disk. An export that
            // failed half way through leaves the chain where it was, and the next
            // export carries the change again — which costs a few rows and is
            // wrong in no direction.
            if (isAppResolvedDestination(options.destPath)) {
                writeChange(options, payload, now)
            }

            BackupResult(
                manifest = manifest,
                destPath = options.destPath,
                byteSize = byteSize,
            )
        }

    /**
     * The archive goes to a file on the device's own disk.
     *
     * The archive is written under a temporary sibling and moved over the
     * destination only once it is whole, so the destination is either the old
     * archive or the new one — never half of each other. The temporary file is
     * deleted on every path, the failure and the cancellation alike.
     *
     * @return the size of the published archive.
     */
    private suspend fun publishToFile(
        options: ExportOptions,
        manifestBytes: ByteArray,
        payloadBytes: ByteArray,
        attachmentEntries: List<Pair<String, String>>,
        expectations: Map<String, List<AttachmentBytesExpectation>>,
        copied: Map<String, CopiedFileDigest>,
        digesting: FileSystem,
    ): Long {
        val temporary = "${options.destPath}$TEMPORARY_SUFFIX"
        try {
            codec
                .export(
                    manifestBytes,
                    payloadBytes,
                    payloadEntryName,
                    attachmentEntries,
                    temporary,
                    digesting,
                ).getOrThrow()
            // A file that was not read to its end has no digest, and a
            // file whose bytes were never verified must not go into an
            // archive that says it holds the file.
            refuseAFileThatWasNotRead(expectations, copied)
            fs.move(temporary, options.destPath)
        } finally {
            // A temporary file that did not become the archive is litter,
            // and litter in the backup directory is a file the person may
            // see. The cleanup happens even when the export was
            // cancelled: `NonCancellable` keeps the deletion from being
            // cut short by the very cancellation that is being handled.
            withContext(NonCancellable) {
                runCatchingCancellable { fs.delete(temporary) }
            }
        }

        // The archive's size is asked of the filesystem, not read back out of
        // it: `fs.readBytes` here would load the whole archive into memory a
        // second time, which is the cost the streaming encoder exists to avoid.
        return fs.stat(options.destPath)?.sizeBytes
            ?: throw BackupStorageError.FileNotFound(options.destPath)
    }

    /**
     * The archive goes to a document in somebody else's provider.
     *
     * ## What happens, in this order
     *
     * 1. The archive is built in the app's own storage, under a unique name,
     *    and the copied attachments are checked there. A failure here touches
     *    the document not at all.
     * 2. The destination is checked: a document that already holds bytes is a
     *    document somebody else wrote, and the export publishes into a **new**
     *    document — never over one that is there. The question is asked just
     *    before the publication, so the document is untouched until the
     *    archive is whole, and the answer is fresh.
     * 3. The staged archive is copied into the document, in pieces.
     * 4. The staged file is deleted, on every path.
     *
     * ## What this does not promise
     *
     * The copy into a provider's document is not atomic: the provider decides
     * what a write means, and a copy that dies half way can leave half an
     * archive in the document. What the staging buys is that the archive is
     * whole, and checked, before the document is opened for writing — and that
     * a document which was there before is never the one that is written.
     *
     * @return the size of the published archive.
     */
    private suspend fun publishToDocument(
        options: ExportOptions,
        manifestBytes: ByteArray,
        payloadBytes: ByteArray,
        attachmentEntries: List<Pair<String, String>>,
        expectations: Map<String, List<AttachmentBytesExpectation>>,
        copied: Map<String, CopiedFileDigest>,
        digesting: FileSystem,
    ): Long {
        val staging = stagingPath()
        try {
            codec
                .export(
                    manifestBytes,
                    payloadBytes,
                    payloadEntryName,
                    attachmentEntries,
                    staging,
                    digesting,
                ).getOrThrow()
            // The refusal happens while the archive is still in the app's own
            // storage: the document is not opened, and nothing is published.
            refuseAFileThatWasNotRead(expectations, copied)
            val byteSize =
                fs.stat(staging)?.sizeBytes
                    ?: throw BackupStorageError.FileNotFound(staging)
            // The URI alone does not prove that a document is new: the
            // provider does. A document that already holds bytes is
            // somebody's file, and the export says so instead of
            // overwriting it.
            //
            // The question is asked here, after the archive is whole and
            // checked and just before the document is opened: until then the
            // document is not touched at all, and the answer is fresh — the
            // document may have been filled by somebody else while the
            // archive was being built.
            refuseADocumentThatAlreadyHoldsBytes(options.destPath)
            publishStagedArchive(staging, options.destPath)
            return byteSize
        } finally {
            // The staged archive is litter once it has been published, and
            // it is litter when the export failed too. The cleanup happens
            // even when the export was cancelled: `NonCancellable` keeps the
            // deletion from being cut short by the very cancellation that is
            // being handled.
            withContext(NonCancellable) {
                runCatchingCancellable { fs.delete(staging) }
            }
        }
    }

    /**
     * The staged archive goes into the document, in pieces.
     *
     * The bytes are copied from the staged file to the document through the
     * filesystem's own streams: the archive is never whole in memory, on
     * either side of the copy.
     *
     * A copy that fails leaves the document half written. The document was
     * new, so it is deleted when the provider lets it be deleted — and when it
     * does not, the partial document stays, and the export still fails with
     * the failure that actually happened: a cleanup that fails never replaces
     * the reason the export failed.
     *
     * The close is part of the copy: the last piece of the archive is still
     * in the provider's buffer until the stream is closed, so a close that
     * failed is a failure of the export — the document may hold a truncated
     * archive, and the export says so instead of reporting a success that is
     * not there. A close that fails while the copy already failed does not
     * replace the failure that made the copy fail.
     *
     * The copy is cancellable: the person's cancel is checked between two
     * chunks and once more after the last write, so a cancelled export does
     * not go on writing the archive into a document nobody is waiting for
     * anymore. A cancelled copy leaves the publication unfinished — the
     * document is half written — so the document is taken away when the
     * provider lets it go, and the cancellation is what the export reports.
     */
    private suspend fun publishStagedArchive(
        staging: String,
        destination: String,
    ) {
        // Whether the document was opened for writing, and whether the copy of
        // the archive into it finished: a document that was never opened is
        // not half written, and a document that is not ours must not be taken
        // away.
        var opened = false
        var copied = false
        // The failure of the close that makes the bytes real. It is kept here
        // and raised after the cleanup, so that it neither masks a failure
        // that already happened nor is lost: a close that failed means the
        // document may hold a truncated archive, and the export must not say
        // "Backup created" about that.
        var closeFailure: Throwable? = null
        try {
            val source = fs.openRead(staging)
            try {
                val out = fs.openWrite(destination)
                opened = true
                try {
                    val buffer = ByteArray(COPY_CHUNK_BYTES)
                    while (true) {
                        // The copy is a long operation in somebody else's
                        // storage, and the person's cancel has to land
                        // between two chunks — not after the whole archive
                        // has been written into the document.
                        currentCoroutineContext().ensureActive()
                        val read = source.read(buffer, 0, buffer.size)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                    }
                    // The archive is whole in the stream, but not in the
                    // provider's storage yet: the cancel is checked once
                    // more, before the copy counts as finished.
                    currentCoroutineContext().ensureActive()
                } finally {
                    // Closing is what makes the bytes real: the last piece of
                    // the archive is still in the provider's buffer until the
                    // stream is closed. The stream is closed even when the
                    // copy failed: the provider holds the document open until
                    // it is, and a document that is still open cannot be taken
                    // away.
                    closeFailure = runCatchingCancellable { out.close() }.exceptionOrNull()
                }
                // The copy is finished and the stream is closed — only now
                // is the publication a publication. A cancel that landed
                // after the last write still fails the export, and the
                // document it wrote into is still taken away: an export
                // that was cancelled must not leave a document behind that
                // nobody was told about.
                currentCoroutineContext().ensureActive()
                // A close that failed means the archive may be truncated:
                // the copy is not finished, whatever the loop said.
                copied = closeFailure == null
            } finally {
                runCatchingCancellable { source.close() }
            }
        } finally {
            // The document was new, and the copy left it half written: it is
            // closed by now, so the provider can be asked to take it away.
            // The cleanup happens on the cancelled copy too — the finally
            // block runs on the way out — and it never replaces the failure
            // that made the copy fail.
            if (opened && !copied) {
                removeTheHalfWrittenDocument(destination)
            }
        }
        // A close that failed is the export's failure: the export does not
        // report a success about a document that may hold half an archive.
        closeFailure?.let { throw it }
    }

    /**
     * The half-written document, taken away if the provider lets it go.
     *
     * The document was written into by this export, and the copy left it half
     * written. It is closed by now, so the provider can be asked to take it
     * away; the one that does not let it go leaves it where it is — the export
     * does not promise a cleanup the provider does not support, and the
     * failure of the cleanup does not replace the failure of the copy.
     *
     * A document this export never opened is not taken away: the export does
     * not know whether it made that document or found it there, and a document
     * it did not touch is not its to delete. A document it did open, it also
     * emptied — and an emptied document is worse than a half-written one.
     */
    private suspend fun removeTheHalfWrittenDocument(destination: String) {
        runCatchingCancellable {
            withContext(NonCancellable) { fs.delete(destination) }
        }
    }

    /**
     * The file the archive is built in before it is published to a document.
     *
     * It lives in the app's own storage, under a name of its own: two exports
     * at the same time, or an export that is retried, must not write into the
     * same staged file. The name is not a `.zip`, so the scan of the backup
     * directory — which looks for archives — never sees it.
     */
    private fun stagingPath(): String = "$backupDir/$STAGING_DIR/${nextId()}$TEMPORARY_SUFFIX"

    /**
     * The refusal for a destination that already holds bytes.
     *
     * The document the export is given is supposed to be a new one — the
     * create-document flow makes it, and a name that is taken becomes another
     * document rather than a replacement. The URI cannot prove that, so the
     * provider is asked: a document that already holds bytes is somebody's
     * file, and this export does not write into it.
     *
     * The check has two pieces of evidence, because one is not enough: the
     * size the provider reports, and the bytes the document yields. A
     * provider that does not report a size answers 0 for a document it knows
     * nothing about — and 0 is what an empty document answers too — so the
     * document's own bytes are what a size-less provider is asked for.
     *
     * An **empty** document is the limit of what the platform can say: a
     * provider does not tell a document that was just created from a document
     * that was there before and happened to be empty, so the export cannot
     * tell them apart. What makes the document new is the flow that made it
     * — the create-document dialog — and this check is the second line of
     * defence, not the first.
     *
     * The question is asked just before the publication: until then the
     * document is not touched at all, and the answer is fresh — the document
     * may have been filled by somebody else while the archive was being
     * built. The document is only read here; it is never written.
     */
    private suspend fun refuseADocumentThatAlreadyHoldsBytes(destination: String) {
        // The provider's answer about the size is the first evidence: a
        // document that already holds bytes is somebody's file.
        val size = fs.stat(destination)?.sizeBytes
        if (size != null && size > 0L) {
            throw BackupStorageError.DestinationNotEmpty(destination)
        }
        // A provider that does not report a size answers 0 for a document it
        // knows nothing about — and 0 is what an empty document answers too.
        // The document's own bytes are the second evidence: a document that
        // yields a byte holds bytes, whatever the provider said about its
        // size. Without it, the export would open a document that holds an
        // archive and truncate it — the one thing it must never do, and the
        // one thing the read prevents as far as the provider lets it.
        if (theDocumentHoldsAByte(destination)) {
            throw BackupStorageError.DestinationNotEmpty(destination)
        }
    }

    /**
     * Whether the document yields at least one byte.
     *
     * A provider that will not let the document be read cannot be asked at
     * all, and the answer it gives is the answer of the create-document flow:
     * the document is new. The export does not fail on a provider it cannot
     * question — it fails on a document it can see holding bytes.
     *
     * That is the hole in the check, and it is named rather than hidden: a
     * provider that reports no size **and** refuses to let the document be
     * read gives the export no evidence at all, and such a document is
     * treated as empty — and opened for writing with a truncating mode. It
     * is truncated. Failing closed instead would break every provider that
     * cannot hand out an empty document for reading, and an export that
     * always fails is not an export.
     */
    private fun theDocumentHoldsAByte(destination: String): Boolean =
        runCatchingCancellable {
            val source = fs.openRead(destination)
            try {
                val buffer = ByteArray(1)
                // A source that answers 0 for a one-byte read has not said
                // that the document is empty — the project's own `ByteSource`
                // allows a short read that is not the end of the stream. Only
                // a byte that was really read is a byte the document holds.
                source.read(buffer, 0, 1) > 0
            } finally {
                runCatchingCancellable { source.close() }
            }
        }.getOrDefault(false)

    /**
     * The account's rows, read in one snapshot, and the archive they make.
     *
     * ## What is in here
     *
     * Every table the archive carries, read inside one read transaction, and
     * the payload they make. The transaction is the contract: the archive is
     * a picture of one moment of the account, not of twenty.
     *
     * ## The transcript
     *
     * The two tables of the transcript are read together, and the transcript
     * is checked before it is written: a message whose conversation is not
     * among the conversations of this profile has nowhere to hang off, and an
     * archive that carries it cannot be restored.
     *
     * ## The links
     *
     * The links are checked before the archive is written — see
     * [BackupPayloadConsistency].
     */
    private suspend fun readAccount(
        userId: String,
        ownerId: String?,
    ): BackupPayload {
        val tasks = taskDao.listAllForUser(userId)
        val notes = noteDao.listAllForUser(userId)
        val projects = projectDao.listAllForUser(userId)
        val tags = tagDao.listAllForUser(userId)
        val attachments = attachmentDao.listAllForUser(userId)
        val annotations = annotationDao.listAllForUser(userId)
        val taskDeps = taskDao.listAllDependenciesForUser(userId)
        val taskTagRefs = taskDao.listAllTagsForUser(userId)
        val agendaViews = agendaViewDao.listAllForUser(userId)
        val taskReminders = reminderDao.listAllForUser(userId)
        val projectReminders = projectReminderDao.listAllForUser(userId)
        val checklistItems = checklistDao.listAllForUser(userId)
        val tagGroups = tagGroupDao.listAllForUser(userId)
        val projectTagGroups = projectTagGroupDao.listAllForUser(userId)
        val savedSearches = savedSearchDao.listAllForUser(userId)
        val timeEntries = timeEntryDao.listAllForUser(userId)
        // The built-in chat transcript: the messages, and the conversations
        // they hang off. The two are read together, on purpose: a message
        // hangs off a conversation by a foreign key, and that key checks the
        // id and not the owner.
        val chatMessages = chatMessageDao.listAllForUser(userId)
        val chatConversations = chatConversationDao.listAllForUser(userId)
        val profiles = if (ownerId != null) profileDao.listOwnedBy(ownerId) else profileDao.listAll()

        // The transcript is checked before it is written: a message whose
        // conversation is not among the conversations of this profile has
        // nowhere to hang off, and an archive that carries it cannot be
        // restored. The export says so instead of writing an archive that
        // lies about what it holds.
        val conversationIds = chatConversations.mapTo(HashSet()) { it.id }
        val misplaced = chatMessages.firstOrNull { it.conversationId !in conversationIds }
        if (misplaced != null) {
            throw BackupPayloadError.InvalidChatTranscript(
                "the message '${misplaced.id}' hangs off the conversation " +
                    "'${misplaced.conversationId}', which the account does not hold",
            )
        }

        // Tables without a defined query order are sets of keyed rows. Order
        // them by key before encoding; explicit row positions remain in the DTOs.
        val payload =
            BackupPayload(
                schemaVersion = BackupFormat.json_schema_version,
                tasks = tasks.sortedBy { it.id }.map { it.toDto() },
                notes = notes.sortedBy { it.id }.map { it.toDto() },
                projects = projects.sortedBy { it.id }.map { it.toDto() },
                tags = tags.sortedBy { it.id }.map { it.toDto() },
                attachments = attachments.sortedBy { it.id }.map { it.toDto() },
                attachmentAnnotations = annotations.sortedBy { it.id }.map { it.toDto() },
                taskTags = taskTagRefs.sortedWith(compareBy({ it.taskId }, { it.tagId })).map { it.toDto() },
                taskDependencies =
                    taskDeps
                        .sortedWith(
                            compareBy({ it.taskId }, { it.dependsOnTaskId }, { it.verb }),
                        ).map { it.toDto() },
                agendaViews = agendaViews.sortedBy { it.id }.map { it.toDto() },
                taskReminders = taskReminders.sortedBy { it.id }.map { it.toDto() },
                projectReminders = projectReminders.sortedBy { it.id }.map { it.toDto() },
                checklistItems = checklistItems.sortedBy { it.id }.map { it.toDto() },
                tagGroups = tagGroups.sortedBy { it.id }.map { it.toDto() },
                projectTagGroups =
                    projectTagGroups
                        .sortedWith(
                            compareBy({ it.projectId }, { it.tagGroupId }),
                        ).map { it.toDto() },
                savedSearches = savedSearches.sortedBy { it.id }.map { it.toDto() },
                timeEntries = timeEntries.sortedBy { it.id }.map { it.toDto() },
                profiles = profiles.sortedWith(compareBy({ it.createdAt }, { it.id })).map { it.toDto() },
                chatConversations =
                    chatConversations
                        .map {
                            it.toDto()
                        }.sortedWith(
                            compareByDescending<ChatConversationDto> {
                                it.updatedAt
                            }.thenByDescending { it.createdAt }.thenBy { it.id },
                        ),
                chatMessages = chatMessages.map { it.toDto() },
            )
        return payload
    }

    /**
     * Writes the change that follows the snapshot, and records where the backup
     * stands.
     *
     * ## What it writes
     *
     * The rows that changed — the new ones and the ones whose content changed —
     * together with the rows that are gone, as a [BackupDelta] beside the
     * snapshot. Whether there is a change to write is decided by the **row
     * index**: the rows this export found against the rows the last export
     * recorded. That comparison is the only one that sees a removal, because a
     * change that only removes rows carries no rows of its own. When the change
     * cannot be carried that way, **nothing** is written and the chain starts
     * again from this snapshot: an attachment carries bytes that an entry does
     * not.
     *
     * ## When the chain starts again
     *
     * A chain that only grows is a restore that gets slower every time it runs,
     * so the chain is bounded — by the number of changes and by their size — and
     * the export that passes the bound writes a fresh base instead. The old chain
     * is the previous archive: it is still on the device, and it is still a
     * backup.
     */
    private suspend fun writeChange(
        options: ExportOptions,
        payload: BackupPayload,
        now: Long,
    ) {
        val state = cursors.load(options.userId!!)
        val index = BackupRows.index(payload)
        val previous =
            state.rows.takeIf {
                it.isNotEmpty() && state.payloadSchemaVersion == BackupFormat.protobuf_schema_version
            }

        when (val plan = BackupDeltaPlanner.plan(previous, index, payload)) {
            is BackupDeltaPlan.FreshBase -> {
                restartChain(options, state, index, now)
            }

            is BackupDeltaPlan.Entry -> {
                // The question "is there anything to write?" is asked of the
                // row index, not of the payload. A change that only *removes*
                // rows carries no rows of its own — the payload's lists are all
                // empty and its `removals` are the whole of it — so a payload
                // that looks empty says nothing about whether the account
                // moved. The index remembers the rows the last export wrote,
                // removals included, and it is the one comparison that cannot
                // answer "nothing changed" for an account that lost a row.
                if (previous == index) {
                    // The rows are the rows the last export wrote: there is no
                    // change to write, and an empty entry would only make the
                    // chain longer than the account.
                    cursors.save(
                        options.userId!!,
                        state.copy(cursor = now, rows = index),
                    )
                } else {
                    writeEntry(options, state, index, now, plan.payload)
                }
            }
        }
    }

    /**
     * The change is written beside the snapshot, and the chain grows by one.
     *
     * When the chain has passed its bound, the change is taken back off the
     * disk and the snapshot becomes the base of a new chain: a chain that only
     * grows is a restore that gets slower every time it runs.
     */
    private suspend fun writeEntry(
        options: ExportOptions,
        state: BackupCursorState,
        index: BackupRowIndex,
        now: Long,
        payload: BackupPayload,
    ) {
        val delta =
            BackupDelta(
                schemaVersion = BackupFormat.json_schema_version,
                cursor = now,
                payload = payload,
            )
        val bytes = BackupPayloadProtobuf.encodeDelta(delta)
        val deltaPath = "${options.destPath}$DELTA_SUFFIX"
        // The change is written under a temporary name and moved over the real
        // one, like the snapshot: a failure half way leaves the previous change
        // and not half of the new one.
        val temporary = "$deltaPath$TEMPORARY_SUFFIX"
        try {
            fs.writeBytes(temporary, bytes)
            fs.move(temporary, deltaPath)
        } finally {
            // A temporary file that did not become the change is litter, and
            // litter in the backup directory is a file the person may see. The
            // cleanup happens even when the export was cancelled.
            withContext(NonCancellable) {
                runCatchingCancellable { fs.delete(temporary) }
            }
        }

        val entries =
            state.entries +
                BackupChainEntry(
                    archivePath = options.destPath,
                    deltaPath = deltaPath,
                    byteSize = bytes.size.toLong(),
                )
        val tooLong =
            entries.size > ArchiveFormat.MAX_CHAIN_ENTRIES ||
                entries.sumOf { it.byteSize } > ArchiveFormat.MAX_CHAIN_BYTES
        if (tooLong) {
            // The chain has passed its bound: this snapshot is the new
            // base, and the change just written is not part of any chain.
            fs.delete(deltaPath)
            restartChain(options, state, index, now)
        } else {
            cursors.save(
                options.userId!!,
                state.copy(
                    cursor = now,
                    baseArchivePath = state.baseArchivePath ?: options.destPath,
                    entries = entries,
                    rows = index,
                ),
            )
        }
    }

    /**
     * The chain starts again from this snapshot.
     *
     * The changes the old chain carried are dropped: they described a chain that
     * no longer exists, and leaving them on the disk would make the backup
     * directory hold files that belong to nothing.
     */
    private suspend fun restartChain(
        options: ExportOptions,
        state: BackupCursorState,
        index: BackupRowIndex,
        now: Long,
    ) {
        cursors.save(
            options.userId!!,
            state.copy(
                cursor = now,
                baseArchivePath = options.destPath,
                entries = emptyList(),
                rows = index,
                payloadSchemaVersion = BackupFormat.protobuf_schema_version,
            ),
        )
        // The previous cursor must remain usable if saving the new base fails.
        state.entries.forEach { fs.delete(it.deltaPath) }
    }

    private fun isAppResolvedDestination(destPath: String): Boolean {
        val dir = backupDir.trimEnd('/', '\\')
        return destPath == dir || destPath.startsWith("$dir/") || destPath.startsWith("$dir\\")
    }

    /**
     * Whether the destination is a document in somebody else's provider.
     *
     * A `content://` URI is a document: the provider owns the name, there is
     * no directory to put a temporary file in, and a rename is not a thing a
     * document does. The archive is therefore staged in the app's own storage
     * and copied in — see [publishToDocument].
     */
    private fun isDocumentDestination(destPath: String): Boolean = destPath.startsWith("content:")

    /**
     * The refusal for a file that was copied but not read to its end.
     *
     * ## Why this is asked
     *
     * The bytes of a file are checked against the row that describes them,
     * and the check runs when the file has been read to its end — a digest of
     * half a file is not the digest of the file. So a file that was opened
     * and never read to the end has no digest at all, and an archive that
     * carried it would carry bytes nobody compared with anything.
     *
     * A copy that failed outright is reported by the failure itself, and it
     * never reaches this check: the check is for the file that was copied
     * *as if* it were whole and was not.
     */
    private fun refuseAFileThatWasNotRead(
        expectations: Map<String, List<AttachmentBytesExpectation>>,
        copied: Map<String, CopiedFileDigest>,
    ) {
        val unread = expectations.keys - copied.keys
        if (unread.isNotEmpty()) {
            throw BackupPayloadError.InconsistentSnapshot(
                unread.map { path -> "the file '$path' was not read to its end" },
            )
        }
    }

    private companion object {
        /** The suffix of the file the change is written to, beside the snapshot. */
        const val DELTA_SUFFIX = ".delta"

        /**
         * The directory the archive is staged in before it is published to a
         * document.
         *
         * It is a directory of its own, so the scan of the backup directory —
         * which looks for archives — sees a directory and not a file, and the
         * staged archive is not a backup anybody could push.
         */
        const val STAGING_DIR = ".staging"

        /**
         * The suffix of the file that is written before it is moved into place.
         *
         * Not `.zip`: the backup directory is scanned for `.zip`, and a
         * half-written archive must not be one of the files that scan finds.
         */
        const val TEMPORARY_SUFFIX = ".tmp"

        /** How many bytes are copied into the document at a time. */
        const val COPY_CHUNK_BYTES = 64 * 1024
    }
}
