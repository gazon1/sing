package com.singularity.todo.feature.profile

import co.touchlab.kermit.Logger
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.observability.reportingScope
import com.singularity.todo.core.ui.AppMviDiagnostics
import com.singularity.todo.core.ui.MviIntent
import com.singularity.todo.core.ui.MviViewModel
import com.singularity.todo.feature.profile.domain.port.ProfileRepository
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Clock

data class ProfileSwitcherUiState(
    val profiles: ImmutableList<Profile> = persistentListOf(),
    val activeProfileId: ProfileId = ProfileId.default,
    val isLoading: Boolean = true,
    /** Non-null when the last mutation failed. */
    val errorMessage: String? = null,
    /**
     * The delete that is waiting for the user's answer, and what it would cost.
     *
     * Non-null while the profile holds changes the server has not seen. The
     * profile is *not* deleted while this is set: the screen asks first, and
     * the answer arrives as [ProfileSwitcherIntent.ConfirmDelete] or
     * [ProfileSwitcherIntent.DismissDeleteWarning].
     */
    val deleteWarning: ProfileDeleteWarning? = null,
)

/**
 * A profile whose delete is held back until the user has seen what would be lost.
 *
 * @property profileId the profile the warning is about.
 * @property profileName its name, so the warning can say which profile it is.
 * @property unsentChanges how many of the profile's changes are still waiting
 *   to be sent. They are lost if the profile goes: the queue is per profile,
 *   and a profile that no longer exists is never the active one again.
 */
data class ProfileDeleteWarning(val profileId: ProfileId, val profileName: String, val unsentChanges: Int)

/**
 * One delete request, and the profile it is about.
 *
 * The token in [ProfileSwitcherViewModel]'s table of the deletes in flight: a
 * count that comes back after its request was answered is told apart from
 * one that is still wanted, because it is not the same request.
 *
 * A request owns the operation from the moment it is registered until the
 * profile is gone. The registration is not released between the check and the
 * delete: a request that arrives while the repository is deleting must find
 * the profile busy, or the profile is deleted twice.
 *
 * Every hand-over — to the user's answer, to the delete itself — is a new
 * token, and the token in the table is the one of the phase that is running
 * now. A token that finishes late therefore cannot release the registration
 * of the phase that came after it: the table holds a different token.
 */
private class PendingDelete(val profileId: ProfileId, val stage: DeleteStage)

/**
 * The stages a delete goes through.
 *
 * The stage says who owns the operation now: the ViewModel while it counts,
 * the user while the warning stands, and the repository while the profile is
 * being deleted. The stage is fixed for the life of a token, so a phase that
 * ends late cannot change what the phase after it is doing.
 */
private enum class DeleteStage {
    /** The queue is being counted. */
    Counting,

    /** The user has been warned and has not answered yet. */
    AwaitingConfirmation,

    /** The profile is being deleted. */
    Deleting,
}

/**
 * Profile switcher dialog ViewModel.
 *
 * Owns: all profiles and the active profile ID.
 * Triggers: profile creation, profile switch, profile deletion.
 *
 * @see ProfileSwitcherUiState
 */
class ProfileSwitcherViewModel(
    private val profileRepository: ProfileRepository,
    // Stamps a newly created profile. Defaults to the system clock so the DI
    // binding and any existing construction site keep working, but it is a
    // parameter, so a test can choose the value it then asserts (#91).
    private val clock: Clock,
    crashReporter: CrashReportingPort = NoOpCrashReportingPort(),
    scope: AutoCloseableCoroutineScope = reportingScope(crashReporter),
) : MviViewModel<ProfileSwitcherUiState, ProfileSwitcherIntent, Nothing>(
        initialState = ProfileSwitcherUiState(),
        diagnostics = AppMviDiagnostics(crashReporter),
        scope = scope,
    ) {
    private val log = Logger.withTag("ProfileSwitcherViewModel")

    private val _errorMessage = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    /**
     * The delete that is waiting for the user's answer.
     *
     * It is a flow of its own, not a field written straight into the state:
     * the state is rebuilt from [combine] every time the profile list, the
     * active profile or the error message change, and a warning written into
     * the state from the outside would be wiped by the next of those — the
     * warning would appear for a moment and then be gone, and the user would
     * be asked to confirm a delete that no longer waits for anything.
     */
    private val _deleteWarning = kotlinx.coroutines.flow.MutableStateFlow<ProfileDeleteWarning?>(null)

    /**
     * Guards the delete handshake: the deletes in flight and the warning the
     * user has to answer.
     *
     * It is one lock for both, because the rule the delete rests on — "a
     * confirmation applies to the warning the user has seen" — can only hold
     * if reading that warning and consuming it happen together. It is local
     * to this ViewModel: no other component has a say in a profile's delete.
     */
    private val deleteMutex = Mutex()

    /**
     * The deletes that are in flight, keyed by the profile they are about.
     *
     * A delete is in flight from the moment its count starts until the profile
     * is gone, the count failed, or the warning the user was shown was
     * dismissed or replaced. The entry is what tells a late count that its
     * request has been answered already — and what keeps a second request for
     * the same profile from becoming a second delete. It is released only by
     * the request that owns it, so a request that finishes late cannot release
     * the registration of a newer one.
     */
    private val deletesInFlight = mutableMapOf<ProfileId, PendingDelete>()

    init {
        // Observe profiles and active profile ID — no addCloseable(scope) needed (MviViewModel handles it)
        vmScope.launch {
            combine(
                profileRepository.observeAll(),
                profileRepository.activeProfileId,
                _errorMessage,
                _deleteWarning,
            ) { profiles, activeId, errorMsg, warning ->
                ProfileSwitcherUiState(
                    profiles = profiles.toImmutableList(),
                    activeProfileId = activeId,
                    isLoading = false,
                    errorMessage = errorMsg,
                    deleteWarning = warning,
                )
            }.collect { state -> setState(state) }
        }
    }

    override fun onIntent(intent: ProfileSwitcherIntent) {
        when (intent) {
            is ProfileSwitcherIntent.DismissError -> _errorMessage.value = null
            is ProfileSwitcherIntent.Create -> create(intent.name, intent.emoji, intent.colorIdx)
            is ProfileSwitcherIntent.Rename -> rename(intent.id, intent.name)
            is ProfileSwitcherIntent.Delete -> delete(intent.id)
            is ProfileSwitcherIntent.ConfirmDelete -> confirmDelete(intent.id)
            is ProfileSwitcherIntent.DismissDeleteWarning -> dismissDeleteWarning()
            is ProfileSwitcherIntent.SwitchTo -> switchTo(intent.id)
        }
    }

    private fun create(
        name: String,
        emoji: String,
        colorIdx: Int,
    ) {
        catchTo("Failed to create profile", { msg -> _errorMessage.value = msg }) {
            val now = clock.now()
            profileRepository.create(
                Profile(
                    id = ProfileId.generate(),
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

    private fun rename(
        id: ProfileId,
        name: String,
    ) {
        catchTo("Failed to rename profile", { msg -> _errorMessage.value = msg }) {
            val profile =
                profileRepository.get(id)
                    ?: return@catchTo Result.failure<Unit>(
                        IllegalArgumentException("Profile not found"),
                    )
            profileRepository.update(profile.copy(name = name))
        }
    }

    /**
     * Deletes the profile — unless it holds changes the server has not seen.
     *
     * Those changes are the user's, and they are lost with the profile: the
     * queue is per profile, so a deleted profile's queued changes are never
     * pushed again. The delete therefore stops at a warning that names how
     * many changes are at stake, and the user decides — that is what
     * [ProfileSwitcherIntent.ConfirmDelete] and
     * [ProfileSwitcherIntent.DismissDeleteWarning] are for.
     *
     * The count is what the delete stands on, so a count that cannot be read
     * stops the delete too. It is not a count of zero: zero says the profile's
     * changes have all been sent, and a delete that reads a failure as zero
     * takes those changes with the profile on the strength of a number nobody
     * produced.
     */
    private fun delete(id: ProfileId) {
        vmScope.launch {
            // The token of the phase that is running now. Every hand-over
            // replaces it, and only the token that is in the table may be
            // released.
            var owned = PendingDelete(id, DeleteStage.Counting)
            val accepted =
                deleteMutex.withLock {
                    if (deletesInFlight.containsKey(id)) {
                        // One delete at a time for a profile: a second request
                        // would count again and delete again, and a delete
                        // against a profile that is already gone is a failure
                        // the user would be shown for a request they made once.
                        false
                    } else {
                        deletesInFlight[id] = owned
                        true
                    }
                }
            if (!accepted) return@launch

            try {
                val unsent = unsentChangesOf(id)
                if (unsent == null) {
                    // The count failed: the profile stays, the user is told
                    // why, and this request is over — they may ask again.
                    return@launch
                }
                if (unsent > 0) {
                    owned = warnBeforeDelete(owned, id, unsent)
                    return@launch
                }
                // Zero changes: the profile goes. The registration is held
                // until the delete is done — a request that arrives while the
                // repository is deleting must not start a second delete.
                val deleting = markDeleting(owned) ?: return@launch
                owned = deleting
                deleteNow(id)
            } finally {
                // The registration belongs to the phase that is running, and
                // only to it. A warning that is still standing keeps it — the
                // user has not answered yet, and the answer is what ends it.
                // Every other ending — a failed count, a cancelled count, a
                // delete that is done — releases it here.
                if (owned.stage != DeleteStage.AwaitingConfirmation) {
                    endDelete(owned)
                }
            }
        }
    }

    /**
     * Shows the warning and hands the request over to the user's answer.
     *
     * The warning is shown only if the request is still the one in flight: a
     * count that comes back after its request was answered must not put a
     * warning back, because the user has already decided.
     *
     * @return the token of the phase that is running now — the one waiting
     *   for the user's answer, or the one that was counting, if the request
     *   was answered while it counted.
     */
    private suspend fun warnBeforeDelete(
        request: PendingDelete,
        id: ProfileId,
        unsent: Int,
    ): PendingDelete {
        val name = profileRepository.get(id)?.name ?: id.value
        return deleteMutex.withLock {
            if (deletesInFlight[id] !== request) {
                // The request was answered while it was counting: it is over,
                // and it is not the one in flight any more.
                request
            } else {
                // The warning is one slot: the delete it replaces is over.
                clearWarning(keep = id)
                val awaiting = PendingDelete(id, DeleteStage.AwaitingConfirmation)
                deletesInFlight[id] = awaiting
                _deleteWarning.value = ProfileDeleteWarning(id, name, unsent)
                awaiting
            }
        }
    }

    /**
     * Hands the request over to the delete that is happening now.
     *
     * @return the token of the delete that is happening now, or null when the
     *   request was answered while it was counting — such a request does not
     *   delete anything.
     */
    private suspend fun markDeleting(request: PendingDelete): PendingDelete? =
        deleteMutex.withLock {
            if (deletesInFlight[request.profileId] === request) {
                val deleting = PendingDelete(request.profileId, DeleteStage.Deleting)
                deletesInFlight[request.profileId] = deleting
                deleting
            } else {
                null
            }
        }

    /**
     * How many of [id]'s changes are still waiting to be sent — or null when
     * that cannot be read.
     *
     * Null is not zero. Zero is a claim about the queue, and a queue that could
     * not be read makes no claim: the profile's changes may well be waiting,
     * and deleting the profile would strand them. So a failure stops the
     * delete and tells the user why.
     *
     * A cancellation is not a failure: it is structured concurrency working, it
     * is not the user's problem, and it travels on rather than being turned
     * into a message.
     */
    private suspend fun unsentChangesOf(id: ProfileId): Int? =
        try {
            profileRepository.unsentChangeCount(id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") failure: Exception,
        ) {
            log.w { "Could not count the unsent changes of ${id.value}: ${failure.message}" }
            _errorMessage.value = "Could not check the profile for unsent changes, so it was not deleted"
            null
        }

    /**
     * Deletes the profile the warning was about — and only that one.
     *
     * A confirmation is an answer to a warning the user has seen. A
     * confirmation without one, or one about another profile, is not an
     * answer: it must not delete anything, or the queue check the warning
     * stands for is bypassed by a stray intent.
     *
     * The warning is read and consumed together, so a second confirmation
     * that arrives while the first is still being handled finds nothing to
     * confirm — and the profile is deleted once, not twice.
     */
    private fun confirmDelete(id: ProfileId) {
        vmScope.launch {
            val deleting =
                deleteMutex.withLock {
                    val warning = _deleteWarning.value
                    val pending = deletesInFlight[id]
                    if (warning == null || warning.profileId != id || pending == null) {
                        null
                    } else {
                        // The warning is consumed; the registration is not.
                        // The profile is still being deleted, and a request
                        // that arrives now must find it busy — the delete has
                        // its own token, and it holds the registration until
                        // the profile is gone.
                        _deleteWarning.value = null
                        val token = PendingDelete(id, DeleteStage.Deleting)
                        deletesInFlight[id] = token
                        token
                    }
                }
            if (deleting == null) return@launch
            try {
                deleteNow(id)
            } finally {
                endDelete(deleting)
            }
        }
    }

    /** Drops the warning: the profile stays, with everything it held. */
    private fun dismissDeleteWarning() {
        vmScope.launch {
            deleteMutex.withLock { clearWarning() }
        }
    }

    /**
     * Ends the in-flight delete of [request] — if it is still the one in flight.
     *
     * A count that arrives after its request was answered must not put a
     * warning back: the user has already decided, and a warning that
     * reappears after the answer is a question asked twice. A request that
     * finishes late must not release the registration of a newer request for
     * the same profile either — that one is still the one in flight.
     *
     * The release happens even when the request was cancelled: a registration
     * is not a lock, and a cancelled request must not leave the profile blocked
     * for every attempt that comes after it.
     */
    private suspend fun endDelete(request: PendingDelete) {
        withContext(NonCancellable) {
            deleteMutex.withLock {
                if (deletesInFlight[request.profileId] === request) {
                    deletesInFlight.remove(request.profileId)
                }
            }
        }
    }

    /**
     * Clears the warning slot, and with it the request the warning was about.
     *
     * @param keep the profile whose delete must stay in flight — the one
     *   the warning is being replaced for.
     */
    private fun clearWarning(keep: ProfileId? = null) {
        val warning = _deleteWarning.value
        _deleteWarning.value = null
        if (warning != null && warning.profileId != keep) {
            val pending = deletesInFlight[warning.profileId]
            // The request the warning was about is answered by its
            // replacement, so its registration goes with it. A request that
            // is not waiting for an answer is not the warning's to end.
            if (pending != null && pending.stage == DeleteStage.AwaitingConfirmation) {
                deletesInFlight.remove(warning.profileId)
            }
        }
    }

    private suspend fun deleteNow(id: ProfileId) {
        catchTo("Failed to delete profile", { msg -> _errorMessage.value = msg }) {
            profileRepository.delete(id).onFailure { log.w { "Failed to delete profile ${id.value}" } }
        }.join()
    }

    private fun switchTo(id: ProfileId) {
        catchTo("Failed to switch profile", { msg -> _errorMessage.value = msg }) {
            profileRepository
                .switchTo(id)
                .onFailure { log.w { "Failed to switch to profile ${id.value}" } }
        }
    }
}

/** Intent sealed interface for ProfileSwitcherViewModel. */
sealed interface ProfileSwitcherIntent : MviIntent {
    data class Create(val name: String, val emoji: String, val colorIdx: Int) : ProfileSwitcherIntent

    data class Rename(val id: ProfileId, val name: String) : ProfileSwitcherIntent

    data class Delete(val id: ProfileId) : ProfileSwitcherIntent

    /** Deletes the profile even though it holds unsent changes. */
    data class ConfirmDelete(val id: ProfileId) : ProfileSwitcherIntent

    /** Keeps the profile: the warning is dropped and nothing is deleted. */
    data object DismissDeleteWarning : ProfileSwitcherIntent

    data class SwitchTo(val id: ProfileId) : ProfileSwitcherIntent

    data object DismissError : ProfileSwitcherIntent
}
