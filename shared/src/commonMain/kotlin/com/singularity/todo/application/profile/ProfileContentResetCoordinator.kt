package com.singularity.todo.application.profile

import com.singularity.todo.core.attachments.AttachmentCleanupDao
import com.singularity.todo.core.attachments.AttachmentCleanupEntity
import com.singularity.todo.core.attachments.AttachmentDao
import com.singularity.todo.core.attachments.AttachmentStorage
import com.singularity.todo.core.attachments.annotation.AttachmentAnnotationDao
import com.singularity.todo.core.database.ProjectReminderDao
import com.singularity.todo.core.database.ReminderDao
import com.singularity.todo.core.database.SavedSearchDao
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.draft.DraftStore
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.repository.CurrentUserContext
import com.singularity.todo.core.wipe.ContentResetResult
import com.singularity.todo.core.wipe.ContentResetter
import com.singularity.todo.core.wipe.ProfileCleanupObligationDao
import com.singularity.todo.core.wipe.ProfileCleanupObligationEntity
import com.singularity.todo.feature.agenda.domain.port.SavedAgendaViewsRepository
import com.singularity.todo.feature.ai.chat.data.ChatConversationDao
import com.singularity.todo.feature.ai.chat.data.ChatMessageDao
import com.singularity.todo.feature.calendarSync.data.CalendarImportEventDao
import com.singularity.todo.feature.calendarSync.data.CalendarSyncTaskMapDao
import com.singularity.todo.feature.calendarSync.data.GoogleEventShadowDao
import com.singularity.todo.feature.notes.domain.port.NotesRepository
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.proposals.data.ProposalDao
import com.singularity.todo.feature.proposals.data.ProposalItemDao
import com.singularity.todo.feature.recap.data.RecapDao
import com.singularity.todo.feature.tags.TagsRepository
import com.singularity.todo.feature.tags.domain.port.TagGroupRepository
import com.singularity.todo.feature.tasks.domain.model.TaskDraftKeys
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.feature.timetracking.data.TimeEntryDao
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock

/**
 * The dependencies of a profile reset.
 *
 * A bundle rather than a long parameter list: the reset touches many tables, and
 * a constructor with seventeen parameters is a constructor nobody can read.
 */
data class ProfileResetDeps(
    val taskRepository: TaskRepository,
    val notesRepository: NotesRepository,
    val projectsRepository: ProjectsRepository,
    val savedAgendaViewsRepository: SavedAgendaViewsRepository,
    val tagsRepository: TagsRepository,
    val tagGroupRepository: TagGroupRepository,
    val reminderDao: ReminderDao,
    val projectReminderDao: ProjectReminderDao,
    val timeEntryDao: TimeEntryDao,
    val savedSearchDao: SavedSearchDao,
    val attachmentDao: AttachmentDao,
    val attachmentCleanupDao: AttachmentCleanupDao,
    val annotationDao: AttachmentAnnotationDao,
    val proposalDao: ProposalDao,
    val proposalItemDao: ProposalItemDao,
    val calendarImportEventDao: CalendarImportEventDao,
    val calendarSyncTaskMapDao: CalendarSyncTaskMapDao,
    val googleEventShadowDao: GoogleEventShadowDao,
    /**
     * The recaps of the profile.
     *
     * A recap is the profile's own record of what it did, so a profile that has
     * just been reset must have none of them: a leftover recap would show the
     * next flow a summary of work the profile no longer has.
     */
    val recapDao: RecapDao,
    val chatConversationDao: ChatConversationDao,
    val chatMessageDao: ChatMessageDao,
    /**
     * The journal of the work the wipe owes outside the database.
     *
     * The rows of the wipe are undone by a rollback; the work that waits for them
     * is not. The obligation is written in the same transaction as the wipe, so a
     * rollback leaves no obligation and a commit cannot lose one — and a process
     * that dies between the commit and the work finds the obligation again when
     * it starts.
     */
    val profileCleanupObligationDao: ProfileCleanupObligationDao,
    val attachmentStorage: AttachmentStorage,
    /**
     * The transaction the whole reset runs in.
     *
     * The repositories below write through a unit of work of their own, and a nested
     * write joins the outer transaction rather than opening its own — so one
     * transaction here makes the reset atomic across all of them.
     */
    val unitOfWork: UnitOfWork,
)

/**
 * The Room-backed [ContentResetter].
 *
 * ## Why the orchestration lives here and not in `core`
 *
 * The reset is an application-wide workflow: it coordinates the repositories and
 * DAOs of Agenda, Notes, Projects, Tags, Tasks, Proposals, Chat, Calendar Sync,
 * Time Tracking and Attachments, in an order that only makes sense for this
 * product. A reusable core primitive does not know which features exist, and
 * `core/wipe` naming ten features is `core` claiming the product's inventory.
 *
 * So the participant list and the order live in the application layer, and
 * `core/wipe` keeps the neutral contract — *reset the content of the active
 * profile* — that the feature and the debug entry point speak.
 *
 * ## What it deletes, and what it leaves alone
 *
 * The tables it reaches are listed in [ProfileWipePlan]; the reasons for the ones
 * it leaves alone are in `docs/architecture/wipe-inventory.md`, and
 * `scripts/ci/check-profile-reset-inventory.py` fails when the three disagree.
 *
 * ## Why some tables go through a repository and others through a DAO
 *
 * A repository's bulk delete carries semantics a DAO delete does not. The task
 * repository's `deleteAllForUser` also pushes the tombstone of every
 * task it removes, so the server converges on the same set the device lost — the
 * same goes for notes, projects, agenda views, tags and tag groups. A table whose
 * repository has no such coupling is deleted through its DAO, which grew the
 * same profile-scoped bulk delete.
 *
 * ## Why the order below is what it is
 *
 * The rows that hang off a parent go first. `ai_proposal_item` belongs to a
 * proposal and `attachment_annotations` to an attachment, and both are deleted
 * explicitly rather than left to a cascade — a cascade is invisible in the call
 * list, and the inventory is supposed to describe what the reset does.
 *
 * ## Why the whole reset is one transaction
 *
 * The reset touches many tables, and every repository below writes through a unit of
 * work of its own. Without an outer transaction each of them commits on its own, so
 * a failure in the middle of the reset leaves the profile half deleted: the tags are
 * gone, the tasks are not, and nothing records which half ran. A retry then starts
 * from a state nobody described.
 *
 * One transaction around the whole reset makes it all or nothing. The repositories'
 * own writes join it rather than opening a transaction of their own — that is what
 * [UnitOfWork] promises, and `UnitOfWorkIsAtomicTest` asserts it against a real
 * database.
 */
class ProfileContentResetCoordinator(
    private val deps: ProfileResetDeps,
    private val draftStore: DraftStore,
    private val currentUser: CurrentUserContext,
    private val clock: Clock,
) : ContentResetter {
    override suspend fun resetContent(afterCommit: ((suspend () -> Unit) -> Unit)?): ContentResetResult {
        val uid = currentUser.scopedUserId.value

        // The attachment files are deleted after the transaction commits, not inside
        // it: a file is not a row, so a rollback cannot bring it back. Deleting it
        // first would leave the attachment rows pointing at files that are already
        // gone — a broken attachment in a profile that is still there. A file that
        // outlives its row is the lesser evil: it is invisible, and the profile it
        // belonged to no longer exists.
        //
        // The wait is for the transaction that **owns** the reset, not for this
        // block: a reset that runs inside another transaction — the profile delete
        // is one — has not committed when its own block returns, and deleting the
        // files then would take the bytes away from rows a rollback is about to
        // bring back. The caller that owns the transaction hands its registrar down,
        // and the work runs when that transaction commits.
        if (afterCommit == null) {
            // Nobody owns a transaction around this call, so the reset opens one of
            // its own and registers the cleanup with it.
            deps.unitOfWork.writeWithAfterCommit { register -> wipeContent(uid, register) }
        } else {
            // The caller owns the transaction around this call: the rows are written
            // into it, and the cleanup is registered with the caller's registrar, so
            // it runs after the caller's transaction commits.
            wipeContent(uid, afterCommit)
        }

        return ContentResetResult(
            wipedTables =
                ProfileWipePlan.WIPED.keys.toList() +
                    ProfileWipePlan.EMPTIED_BY_CONSEQUENCE.keys.toList(),
        )
    }

    /**
     * The rows of the profile, in the order the wipe plan names them.
     *
     * The cleanup work is registered with [registerAfterCommit], so the files are
     * deleted when the transaction that owns the wipe commits — and never before.
     */
    private suspend fun wipeContent(
        uid: UserId,
        registerAfterCommit: (suspend () -> Unit) -> Unit,
    ) {
        // The rows that hang off a parent first.
        deps.proposalItemDao.deleteAllForUser(uid.value)
        deps.annotationDao.deleteAllForUser(uid.value)

        // The rows that stand on their own.
        deps.proposalDao.deleteAllForUser(uid.value)
        val attachmentRows = deps.attachmentDao.listAllForUser(uid.value)
        attachmentRows.forEach { row ->
            val path = row.localPath
            if (path != null && path.isNotBlank()) {
                deps.attachmentCleanupDao.insert(
                    AttachmentCleanupEntity(
                        localPath = path,
                    ),
                )
            }
        }
        deps.attachmentDao.deleteAllForUser(uid.value)
        deps.savedSearchDao.deleteAllForUser(uid.value)
        deps.timeEntryDao.deleteAllForUser(uid.value)
        deps.reminderDao.deleteAllForUser(uid.value)
        deps.projectReminderDao.deleteAllForUser(uid.value)
        deps.calendarImportEventDao.deleteAllForUser(uid.value)
        deps.calendarSyncTaskMapDao.clearAll(uid.value)
        deps.googleEventShadowDao.deleteAllForUser(uid.value)
        deps.recapDao.deleteAllForUser(uid.value)
        // Messages carry a foreign key to conversations, so wipe them first.
        deps.chatMessageDao.deleteAllForUser(uid.value)
        deps.chatConversationDao.deleteAllForUser(uid.value)

        // The rows that are the profile's content proper.
        deps.tagsRepository.deleteAllForUser(uid).getOrThrow()
        deps.tagGroupRepository.deleteAllForUser(uid).getOrThrow()
        deps.taskRepository.deleteAllForUser(uid).getOrThrow()
        deps.notesRepository.deleteAllForUser(uid).getOrThrow()
        deps.projectsRepository.deleteAllForUser(uid).getOrThrow()
        deps.savedAgendaViewsRepository.deleteAllForUser(uid).getOrThrow()

        // The work that lives outside the database is registered inside the
        // transaction, so it runs when the transaction that owns the wipe commits.
        //
        // The obligation to clear the drafts is *written* inside the transaction as
        // well: it is the journal of work that cannot be undone by a rollback, and a
        // callback held in memory is lost with the process. A row that is written
        // here is a row that a rollback takes back with everything else, and a row
        // that survives the commit is the promise the next run has to keep.
        writeDraftsObligation(uid)
        registerAfterCommit { payDraftsObligation(uid.value) }
        registerAfterCommit { processAttachmentCleanup() }
    }

    /**
     * Writes the obligation to clear the drafts of the wiped profile.
     *
     * The identity of the obligation is derived from the profile it is about, so a
     * wipe that runs twice for the same profile writes the same row rather than a
     * second one, and a retry after a crash finds the row that is already there.
     */
    private suspend fun writeDraftsObligation(uid: UserId) {
        deps.profileCleanupObligationDao.insert(
            ProfileCleanupObligationEntity(
                id = ProfileCleanupObligationEntity.draftsObligationId(uid.value),
                kind = ProfileCleanupObligationEntity.KIND_DRAFTS,
                scopedUserId = uid.value,
                state = ProfileCleanupObligationEntity.STATE_PENDING,
                createdAt = clock.now().toEpochMilliseconds(),
            ),
        )
    }

    /**
     * Pays the drafts obligation: clears the drafts, then forgets the obligation.
     *
     * The order matters. The row is removed only after the drafts are actually
     * gone, so a failure of the clear leaves the obligation standing and the next
     * run tries again. Clearing the drafts twice is harmless — the clear reaches
     * the prefixes of one profile and leaves the others alone — so a retry after a
     * crash cannot damage anything.
     */
    private suspend fun payDraftsObligation(scopedUserId: String) {
        clearDrafts(UserId(scopedUserId))
        deps.profileCleanupObligationDao.delete(
            ProfileCleanupObligationEntity.draftsObligationId(scopedUserId),
            scopedUserId,
        )
    }

    /**
     * Finishes the work a previous run owed.
     *
     * Called when the application starts: a process that died between the commit of
     * a profile delete and the work that waited for it left the obligation behind,
     * and this is where it is picked up. Every obligation is independent — one that
     * fails does not stop the others, because the drafts of one profile must not be
     * held hostage by the attachments of another.
     *
     * The failures are collected and reported at the end: the caller has to learn
     * that some of the work is still owed, and it has to learn about all of it.
     */
    suspend fun resumePendingObligations() {
        var firstFailure: Throwable? = null
        for (obligation in deps.profileCleanupObligationDao.listAll()) {
            val failure = runCatchingCancellable { payObligation(obligation) }.exceptionOrNull() ?: continue
            if (firstFailure == null) {
                firstFailure = failure
            } else if (failure !== firstFailure) {
                firstFailure.addSuppressed(failure)
            }
        }
        firstFailure?.let { throw it }
    }

    /** Pays one obligation, according to what it is about. */
    private suspend fun payObligation(obligation: ProfileCleanupObligationEntity) {
        when (obligation.kind) {
            ProfileCleanupObligationEntity.KIND_DRAFTS -> {
                payDraftsObligation(obligation.scopedUserId)
            }

            else -> {
                // An obligation this build does not know how to pay stays where it
                // is: dropping it would throw away a promise the app cannot keep,
                // and the failure says so out loud.
                error(
                    "Unknown profile cleanup obligation: ${obligation.kind} (${obligation.id})",
                )
            }
        }
    }

    /**
     * Clears the editor drafts of the profile that was wiped.
     *
     * The drafts are not in the database, so no database wipe reaches them — and
     * that is exactly why they cannot be cleared *inside* the transaction: a
     * rollback brings the rows back and cannot bring a draft back. A draft that
     * was cleared before the commit and a profile that was rolled back are the
     * user's work, gone for good, over a delete that never happened.
     *
     * So the clear waits for the commit of the transaction that owns the wipe.
     *
     * The keys are the app's own list, not "everything the store holds": the store
     * shares its `DataStore` with the app's settings, and a clear of the whole
     * namespace would take the settings with it. Clearing the drafts the editor
     * reads is the reset's business; the settings are not the profile's content.
     * The list also names the reach: the same prefixes go whichever store the
     * graph resolved, so the clear cannot wander into the settings' keys. What
     * the resolved store still decides is *whose* drafts those are — the
     * user-scoped one prefixes them with the current identity, so the clear
     * reaches the active profile's drafts and nobody else's. The graph test
     * pins that wrapper; the empty prefix is what this change stopped relying
     * on.
     *
     * The clears are separate `DataStore` edits and therefore not atomic:
     * a failure midway leaves the prefixes cleared so far cleared and the
     * reset fails loudly. That is deliberate — the drafts live outside the
     * database, so no Room transaction could cover them anyway, and a
     * half-cleared draft set is recoverable (the editor just finds no
     * draft) while a half-wiped database would not be.
     */
    private suspend fun clearDrafts(uid: UserId) {
        TaskDraftKeys.EDITOR_RESTORE_PREFIXES.forEach { prefix ->
            draftStore.clearPrefixForUser(uid, prefix)
        }
    }

    private suspend fun processAttachmentCleanup() {
        val rows = deps.attachmentCleanupDao.listAll()
        var firstError: Throwable? = null
        for (row in rows) {
            val failure = runCatchingCancellable { processCleanupRow(row) }.exceptionOrNull() ?: continue
            if (firstError == null) firstError = failure
        }
        firstError?.let { throw it }
    }

    private suspend fun processCleanupRow(row: AttachmentCleanupEntity) {
        AttachmentStorage.pathLock.withLock {
            if (deps.attachmentDao.listByLocalPath(row.localPath).isNotEmpty()) {
                deps.attachmentCleanupDao.delete(row.localPath)
                return@withLock
            }
            val result = deps.attachmentStorage.deleteFile(row.localPath)
            if (result.isSuccess) {
                deps.attachmentCleanupDao.delete(row.localPath)
            } else {
                throw result.exceptionOrNull()
                    ?: IllegalStateException("attachment cleanup failed for ${row.localPath}")
            }
        }
    }
}
