package com.singularity.todo.feature.profile

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.singularity.todo.core.database.AfterCommitFailure
import com.singularity.todo.core.database.ProfileDao
import com.singularity.todo.core.database.ProfileEntity
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.repository.ProfileScopeGoneException
import com.singularity.todo.core.sync.SyncOutboxDao
import com.singularity.todo.core.sync.SyncRepository
import com.singularity.todo.core.sync.SyncScope
import com.singularity.todo.core.wipe.ContentResetter
import com.singularity.todo.feature.profile.domain.port.ProfileDeleteOutcome
import com.singularity.todo.feature.profile.domain.port.ProfileRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * The collaborators [ProfileRepositoryImpl] reaches, and that a process may not have.
 *
 * Every one of them is optional, and every one of them is a *provider* rather than
 * the collaborator itself: the repository must not be the reason a graph is built
 * with a collaborator it never asks for. A process without a content resetter cannot
 * wipe content, one without a current user cannot name its user, and one without a
 * sync queue cannot count what is unsent — and each of those is a state the
 * repository still answers sensibly in.
 *
 * They travel together in one bundle so that a new need is one field rather than
 * one more constructor parameter: the constructor already carries everything a
 * profile repository needs, and it should not grow a parameter per question.
 *
 * @property contentResetterProvider wipes the content of a profile that is deleted.
 * @property currentUserProvider the identity the process works as.
 * @property syncOutboxDaoProvider the queue the profile's unsent changes are counted
 *   in. Null when the process has no queue to look at — and a count that cannot be
 *   read is not a count of zero, so the absence is reported rather than answered.
 * @property unitOfWorkProvider the transaction the delete and its queue check run in.
 *   The check and the delete are one step only because they share a transaction:
 *   a count that is read in one moment and a delete that happens in another is a
 *   window, and a change that lands in the window is a change nobody warned about.
 * @property syncRepositoryProvider the queue the profile's own document is written to.
 *   A profile is a namespace of the account, so its document belongs to the account
 *   rather than to one of the account's profiles — and the queue it is written to is
 *   the account's. Null when the process has no queue, and the write that needs one
 *   reports that rather than writing a row nobody will hear about.
 */
data class ProfileRepositoryCollaborators(
    val contentResetterProvider: () -> ContentResetter? = { null },
    val currentUserProvider: () -> ProfileAwareCurrentUser? = { null },
    val syncOutboxDaoProvider: () -> SyncOutboxDao? = { null },
    val unitOfWorkProvider: () -> UnitOfWork? = { null },
    val syncRepositoryProvider: () -> SyncRepository? = { null },
)

/**
 * Room + DataStore implementation of [ProfileRepository].
 *
 * Profile records are in Room (durable, syncable). The active-profile key lives in a
 * DataStore file of its own, so it survives DB wipes on Android — and so that a second
 * process on the same machine can open the application's settings without touching
 * the profile the user is working in.
 *
 * @param scope CoroutineScope for hosting the active-profile StateFlow's collector.
 *   Mandatory — caller is responsible for providing the scope. In production
 *   this comes from Koin's `single { ... createBackgroundScope() }`. In tests,
 *   inject a `TestScope` or `backgroundScope`.
 * @param profileStateStore where the active profile is kept. **Null means "this process
 *   does not own the active profile"** — see [fixedProfileId].
 * @param fixedProfileId the profile this process works as, when it was told one.
 * @param legacyProfileStateStore the file the active profile used to live in, read once
 *   to move the key out of it. Null when there is nothing to move.
 * @param collaborators the collaborators the repository reaches but that a process
 *   may not have. See [ProfileRepositoryCollaborators].
 *
 * The profile surface is the whole contract of a profile — identity, the namespace
 * of a profile, its queue, the switch between them — and the namespace-bound delete
 * is one more answer of it, not a new surface of its own. The count of functions is
 * what the suppression below is about.
 */
@Suppress("TooManyFunctions")
class ProfileRepositoryImpl(
    private val profileDao: ProfileDao,
    private val profileStateStore: DataStore<Preferences>?,
    private val clock: Clock,
    private val scope: CoroutineScope,
    private val fixedProfileId: ProfileId? = null,
    legacyProfileStateStore: DataStore<Preferences>? = null,
    private val collaborators: ProfileRepositoryCollaborators = ProfileRepositoryCollaborators(),
) : ProfileRepository {
    /**
     * The profile's own document: what a copy that arrived from the server does to
     * the row.
     *
     * A profile travels as a document in the account scope, and that concern is
     * its own — see [ProfileDocumentSync] for why the remote apply is not a part of
     * this class.
     */
    private val documentSync =
        ProfileDocumentSync(
            profileDao = profileDao,
            unitOfWorkProvider = collaborators.unitOfWorkProvider,
        )

    /**
     * The queue the profile's document is written to.
     *
     * A property and not a constructor argument, and resolved on the call rather
     * than at construction: the graph has a cycle —
     * `ProfileRepository → SyncRepository → SyncEngine → SyncScopeProvider →
     * ProfileRepository` — and a constructor argument would close it while the
     * repository is still being built. A property that resolves on the call breaks
     * it the way `SyncEngine` breaks the writer's cycle: by the time the queue is
     * asked for, the repository exists.
     *
     * A process without a queue is a process without a server, and a profile it
     * saves is a profile the other devices never hear about. The absence is
     * reported rather than answered: a profile that is saved and never announced
     * is a profile that looks like it travelled and did not.
     */
    private val syncRepository: SyncRepository
        get() =
            collaborators.syncRepositoryProvider()
                ?: error("No sync queue is available to queue the profile's document")

    /**
     * The stored active profile, or null when this process does not have one.
     *
     * A process that was told which profile to work as has no store at all: the store
     * takes a file lock, and the application is holding it. Opening it here would turn
     * "a second process on the same machine" into "a second process fighting the
     * application for a lock" — and the only way to avoid that is to not ask for the
     * store.
     */
    private val activeProfileState: ActiveProfileState? =
        if (fixedProfileId == null) {
            profileStateStore?.let { ActiveProfileState(it, legacyProfileStateStore) }
        } else {
            null
        }

    // Collect DataStore into a StateFlow for activeProfileId
    private val _activeProfileId = MutableStateFlow(fixedProfileId ?: ProfileId.default)

    init {
        // The stored active profile is read only when there is one to read.
        val state = activeProfileState
        if (state != null) {
            scope.launch {
                state.ids.collect { id -> _activeProfileId.value = id }
            }
        }
    }

    // ── GenericUserScopedRepository ────────────────────────────────────────────

    override fun observeAll(): Flow<List<Profile>> = profileDao.all().map { entities -> entities.map { it.toDomain() } }

    override fun observe(id: ProfileId): Flow<Profile?> =
        profileDao.all().map { entities -> entities.find { it.id == id.value }?.toDomain() }

    override suspend fun get(id: ProfileId): Profile? = profileDao.getById(id.value)?.toDomain()

    override suspend fun isScopeAlive(scope: SyncScope): Boolean =
        profileDao.acceptsInbound(scope) && super.isScopeAlive(scope)

    override suspend fun create(item: Profile): Result<Profile> =
        runCatchingCancellable {
            val owner =
                collaborators
                    .currentUserProvider()
                    ?.userId
                    ?.value
                    ?.value
                    ?: error("No current user is available to queue the profile's document")
            val unitOfWork =
                collaborators.unitOfWorkProvider()
                    ?: error("No unit of work is available to write the profile and its document together")
            // The row and the patch that describes it are one step: a profile that is
            // saved locally and never announced is a profile the other devices do not
            // know about. The document is queued in the **account** scope: a profile
            // belongs to the account and not to one of the account's profiles, so a
            // device working in `work` still has to learn that `home` exists. See ADR
            // `2026-12-16-the-profile-deletion-travels-as-a-document-at-account-scope`.
            unitOfWork.write {
                profileDao.upsert(item.toEntity())
                // The default profile does not travel: it is a per-device sentinel.
                if (!item.isDefault && item.id != ProfileId.default) {
                    val document = ProfileDocument.of(item, UserId.fromString(owner))
                    val scope = SyncScope.account(owner)
                    // A failed enqueue must fail the whole write: reporting success would
                    // leave a locally saved profile whose document was never queued, and
                    // nothing would ever notice the sync was lost. Throwing rolls back the
                    // row with the patch that describes it.
                    syncRepository.enqueue(document, scope).getOrThrow()
                }
            }
            item
        }

    override suspend fun update(item: Profile): Result<Profile> =
        runCatchingCancellable {
            val existing =
                profileDao.getById(item.id.value)
                    ?: throw IllegalArgumentException("Profile not found: ${item.id.value}")
            val updated =
                existing.copy(
                    name = item.name,
                    emoji = item.emoji,
                    colorIdx = item.colorIdx,
                    updatedAt = instantToEpochMillis(clock.now()),
                )
            val domain = updated.toDomain()
            val owner =
                collaborators
                    .currentUserProvider()
                    ?.userId
                    ?.value
                    ?.value
                    ?: error("No current user is available to queue the profile's document")
            val unitOfWork =
                collaborators.unitOfWorkProvider()
                    ?: error("No unit of work is available to write the profile and its document together")
            // The row and the patch that describes it are one step — see [create].
            unitOfWork.write {
                profileDao.upsert(updated)
                // The default profile does not travel: it is a per-device sentinel.
                if (!domain.isDefault && domain.id != ProfileId.default) {
                    val document = ProfileDocument.of(domain, UserId.fromString(owner))
                    val scope = SyncScope.account(owner)
                    syncRepository.enqueue(document, scope).getOrThrow()
                }
            }
            domain
        }

    /**
     * Deletes the profile — but only while its queue is empty.
     *
     * The generic delete is the safe default: a profile that still holds changes
     * the server has not seen is not deleted behind the user's back, and the caller
     * that wants the other answer asks for it by name — see
     * [deleteWithUnsentChanges].
     */
    override suspend fun delete(id: ProfileId): Result<Unit> =
        deleteWithUnsentChanges(id, expectedUnsentChanges = 0).fold(
            onSuccess = { outcome ->
                when (outcome) {
                    is ProfileDeleteOutcome.Deleted -> {
                        Result.success(Unit)
                    }

                    is ProfileDeleteOutcome.DeletedWithPendingCleanup -> {
                        // The delete committed — the profile is gone. The work that waits
                        // for the commit is still owed and the journal keeps it, but the
                        // answer to "is the profile deleted" is yes, and saying otherwise
                        // would invite a second destructive run over content that is
                        // already gone.
                        Result.success(Unit)
                    }

                    is ProfileDeleteOutcome.UnsentChangesChanged -> {
                        Result.failure(
                            IllegalStateException(
                                "The profile ${id.value} still holds ${outcome.unsentChanges} unsent changes",
                            ),
                        )
                    }
                }
            },
            onFailure = { failure -> Result.failure(failure) },
        )

    /**
     * Deletes the profile only while its queue still holds [expectedUnsentChanges]
     * changes — and counts the queue where the delete happens.
     *
     * The count and the delete share one transaction, and that is the whole point.
     * A count that is read in the ViewModel and a delete that happens later are two
     * moments with a window between them: a change that is queued in that window
     * goes with the profile, and the user was warned about a number that no longer
     * held. Inside one transaction the queue is either the one the user was shown
     * or a different one that is reported instead of acted upon.
     *
     * A transaction also serializes the delete against the writes that queue
     * changes: they are writes to the same database, so a change that is committed
     * before the delete is counted by it, and a change committed after it belongs
     * to a profile that is already gone rather than to one that was deleted on a
     * stale count.
     */
    override suspend fun deleteWithUnsentChanges(
        profileId: ProfileId,
        expectedUnsentChanges: Int,
    ): Result<ProfileDeleteOutcome> =
        runCatchingCancellable {
            if (fixedProfileId != null && profileId == fixedProfileId) {
                error("Cannot delete the profile this process works as")
            }
            val owner =
                collaborators
                    .currentUserProvider()
                    ?.userId
                    ?.value
                    ?.value
                    ?: error(
                        "No current user is available to count the unsent changes of ${profileId.value}",
                    )
            val unitOfWork =
                collaborators.unitOfWorkProvider()
                    ?: error(
                        "No unit of work is available to delete the profile ${profileId.value} safely",
                    )
            val outbox =
                collaborators.syncOutboxDaoProvider()
                    ?: error(
                        "No sync queue is available to count the unsent changes of ${profileId.value}",
                    )
            val outcome =
                try {
                    unitOfWork.writeWithAfterCommit { registerAfterCommit ->
                        when (
                            val preparation =
                                prepareProfileDelete(
                                    profileId = profileId,
                                    expectedUnsentChanges = expectedUnsentChanges,
                                    owner = owner,
                                    expectedProfileOwner = null,
                                    outbox = outbox,
                                    registerAfterCommit = registerAfterCommit,
                                )
                        ) {
                            is ProfileDeletePreparation.Gone -> {
                                ProfileDeleteOutcome.Deleted
                            }

                            is ProfileDeletePreparation.UnsentChangesChanged -> {
                                ProfileDeleteOutcome.UnsentChangesChanged(preparation.unsentChanges)
                            }

                            is ProfileDeletePreparation.Deleted -> {
                                // The row and the tombstone that describes it are written
                                // in the delete's own transaction: the row's removal and
                                // the document that announces it are one step, so a crash
                                // between them cannot leave a deleted profile alive on
                                // every other device.
                                syncRepository.enqueue(preparation.tombstone, SyncScope.account(owner)).getOrThrow()
                                ProfileDeleteOutcome.Deleted
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    // The cancellation is the caller's, and it travels on as it is: a
                    // cancellation is not a failure of the delete, and swallowing it
                    // would keep the coroutine running past the boundary that was
                    // supposed to stop it.
                    throw cancelled
                } catch (committed: AfterCommitFailure) {
                    // The transaction committed: the profile is gone. What failed is the
                    // work that waits for the commit — the files, the drafts — and it is
                    // still owed; the journal keeps it. This is not a rollback, and it
                    // must not be reported as one: the profile is gone, the process has
                    // to stop working as it, and the caller has to be told the truth.
                    ProfileDeleteOutcome.DeletedWithPendingCleanup(committed)
                }
            outcome
        }

    /**
     * Deletes the profile of [profileId], in the account of [owner].
     *
     * ## Why the account is named
     *
     * A profile is a namespace of an **account**, so the account is the namespace its
     * delete belongs to. The ordinary delete reads the account from the session at the
     * moment of the call, and the session can change under a cycle that is still
     * running: the delete of a profile the *other* account announced would then take
     * the profile of *this* account — the profile whose id happens to be the same.
     * The account is therefore the one the caller names, and every step of the delete
     * uses it: the liveness check, the count of the queue, the history that is erased,
     * the tombstone that is queued and the namespace whose content is wiped.
     */
    override suspend fun deleteInNamespace(
        profileId: ProfileId,
        owner: UserId,
    ): Result<Unit> =
        runCatchingCancellable {
            val unitOfWork =
                collaborators.unitOfWorkProvider()
                    ?: error(
                        "No unit of work is available to delete the profile ${profileId.value} safely",
                    )
            val outbox =
                collaborators.syncOutboxDaoProvider()
                    ?: error(
                        "No sync queue is available to count the unsent changes of ${profileId.value}",
                    )
            val outcome =
                try {
                    unitOfWork.writeWithAfterCommit { registerAfterCommit ->
                        when (
                            val preparation =
                                prepareProfileDelete(
                                    profileId = profileId,
                                    expectedUnsentChanges = 0,
                                    owner = owner.value,
                                    // The account is the namespace of a profile, and it is
                                    // checked against the row itself: the profile row is
                                    // found by its id, and the id alone does not say whose
                                    // profile it is. A profile of another account that
                                    // happens to carry the id of the event would go away
                                    // otherwise.
                                    expectedProfileOwner = owner,
                                    outbox = outbox,
                                    registerAfterCommit = registerAfterCommit,
                                )
                        ) {
                            is ProfileDeletePreparation.Gone -> {
                                ProfileDeleteOutcome.Deleted
                            }

                            is ProfileDeletePreparation.UnsentChangesChanged -> {
                                error(
                                    "The profile ${profileId.value} still holds " +
                                        "${preparation.unsentChanges} unsent changes",
                                )
                            }

                            is ProfileDeletePreparation.Deleted -> {
                                // Nothing is queued here. This is the apply of a
                                // delete that **arrived**: the server's own event,
                                // and not the user's action. The server already holds
                                // the tombstone, so a tombstone queued here would
                                // travel back as an echo of it under a new identity.
                                // The user's own delete queues its tombstone in the
                                // account it belongs to, exactly as it always did.
                                ProfileDeleteOutcome.Deleted
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    // The cancellation is the caller's, and it travels on as it is: a
                    // cancellation is not a failure of the delete, and swallowing it
                    // would keep the coroutine running past the boundary that was
                    // supposed to stop it.
                    throw cancelled
                } catch (committed: AfterCommitFailure) {
                    // The transaction committed: the profile is gone. What failed is the
                    // work that waits for the commit — the files, the drafts — and it is
                    // still owed; the journal keeps it. This is not a rollback, and it
                    // must not be reported as one: the profile is gone, the process has
                    // to stop working as it, and the caller has to be told the truth.
                    ProfileDeleteOutcome.DeletedWithPendingCleanup(committed)
                }
            when (outcome) {
                is ProfileDeleteOutcome.Deleted -> {
                    Unit
                }

                is ProfileDeleteOutcome.DeletedWithPendingCleanup -> {
                    // The delete committed — the profile is gone. The work that
                    // waits for the commit is still owed and the journal keeps
                    // it, but the answer to "is the profile deleted" is yes.
                    Unit
                }

                is ProfileDeleteOutcome.UnsentChangesChanged -> {
                    error(
                        "The profile ${profileId.value} still holds " +
                            "${outcome.unsentChanges} unsent changes",
                    )
                }
            }
        }

    /**
     * The work of the delete of a profile: the checks, the wipe, the row — all of it
     * inside the transaction the caller opened.
     *
     * The work does not queue the tombstone: the caller queues it, inside its own
     * transaction, because the row of the profile and the document that announces it
     * are one step. A helper that queued it would leave the caller outside the write
     * that carries the patch, which is the split `SyncWriteIsAtomicTest` exists to
     * catch.
     *
     * @param owner the account the delete belongs to.
     * @param expectedProfileOwner the account the row has to belong to, or null when
     *   the caller does not name one (the delete of the app's own runtime).
     */
    private suspend fun prepareProfileDelete(
        profileId: ProfileId,
        expectedUnsentChanges: Int,
        owner: String,
        expectedProfileOwner: UserId?,
        outbox: SyncOutboxDao,
        registerAfterCommit: (suspend () -> Unit) -> Unit,
    ): ProfileDeletePreparation {
        if (!profileDao.acceptsInbound(SyncScope.account(owner))) {
            throw ProfileScopeGoneException("The owner was erased")
        }
        val profile = profileDao.getById(profileId.value)
        if (profile != null && expectedProfileOwner != null) {
            // The row is found by its id, and the id does not say whose
            // profile it is. The delete names the account it belongs to, so
            // the row has to belong to that account too — otherwise the
            // delete of a profile of one account takes the profile of
            // another one away.
            //
            // The row has to *confirm* its owner, and a row that does not know
            // its owner (`user_id` is null) confirms nothing: an unknown owner
            // is not a confirmation of the one the delete names. Such a row is
            // refused as well — the delete may be of a profile of another
            // account, and the row cannot say that it is not. The refusal
            // happens before the wipe, so nothing of the profile is touched.
            requireProfileOwner(profile, profileId, expectedProfileOwner)
        }
        return when {
            profile == null -> {
                // The profile is already gone: there is nothing to delete and
                // nothing to wipe. A repeated request must not turn into a
                // second destructive run over content that is not there. The
                // process still has to stop working as a profile that is not
                // there, so the switch waits for the commit here too.
                registerAfterCommit { switchToTheDefaultProfileAfterCommit(profileId) }
                ProfileDeletePreparation.Gone
            }

            profile.isDefault || profile.id == ProfileId.default.value -> {
                // The default profile is the account's own namespace: its
                // scoped id is the account id, with no profile in front of
                // it, so every row the account owns lives under it. Deleting
                // it would empty the account itself and leave the process
                // working as a scope that no longer exists.
                //
                // The screen hides the delete button for it, but a screen is
                // not a guarantee: the rule lives here, where every caller
                // passes — the button, a deep link, a test, another feature.
                error("Cannot delete the default profile")
            }

            profileDao.count() <= 1 -> {
                // The last remaining profile is the namespace the process works
                // in, and deleting it would leave the process working as a scope
                // that no longer exists.
                error("Cannot delete the last remaining profile")
            }

            else -> {
                val unsent =
                    outbox.countForScope(owner, profileId.value) +
                        profileDao.countOutboundShelf(owner, profileId.value)
                if (unsent != expectedUnsentChanges) {
                    // The queue moved since the caller counted it: the profile stays,
                    // and the caller is told what the queue holds now.
                    ProfileDeletePreparation.UnsentChangesChanged(unsent)
                } else {
                    // The switch is registered **before** the wipe, so it is the
                    // first thing that waits for the commit: the profile is gone
                    // from the moment the transaction commits, and the work that
                    // follows it — the files, the drafts — may fail or be
                    // cancelled. The process must not go on working as a profile
                    // the database has already forgotten, so the switch cannot be
                    // the thing that a later failure takes away.
                    registerAfterCommit { switchToTheDefaultProfileAfterCommit(profileId) }
                    wipeProfile(profileId, registerAfterCommit, UserId.fromString(owner))
                    // The row is written in the delete's own transaction: the row's
                    // removal and the document that announces it are one step, so a
                    // crash between them cannot leave a deleted profile alive on
                    // every other device.
                    profileDao.eraseSyncHistory(owner, profileId.value)
                    profileDao.deleteById(profileId.value)
                    ProfileDeletePreparation.Deleted(
                        ProfileDocument.tombstoneOf(
                            profile = profile.toDomain(),
                            owner = UserId.fromString(owner),
                            deletedAt = clock.now(),
                        ),
                    )
                }
            }
        }
    }

    /**
     * The owner of the row of a profile, checked against the account the delete names.
     *
     * The row has to confirm its owner: a row that names another account is refused,
     * and so is a row that names none (`user_id` is null) — an unknown owner is not
     * a confirmation. The refusal happens before anything of the profile is touched.
     *
     * @param profile the row the delete found.
     * @param profileId the id of that row.
     * @param expectedProfileOwner the account the row has to belong to.
     */
    private fun requireProfileOwner(
        profile: ProfileEntity,
        profileId: ProfileId,
        expectedProfileOwner: UserId,
    ) {
        if (profile.userId == null) {
            throw ProfileOwnerUnknownException(
                profileId = profileId.value,
                owner = expectedProfileOwner.value,
            )
        }
        if (profile.userId != expectedProfileOwner.value) {
            throw ProfileOwnedByAnotherAccountException(
                profileId = profileId.value,
                owner = expectedProfileOwner.value,
            )
        }
    }

    /**
     * What the preparation of a delete of a profile found.
     *
     * The preparation does the work of the delete and stops before the tombstone is
     * queued: the queueing belongs to the transaction the caller opened, because the
     * row of the profile and the document that announces it are one step.
     */
    private sealed interface ProfileDeletePreparation {
        /** The profile is already gone: there is nothing to wipe and nothing to queue. */
        data object Gone : ProfileDeletePreparation

        /** The profile is deleted, and the tombstone that announces it is ready. */
        data class Deleted(val tombstone: ProfileDocument) : ProfileDeletePreparation

        /** The queue moved since the caller counted it: the profile stays. */
        data class UnsentChangesChanged(val unsentChanges: Int) : ProfileDeletePreparation
    }

    private suspend fun switchToTheDefaultProfileAfterCommit(id: ProfileId) {
        withContext(NonCancellable) {
            if (_activeProfileId.value == id && activeProfileState != null) {
                val default = profileDao.getDefault()
                if (default != null) {
                    activeProfileState.write(ProfileId.fromString(default.id))
                }
            }
        }
    }

    /**
     * The wipe: the content that lives under the profile.
     *
     * The content goes before the profile's row, so that the rows do not orphan under
     * the profile's scoped userId. The resetter is active-profile scoped, so the
     * current user is pointed at the profile being deleted for the duration — and put
     * back where it was, whatever happens.
     *
     * The row itself is not deleted here: the caller that owns the delete writes it,
     * in the same transaction as the tombstone that announces it.
     *
     * The [registerAfterCommit] of the transaction this delete runs in is handed to
     * the resetter: the files of the deleted attachments are deleted when this
     * transaction commits, and not before — a rollback brings the rows back, and it
     * cannot bring the files back.
     */
    private suspend fun wipeProfile(
        id: ProfileId,
        registerAfterCommit: (suspend () -> Unit) -> Unit,
        owner: UserId,
    ) {
        val currentUser = collaborators.currentUserProvider()
        val previousProfileId = currentUser?.profileId?.value
        try {
            // The content that goes belongs to the profile of [owner] — and the
            // resetter is active-profile scoped, so the identity is pointed at that
            // namespace for the duration of the wipe. The account is named rather
            // than read: the wipe is about the namespace of the account the delete
            // belongs to, and the account the device is signed in to now may be
            // another one.
            currentUser?.switchToProfileNow(id, owner)
            collaborators.contentResetterProvider()?.resetContent(registerAfterCommit)
        } finally {
            if (previousProfileId != null && previousProfileId != id) {
                currentUser?.switchToProfileNow(previousProfileId)
            }
        }
    }

    // ── Profile-specific observers ─────────────────────────────────────────────

    /**
     * How many of the profile's changes are still queued.
     *
     * The queue is keyed by the pair the sync scope is keyed by — the account
     * and the profile — and the push path takes the rows of the *active*
     * profile only. So a profile's own count is what says whether it still
     * holds changes the server has not seen.
     *
     * The account is the session's own user id, not the profile-scoped one:
     * the queue is written under the raw account, and the scoped id would
     * match nothing.
     *
     * A process that cannot answer — one without a session, or one whose graph
     * has no outbox — does not answer zero. Zero is a claim: it says the
     * profile's changes have all been sent. A process that could not look has
     * no claim to make, and a caller that reads its silence as "nothing is
     * queued" deletes a profile whose changes are still waiting — and strands
     * them, because the scope they belong to is never active again.
     *
     * So the missing collaborator is reported as the failure it is, and the
     * caller decides what to do about it.
     */
    override suspend fun unsentChangeCount(profileId: ProfileId): Int {
        val dao =
            collaborators.syncOutboxDaoProvider()
                ?: error(
                    "No sync queue is available to count the unsent changes of ${profileId.value}",
                )
        val owner =
            collaborators
                .currentUserProvider()
                ?.userId
                ?.value
                ?.value
                ?: error(
                    "No current user is available to count the unsent changes of ${profileId.value}",
                )
        return dao.countForScope(owner, profileId.value) + profileDao.countOutboundShelf(owner, profileId.value)
    }

    override fun activeProfile(): Flow<Profile> =
        _activeProfileId.map { id ->
            profileDao.getById(id.value)?.toDomain()
                ?: profileDao.getDefault()?.toDomain()
                ?: Profile.createDefault(clock)
        }

    override val activeProfileId: StateFlow<ProfileId> = _activeProfileId

    // ── Domain methods ─────────────────────────────────────────────────────────

    override suspend fun switchTo(id: ProfileId): Result<Unit> {
        if (fixedProfileId != null) {
            // A process that was told which profile to work as does not get to change
            // its mind: the profile belongs to whoever started the process.
            return Result.failure(
                IllegalStateException("This process works as a fixed profile and cannot switch"),
            )
        }
        return runCatchingCancellable {
            profileDao.getById(id.value)
                ?: throw IllegalArgumentException("Profile not found: ${id.value}")
            activeProfileState?.write(id)
        }
    }

    override suspend fun findByName(name: String): Profile? = profileDao.findByName(name)?.toDomain()

    // ── Sync ─────────────────────────────────────────────────────────────────────

    /**
     * Applies a profile document that arrived from the server.
     *
     * A document without a tombstone is the profile as it is: the row is written, and
     * the profile's own fields travel with it. A document with a tombstone is a
     * deletion: the profile and its content go — a profile is a namespace, and a
     * namespace whose rows are gone but whose row is not would be a namespace that
     * looks alive and holds nothing.
     *
     * The default profile is not applied. It is a per-device sentinel with a fixed
     * id, it does not travel, and the server's copy of it is not this device's
     * business.
     *
     * The removal of a namespace is not a row write: it is the wipe of the content
     * under it, and that is the repository's own work — so the document says that
     * the profile is gone, and the repository says how it goes.
     */
    override suspend fun applyRemote(document: ProfileDocument): Result<Unit> =
        runCatchingCancellable {
            documentSync.apply(document) { id, registerAfterCommit ->
                registerAfterCommit { switchToTheDefaultProfileAfterCommit(id) }
                // The wipe is about the namespace of the account the document names,
                // and not about the account the device is signed in to now.
                wipeProfile(id, registerAfterCommit, document.userId)
            }
        }

    override suspend fun ensureDefaults(extraProfiles: List<Triple<String, String, Int>>) {
        // Idempotent: if a default profile already exists, leave it.
        if (profileDao.getDefault() == null) {
            val now = instantToEpochMillis(clock.now())
            profileDao.upsert(
                ProfileEntity(
                    id = ProfileId.default.value,
                    name = "Personal",
                    emoji = "🏠",
                    colorIdx = 0,
                    isDefault = true,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        }
        // Avoid duplicates for extra profiles — match names that already exist.
        val wantedNames = extraProfiles.map { it.first }.toSet()
        if (wantedNames.isEmpty()) return
        val existingNames = profileDao.allNames().filter { it in wantedNames }.toSet()
        for ((name, emoji, colorIdx) in extraProfiles) {
            if (name in existingNames) continue
            val now = instantToEpochMillis(clock.now())
            profileDao.upsert(
                ProfileEntity(
                    id = ProfileId.generate().value,
                    name = name,
                    emoji = emoji,
                    colorIdx = colorIdx,
                    isDefault = false,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        }
    }
}

// ─── Mapping ───────────────────────────────────────────────────────────────────

private fun ProfileEntity.toDomain(): Profile =
    Profile(
        id = ProfileId.fromString(id),
        name = name,
        emoji = emoji,
        colorIdx = colorIdx,
        isDefault = isDefault,
        createdAt = Instant.fromEpochMilliseconds(createdAt),
        updatedAt = Instant.fromEpochMilliseconds(updatedAt),
    )

private fun Profile.toEntity(): ProfileEntity =
    ProfileEntity(
        id = id.value,
        name = name,
        emoji = emoji,
        colorIdx = colorIdx,
        isDefault = isDefault,
        createdAt = instantToEpochMillis(createdAt),
        updatedAt = instantToEpochMillis(updatedAt),
    )

private fun instantToEpochMillis(instant: Instant): Long = instant.toEpochMilliseconds()

// ─── The refusal ─────────────────────────────────────────────────────────────

/**
 * A profile of another account, named by a delete that belongs to this one.
 *
 * A profile row is found by its id, and the id alone does not say whose profile
 * it is. The delete of a profile belongs to an **account** — a profile is a
 * namespace of an account — so the row has to belong to that account too. When it
 * does not, the delete is refused: it changes nothing, and the caller — the sync
 * path — turns the refusal into a retryable failure, which holds the cursor where
 * it is and offers the event again in the cycle of the account it belongs to.
 */
class ProfileOwnedByAnotherAccountException(profileId: String, owner: String) :
    IllegalStateException(
        "The profile $profileId does not belong to the account $owner: the delete of a " +
            "namespace must not take the profile of another account away",
    )

/**
 * A profile row that does not say whose profile it is.
 *
 * The row of a profile carries the account it belongs to, and a row whose owner is
 * not known carries nothing: it cannot confirm that it belongs to the account the
 * delete names, and a missing confirmation is not a confirmation. The delete of a
 * namespace is therefore refused — the profile stays, and the caller — the sync
 * path — turns the refusal into a retryable failure, which holds the cursor where
 * it is and offers the event again in the cycle of the account it belongs to.
 */
class ProfileOwnerUnknownException(profileId: String, owner: String) :
    IllegalStateException(
        "The profile $profileId does not say whose profile it is: a delete of the " +
            "namespace of the account $owner must not take a profile whose owner is " +
            "unknown away",
    )
