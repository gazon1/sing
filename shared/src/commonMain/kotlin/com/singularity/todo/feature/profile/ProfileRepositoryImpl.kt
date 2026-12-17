package com.singularity.todo.feature.profile

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.singularity.todo.core.database.AfterCommitFailure
import com.singularity.todo.core.database.ProfileDao
import com.singularity.todo.core.database.ProfileEntity
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.SyncOutboxDao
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
 * @property currentAccountIdProvider the account that owns the profiles, or null when
 *   nobody is signed in. The owner is what the lifecycle feed is keyed by, so a
 *   profile change that happens before the sign-in is not queued for an account that
 *   does not exist yet.
 * @property lifecycleJournalProvider the account-level journal of profile lifecycle
 *   changes. Null when the process has none — the local change then stays local.
 */
data class ProfileRepositoryCollaborators(
    val contentResetterProvider: () -> ContentResetter? = { null },
    val currentUserProvider: () -> ProfileAwareCurrentUser? = { null },
    val syncOutboxDaoProvider: () -> SyncOutboxDao? = { null },
    val unitOfWorkProvider: () -> UnitOfWork? = { null },
    val currentAccountIdProvider: () -> String? = { null },
    val lifecycleJournalProvider: () -> ProfileLifecycleJournal? = { null },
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

    /** The account the profiles belong to, and what that account says about them. */
    private val account = ProfileAccountScope(collaborators)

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
            // The server refuses a blank name, so a profile that carries one would
            // queue an operation that can never be delivered.
            Profile.validateName(item.name)
            val ownerId = account.accountId()
            account.inTransaction {
                account.rejectTombstoned(ownerId, item.id)
                profileDao.upsert(item.toEntity().copy(userId = ownerId))
                account.journalUpsert(ownerId, item)
            }
            item
        }

    override suspend fun update(item: Profile): Result<Profile> =
        runCatchingCancellable {
            Profile.validateName(item.name)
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
            val ownerId = existing.userId ?: account.accountId()
            account.inTransaction {
                account.rejectTombstoned(ownerId, item.id)
                profileDao.upsert(updated)
                account.journalUpsert(ownerId, updated.toDomain())
            }
            updated.toDomain()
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
     * before the delete is counted by it, and a change committed after it belongs to
     * a profile that is already gone rather than to one that was deleted on a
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
                account.ownerId()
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
                                wipeProfile(profileId, owner, registerAfterCommit)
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
     * The delete itself: the profile's content first, then the profile's row.
     *
     * The content goes first so that the rows do not orphan under the profile's
     * scoped userId. The reset is asked for by the scoped id of the profile being
     * deleted, not through the ambient active profile: the profile being deleted is
     * not necessarily the one this process works as, and a switch in the middle of
     * the delete would move the ground under it.
     *
     * The [registerAfterCommit] of the transaction this delete runs in is handed to
     * the resetter: the files of the deleted attachments are deleted when this
     * transaction commits, and not before — a rollback brings the rows back, and it
     * cannot bring the files back.
     */
    private suspend fun wipeProfile(
        id: ProfileId,
        owner: String,
        registerAfterCommit: (suspend () -> Unit) -> Unit,
    ) {
        collaborators
            .contentResetterProvider()
            ?.resetContentFor(scopedUserIdFor(id, UserId(owner)), registerAfterCommit)
        profileDao.deleteById(id.value)
        // The lifecycle journal is written in the same transaction as the delete: a
        // deletion that is rolled back must not leave the account believing the
        // profile is gone, and a deletion that is committed must never be lost.
        collaborators.lifecycleJournalProvider()?.recordDelete(owner, id)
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
            account.ownerId()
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

    /**
     * Applies the active-profile half of a remote deletion.
     *
     * The tombstone names the profile that is gone; this moves the process off it
     * and onto the fallback the caller picked, and leaves the process alone when it
     * was working as another profile — a deletion on another device is not a reason
     * to move a device that is working as something else.
     */
    override suspend fun activateAfterRemoteDeletion(
        deletedId: ProfileId,
        fallbackId: ProfileId,
    ): Result<Unit> =
        runCatchingCancellable {
            if (_activeProfileId.value == deletedId) {
                _activeProfileId.value = fallbackId
                activeProfileState?.write(fallbackId)
            }
        }

    override suspend fun findByName(name: String): Profile? = profileDao.findByName(name)?.toDomain()

    override suspend fun ensureDefaults(extraProfiles: List<Triple<String, String, Int>>) {
        val ownerId = account.accountId()
        // Idempotent: if a default profile already exists, leave it. A tombstoned
        // default id is never recreated; the fallback gets a fresh id instead.
        if (profileDao.getDefault() == null) {
            val defaultId =
                if (ownerId != null &&
                    collaborators.lifecycleJournalProvider()?.isTombstoned(ownerId, ProfileId.default) == true
                ) {
                    ProfileId.generate()
                } else {
                    ProfileId.default
                }
            val profile =
                Profile(
                    id = defaultId,
                    name = "Personal",
                    emoji = "🏠",
                    colorIdx = 0,
                    isDefault = true,
                    createdAt = clock.now(),
                    updatedAt = clock.now(),
                )
            account.inTransaction {
                profileDao.upsert(profile.toEntity().copy(userId = ownerId))
                account.journalUpsert(ownerId, profile)
            }
        }
        // Avoid duplicates for extra profiles — match names that already exist.
        val wantedNames = extraProfiles.map { it.first }.toSet()
        if (wantedNames.isEmpty()) return
        val existingNames = profileDao.allNames().filter { it in wantedNames }.toSet()
        for ((name, emoji, colorIdx) in extraProfiles) {
            if (name in existingNames) continue
            val profile =
                Profile(
                    id = ProfileId.generate(),
                    name = name,
                    emoji = emoji,
                    colorIdx = colorIdx,
                    isDefault = false,
                    createdAt = clock.now(),
                    updatedAt = clock.now(),
                )
            account.inTransaction {
                profileDao.upsert(profile.toEntity().copy(userId = ownerId))
                account.journalUpsert(ownerId, profile)
            }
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
