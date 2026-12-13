@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.core.repository

import com.singularity.todo.core.auth.CurrentUser
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.database.AgendaViewEntity
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.agenda.data.SavedAgendaViewsRepositoryImpl
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.FakeProfileRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.time.Clock

/**
 * The behaviour contract of the ambient identity, checked against the implementation
 * the app binds.
 *
 * ## Why the contract is checked at all
 *
 * `core/repository` used to name one feature's implementation, so the profile
 * feature's semantics became the semantics of every repository in the app. The
 * ambient identity is now a port — [CurrentUserContext] — and the Profile feature
 * implements it. A port with three reads is only neutral if the three reads mean
 * what the port says they mean, and that is a property of the *implementation*, not
 * of the interface: nothing in the type system says that the eagerly seeded flow is
 * correct before the first collection, or that the live flow answers with the truth
 * at collection time.
 *
 * So this file pins the three reads against the real implementation:
 *
 * - [CurrentUserContext.scopedUserId] — seeded eagerly, so a one-shot write has an
 *   identity at the moment it runs. It lags a switch by up to one dispatch.
 * - [CurrentUserContext.liveScopedUserId] — derived from the session and the active
 *   profile, so it is true at collection time. Anything reactive uses it.
 * - [CurrentUserContext.current] — the imperative read of the seeded flow.
 *
 * ADR `2026-12-13-the-ambient-identity-is-a-neutral-port`.
 */
@Tag("fast")
class CurrentUserContextContractTest {
    private val localUserId = UserId.fromString("u-1")
    private val agentProfile = ProfileId.fromString("agent")

    private val scopedUserId = UserId.fromString("agent/u-1")

    /**
     * The identity, wired the way the app wires it.
     *
     * The session's collector runs on an unconfined dispatcher, so the identity is
     * seeded before this function returns: the point of the eager seed is that a
     * caller reading it *before* the first collection gets the truth, and a test
     * that had to advance a scheduler to see it would be testing the scheduler.
     */
    private fun newContext(
        scope: CoroutineScope,
        profiles: FakeProfileRepository = FakeProfileRepository(),
        dispatcher: CoroutineDispatcher,
    ): ProfileAwareCurrentUser {
        val auth = FakeAuthRepository(initialSession = Session.Anonymous(localUserId))
        val currentUser = CurrentUser(auth, CoroutineScope(SupervisorJob() + dispatcher))
        return ProfileAwareCurrentUser(currentUser, profiles, scope)
    }

    @Test
    fun `the scoped identity is seeded before anything collects it`() =
        runTest {
            val context = newContext(backgroundScope, dispatcher = UnconfinedTestDispatcher(testScheduler))

            assertEquals(
                localUserId.value,
                context.scopedUserId.value.value,
                "the eagerly seeded identity must be correct before the first collection — " +
                    "a caller that reads it in the first moments of the app's life would " +
                    "otherwise write under the anonymous seed",
            )
            assertEquals(
                localUserId.value,
                context.current.value,
                "the imperative read is the seeded read — one identity, read two ways",
            )
        }

    @Test
    fun `a profile switch moves the scoped identity`() =
        runTest {
            val profiles = FakeProfileRepository()
            val context = newContext(backgroundScope, profiles, UnconfinedTestDispatcher(testScheduler))

            profiles.switchTo(agentProfile)
            runCurrent()

            assertEquals(
                scopedUserId.value,
                context.scopedUserId.value.value,
                "a profile switch must move the scoped identity to the profile's namespace",
            )
            assertEquals(scopedUserId.value, context.current.value)
        }

    @Test
    fun `the seeded identity lags a switch by one dispatch`() =
        runTest {
            val profiles = FakeProfileRepository()
            val context = newContext(backgroundScope, profiles, UnconfinedTestDispatcher(testScheduler))

            profiles.switchTo(agentProfile)

            // The collector behind the seeded flow has not run yet. This is the
            // documented trade — and the reason the live flow exists at all: a
            // subscription that starts right after a switch would otherwise see the
            // previous identity.
            assertEquals(
                localUserId.value,
                context.scopedUserId.value.value,
                "the seeded identity is seeded eagerly and corrected by a collector, so it " +
                    "lags a switch — pinning that lag is what makes the live flow's " +
                    "existence a decision rather than an accident",
            )

            runCurrent()

            assertEquals(scopedUserId.value, context.scopedUserId.value.value)
        }

    @Test
    fun `the live identity never answers with the previous profile`() =
        runTest {
            val profiles = FakeProfileRepository()
            val context = newContext(backgroundScope, profiles, UnconfinedTestDispatcher(testScheduler))

            profiles.switchTo(agentProfile)

            assertEquals(
                scopedUserId.value,
                context.liveScopedUserId.first().value,
                "the live identity is derived from the session and the active profile, so it " +
                    "answers with the truth at collection time — a subscription that " +
                    "starts right after the switch must not see the old namespace",
            )
            assertNotEquals(
                localUserId.value,
                context.liveScopedUserId.first().value,
                "the live identity must not report the identity the profile switch replaced",
            )
        }

    @Test
    fun `a reactive subscription follows the identity to the new profile`() =
        runTest {
            val profiles = FakeProfileRepository()
            val context = newContext(backgroundScope, profiles, UnconfinedTestDispatcher(testScheduler))
            val repository = SavedAgendaViewsRepositoryImpl(db.agendaViewDao(), context, Clock.System)

            db.agendaViewDao().upsert(view("view-local", localUserId.value, "Local"))
            db.agendaViewDao().upsert(view("view-agent", scopedUserId.value, "Agent"))

            // The first emission is the signal that the subscription is live: the
            // switch must not happen before it, or the test would prove nothing
            // about the switch — it would prove that the first query was already
            // scoped to the new profile.
            val firstEmission = CompletableDeferred<Unit>()
            val emissions =
                async {
                    repository
                        .observeAll()
                        .onEach { firstEmission.complete(Unit) }
                        .take(2)
                        .toList()
                }

            firstEmission.await()
            profiles.switchTo(agentProfile)
            runCurrent()

            val seen = emissions.await().map { list -> list.map { it.name } }

            assertEquals(
                listOf(listOf("Local"), listOf("Agent")),
                seen,
                "a reactive subscription must follow the identity to the new profile's " +
                    "namespace — a subscription that stays on the old one shows the user " +
                    "another profile's rows",
            )
        }

    @Test
    fun `the write guard refuses an entity of another user`() =
        runTest {
            val context = newContext(backgroundScope, dispatcher = UnconfinedTestDispatcher(testScheduler))

            assertFailsWith<CrossUserWriteException> {
                context.assertCanWrite(entityId = "entity-1", entityUserId = UserId.fromString("somebody-else"))
            }

            // The two stamps that are allowed: the current identity, and the
            // anonymous one — an unstamped entity is what a caller that does not
            // know the identity yet holds.
            context.assertCanWrite(entityId = "entity-1", entityUserId = localUserId)
            context.assertCanWrite(entityId = "entity-1", entityUserId = UserId.anonymous)
        }

    // ─── The database the reactive subscription reads ───────────────────────────

    private fun view(
        id: String,
        userId: String,
        name: String,
    ) = AgendaViewEntity(
        id = id,
        userId = userId,
        name = name,
        sectionsJson = """{"title":"Test","sections":[]}""",
        createdAt = 0L,
        updatedAt = 0L,
    )

    private val fixture = DatabaseTestFixture.inMemory()
    private val db: AppDatabase by lazy { fixture.database() }
}
