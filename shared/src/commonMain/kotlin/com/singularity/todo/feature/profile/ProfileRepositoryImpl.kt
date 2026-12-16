package com.singularity.todo.feature.profile

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import co.touchlab.kermit.Logger
import com.singularity.todo.core.database.AfterCommitFailure
import com.singularity.todo.core.database.ProfileDao
import com.singularity.todo.core.database.ProfileEntity
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.ids.UserId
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
 */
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

    private val log = Logger.withTag("ProfileRepositoryImpl")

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
                    syncRepository.enqueue(document, scope).onFailure { failure ->
                        log.e(failure) {
                            "the profile ${item.id.value} is saved locally and its document was " +
                                "not queued: the other devices will not learn about it"
                        }
                    }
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
                    syncRepository.enqueue(document, scope).onFailure { failure ->
                        log.e(failure) {
                            "the profile ${domain.id.value} is saved locally and its document was " +
                                "not queued: the other devices will not learn about it"
                        }
                    }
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
            val owner =
                collaborators
                    .currentUserProvider()
                    ?.userId
                    ?.value
                    ?.value
                    ?: error(
                        "No current user is available to count the unsent changes of ${profileId.value}",
                    )
            val outcome =
                try {
                    unitOfWork.writeWithAfterCommit { registerAfterCommit ->
                        val profile = profileDao.getById(profileId.value)
                        if (profile == null) {
                            // The profile is already gone: there is nothing to delete and
                            // nothing to wipe. A repeated request must not turn into a
                            // second destructive run over content that is not there. The
                            // process still has to stop working as a profile that is not
                            // there, so the switch waits for the commit here too.
                            registerAfterCommit { switchToTheDefaultProfileAfterCommit(profileId) }
                            ProfileDeleteOutcome.Deleted
                        } else if (profile.isDefault || profile.id == ProfileId.default.value) {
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
                        } else if (profileDao.count() <= 1) {
                            error("Cannot delete the last remaining profile")
                        } else {
                            val unsent = outbox.countForScope(owner, profileId.value)
                            if (unsent != expectedUnsentChanges) {
                                // The queue moved since the caller counted it: the profile stays,
                                // and the caller is told what the queue holds now.
                                ProfileDeleteOutcome.UnsentChangesChanged(unsent)
                            } else {
                                // The switch is registered **before** the wipe, so it is the
                                // first thing that waits for the commit: the profile is gone
                                // from the moment the transaction commits, and the work that
                                // follows it — the files, the drafts — may fail or be
                                // cancelled. The process must not go on working as a profile
                                // the database has already forgotten, so the switch cannot be
                                // the thing that a later failure takes away.
                                registerAfterCommit { switchToTheDefaultProfileAfterCommit(profileId) }
                                wipeProfile(profileId, registerAfterCommit)
                                // The row and the tombstone that describes it are written
                                // in the delete's own transaction: the row's removal and
                                // the document that announces it are one step, so a crash
                                // between them cannot leave a deleted profile alive on
                                // every other device.
                                profileDao.deleteById(profileId.value)
                                val tombstone =
                                    ProfileDocument.tombstoneOf(
                                        profile = profile.toDomain(),
                                        owner = UserId.fromString(owner),
                                        deletedAt = clock.now(),
                                    )
                                val scope = SyncScope.account(owner)
                                syncRepository.enqueue(tombstone, scope).onFailure { failure ->
                                    log.e(failure) {
                                        "the profile ${profileId.value} is deleted locally and its " +
                                            "tombstone was not queued: the other devices will not " +
                                            "learn about it"
                                    }
                                }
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
     * Points the process at the default profile, waiting for the commit first.
     *
     * The switch is not allowed to be lost to the cancellation of the caller: the
     * profile is gone from the moment the transaction commits, and a caller that
     * stops listening must not leave the process working as a profile the database
     * has forgotten. So the switch runs outside the cancellation of the caller — the
     * one thing that has to happen after the commit whatever else does not.
     */
    private suspend fun switchToTheDefaultProfileAfterCommit(id: ProfileId) {
        withContext(NonCancellable) {
            switchActiveProfileIfItWasDeleted(id)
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
    ) {
        val currentUser = collaborators.currentUserProvider()
        val previousProfileId = currentUser?.profileId?.value
        try {
            currentUser?.switchToProfileNow(id)
            collaborators.contentResetterProvider()?.resetContent(registerAfterCommit)
        } finally {
            if (previousProfileId != null && previousProfileId != id) {
                currentUser?.switchToProfileNow(previousProfileId)
            }
        }
    }

    /**
     * Points the process at the default profile when the profile it was working as
     * is gone.
     *
     * A process with a fixed profile has no active profile of its own to switch, and
     * no store to switch it in.
     */
    private suspend fun switchActiveProfileIfItWasDeleted(id: ProfileId) {
        if (_activeProfileId.value == id && activeProfileState != null) {
            val default = profileDao.getDefault()
            if (default != null) {
                activeProfileState.write(ProfileId.fromString(default.id))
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
        return dao.countForScope(owner, profileId.value)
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
                wipeProfile(id, registerAfterCommit)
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
