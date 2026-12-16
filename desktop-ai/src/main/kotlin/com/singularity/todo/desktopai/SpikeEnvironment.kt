package com.singularity.todo.desktopai

import ai.koog.agents.core.tools.Tool
import com.singularity.todo.core.auth.AuthRepository
import com.singularity.todo.core.auth.CurrentUser
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.ids.ProposalId
import com.singularity.todo.core.ids.ProposalItemId
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.platform.JvmHostEnvironment
import com.singularity.todo.core.platform.systemTimeZone
import com.singularity.todo.feature.ai.tools.AdrStorage
import com.singularity.todo.feature.ai.tools.CreateTagTool
import com.singularity.todo.feature.ai.tools.ListAdrsTool
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.profile.Profile
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.feature.profile.domain.port.ProfileDeleteOutcome
import com.singularity.todo.feature.profile.domain.port.ProfileRepository
import com.singularity.todo.feature.proposals.domain.model.AiProposal
import com.singularity.todo.feature.proposals.domain.model.DecidedActor
import com.singularity.todo.feature.proposals.domain.model.ProposalItem
import com.singularity.todo.feature.proposals.domain.model.ProposalItemKind
import com.singularity.todo.feature.proposals.domain.model.ProposalItemStatus
import com.singularity.todo.feature.proposals.domain.port.ProposalRepository
import com.singularity.todo.feature.tasks.domain.model.TaskId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlin.time.Clock

/**
 * The application's canonical tools, as the spike runs them.
 *
 * Nothing here is a tool of the spike's own: [ListAdrsTool] and [CreateTagTool] are the
 * application's own classes, and the catalogue ([com.singularity.todo.feature.ai.McpToolCatalog])
 * says how each of them writes. The spike only adapts them.
 */
object SpikeEnvironment {
    /**
     * The tool set: one reader and one writer.
     *
     * The reader reads the project's own decision records — real files, no database. The
     writer proposes a tag, which is the application's proposal path: nothing is
     * created until a human confirms it.
     */
    fun tools(
        scope: CoroutineScope,
        proposals: ProposalRepository = FakeProposalRepository(),
    ): List<Tool<*, *>> {
        val storage = AdrStorage(host = JvmHostEnvironment(), clock = Clock.System, timeZone = systemTimeZone)
        return listOf(
            ListAdrsTool(storage),
            CreateTagTool(
                proposals = proposals,
                currentUser = currentUser(scope),
                clock = Clock.System,
            ),
        )
    }

    /** The identity the spike's tools act under. */
    fun currentUser(scope: CoroutineScope): ProfileAwareCurrentUser =
        ProfileAwareCurrentUser(
            currentUser = CurrentUser(FakeAuthRepository(), scope),
            profileRepository = FakeProfileRepository(),
            scope = scope,
        )
}

/**
 * A proposal repository that keeps proposals in memory.
 *
 * The spike needs no database: it needs to see that a proposal was created when a
 * human approved it, and that none was created when nobody did. Everything else the
 * interface asks for is a question the spike never asks.
 */
class FakeProposalRepository : ProposalRepository {
    /** The proposals that were saved. */
    val saved: MutableList<AiProposal> = mutableListOf()

    /** When true, [save] never returns — the shape of a tool call that hangs. */
    var blockOnSave: Boolean = false

    /** Set when a save was cut short — the shape of a cancelled tool call. */
    var interrupted: Boolean = false

    private val saveStarted = java.util.concurrent.CountDownLatch(1)
    private val saveInterrupted = java.util.concurrent.CountDownLatch(1)

    /**
     * Waits until a save has begun.
     *
     * A test that wants to cancel a run has to know the run is inside the tool
     * before it cancels it: cancelling a run that has not started yet proves
     * nothing about cancellation.
     */
    fun awaitSaveStarted(timeoutMillis: Long = 5_000): Boolean =
        saveStarted.await(timeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS)

    /**
     * Waits until a save has been cut short.
     *
     * A cancellation is not instantaneous: the run is interrupted, and the tool
     * that was inside the database call has to notice. A test that asserts on the
     * fact has to wait for it, with a bound — an unbounded wait is a test that
     * hangs instead of failing.
     */
    fun awaitInterrupted(timeoutMillis: Long = 5_000): Boolean =
        saveInterrupted.await(timeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS)

    override suspend fun save(proposal: AiProposal): Result<Unit> {
        saveStarted.countDown()
        if (blockOnSave) {
            try {
                awaitCancellation()
            } finally {
                // The save never completed: the run was cancelled while it was in
                // flight. The fact is recorded here, so a test can wait for it.
                interrupted = true
                saveInterrupted.countDown()
            }
        }
        saved += proposal
        return Result.success(Unit)
    }

    override fun watchProposalsForTask(taskId: TaskId): Flow<List<AiProposal>> = flowOf(emptyList())

    override fun watchProposalsForNote(noteId: NoteId): Flow<List<AiProposal>> = flowOf(emptyList())

    override fun watchProposal(id: ProposalId): Flow<AiProposal?> = emptyFlow()

    override fun watchWaitingProposals(): Flow<List<AiProposal>> = flowOf(emptyList())

    override suspend fun getItem(id: ProposalItemId): ProposalItem? = null

    override suspend fun updatePendingItem(
        id: ProposalItemId,
        kind: ProposalItemKind,
        userId: UserId,
    ): Result<ProposalItem?> = Result.success(null)

    override suspend fun claim(
        id: ProposalItemId,
        status: ProposalItemStatus,
        expected: ProposalItemStatus,
        actor: DecidedActor,
        reason: String?,
        userId: UserId,
    ): ProposalItem? = null

    override suspend fun release(
        id: ProposalItemId,
        userId: UserId,
    ): Result<Unit> = Result.success(Unit)

    override suspend fun refreshStatus(
        proposalId: ProposalId,
        userId: UserId,
    ): Result<Unit> = Result.success(Unit)

    override suspend fun retract(
        id: ProposalId,
        userId: UserId,
    ): Result<Unit> = Result.success(Unit)

    override suspend fun rejectedFingerprints(
        userId: UserId,
        limit: Int,
    ): List<String> = emptyList()
}

/** A profile repository with one profile, the default one. */
class FakeProfileRepository : ProfileRepository {
    private val active = MutableStateFlow(ProfileId.default)

    override val activeProfileId: StateFlow<ProfileId> = active

    override fun activeProfile(): Flow<Profile> = flowOf(Profile.createDefault(Clock.System))

    override fun observeAll(): Flow<List<Profile>> = flowOf(listOf(Profile.createDefault(Clock.System)))

    override fun observe(id: ProfileId): Flow<Profile?> = emptyFlow()

    override suspend fun get(id: ProfileId): Profile? = null

    override suspend fun create(item: Profile): Result<Profile> = Result.success(item)

    override suspend fun update(item: Profile): Result<Profile> = Result.success(item)

    override suspend fun delete(id: ProfileId): Result<Unit> = Result.success(Unit)

    override suspend fun switchTo(id: ProfileId): Result<Unit> = Result.success(Unit)

    override suspend fun findByName(name: String): Profile? = null

    override suspend fun ensureDefaults(extraProfiles: List<Triple<String, String, Int>>) = Unit

    override suspend fun unsentChangeCount(profileId: ProfileId): Int = 0

    override suspend fun deleteWithUnsentChanges(
        profileId: ProfileId,
        expectedUnsentChanges: Int,
    ): Result<ProfileDeleteOutcome> =
        Result.failure(UnsupportedOperationException("The spike does not delete profiles."))
}

/** An auth repository with one local session and no network. */
class FakeAuthRepository : AuthRepository {
    override val currentSession: StateFlow<Session> =
        MutableStateFlow(Session.Anonymous(UserId.fromString("spike")))

    override val isLoading: StateFlow<Boolean> = MutableStateFlow(false)

    override suspend fun signUp(
        email: String,
        password: String,
    ): Result<Unit> = Result.failure(UnsupportedOperationException("The spike does not sign up."))

    override suspend fun signIn(
        email: String,
        password: String,
    ): Result<Unit> = Result.failure(UnsupportedOperationException("The spike does not sign in."))

    override suspend fun startLocalSession(): Result<Unit> = Result.success(Unit)

    override suspend fun signOut(): Result<Unit> = Result.success(Unit)

    override suspend fun updatePassword(newPassword: String): Result<Unit> =
        Result.failure(UnsupportedOperationException("The spike has no password."))

    override suspend fun sendMagicLink(email: String): Result<Unit> =
        Result.failure(UnsupportedOperationException("The spike sends no mail."))

    override suspend fun verifyMagicLink(
        email: String,
        token: String,
    ): Result<Unit> = Result.failure(UnsupportedOperationException("The spike verifies no mail."))
}
