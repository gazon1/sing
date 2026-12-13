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
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeProfileRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

/**
 * The behaviour contract of the ambient identity, checked against the implementation
 * the app binds.
 *
 * ## Why the contract is checked at all
 *
 * core/repository used to name one feature's implementation, so the profile
 * feature's semantics became the semantics of every repository in the app. The
 * ambient identity is now a port — CurrentUserContext — and the Profile feature
 * implements it. A port with three reads is only neutral if the three reads mean
 * what the port says they mean, and that is a property of the implementation,
 * not of the interface: nothing in the type system says that the eagerly seeded
 * flow is correct before the first collection, or that the live flow answers
 * with the truth at collection time.
 *
 * So this file pins what a caller can observe:
 *
 new profile's rows;
 and the anonymous one.
 * - the identity is right before anything collects it;
 * - a profile switch moves it;
 * - the live identity answers with the active profile at collection time;
 * - a repository that subscribes reactively follows the switch, and shows the new profile's rows;
 * - the write guard refuses another user's entity, and allows the current one and the anonymous one.
 *
 * ADR 2026-12-13-the-ambient-identity-is-a-neutral-port.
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
     * caller reading it before the first collection gets the truth, and a test
     * that had to advance a scheduler to see it would be testing the scheduler.
     *
     * The scope is the test's background scope, so the collectors the app starts
     * are stopped when the test ends — a scope of its own would outlive it.
     */
    private fun newContext(
        scope: CoroutineScope,
        profiles: FakeProfileRepository = FakeProfileRepository(),
        dispatcher: CoroutineDispatcher,
    ): ProfileAwareCurrentUser {
        val auth = FakeAuthRepository(initialSession = Session.Anonymous(localUserId))
        val currentUser = CurrentUser(auth, CoroutineScope(scope.coroutineContext + dispatcher))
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
            val before = context.scopedUserId.value.value

            profiles.switchTo(agentProfile)

            // The identity is allowed to lag the switch by a dispatch or two — that
            // lag is the implementation's business, not the caller's. What the
            // caller needs is that the identity *moves*, so the test waits for the
            // move instead of counting the dispatches it took.
            val moved = withTimeout(10.seconds) { context.scopedUserId.first { it.value != before } }

            assertEquals(
                scopedUserId.value,
                moved.value,
                "a profile switch must move the scoped identity to the profile's namespace",
            )
            assertEquals(scopedUserId.value, context.current.value)
        }

    @Test
    fun `the live identity answers with the active profile`() =
        runTest {
            val profiles = FakeProfileRepository()
            val context = newContext(backgroundScope, profiles, UnconfinedTestDispatcher(testScheduler))

            profiles.switchTo(agentProfile)

            assertEquals(
                scopedUserId.value,
                context.liveScopedUserId.first().value,
                "the live identity is derived from the session and the active profile, so it " +
                    "answers with the truth at collection time — a subscription that starts " +
                    "right after the switch must not see the old namespace",
            )
        }

    /**
     * A repository that subscribes reactively follows the profile switch.
     *
     * The subscription starts before the switch and is still running after it, so
     * what is checked is the repository's own emissions: the rows it shows are
     * the rows of the profile that is active now.
     */
    @Test
    fun `a reactive subscription follows the profile switch`() =
        runTest {
            val profiles = FakeProfileRepository()
            val context = newContext(backgroundScope, profiles, UnconfinedTestDispatcher(testScheduler))
            val repository = SavedAgendaViewsRepositoryImpl(db.agendaViewDao(), context, FakeClock())

            db.agendaViewDao().upsert(view("view-local", localUserId.value, "Local"))
            db.agendaViewDao().upsert(view("view-agent", scopedUserId.value, "Agent"))

            // The emissions the repository produces, in the order it produced them.
            // The test waits for the state it expects rather than for a number of
            // emissions: how many times a repository re-emits is not a contract,
            // the rows it shows are.
            val emissions = mutableListOf<List<String>>()

            backgroundScope.launch {
                repository.observeAll().collect { views ->
                    emissions.add(views.map { it.name })
                }
            }

            withTimeout(10.seconds) { while (emissions.isEmpty()) yield() }
            assertEquals(
                listOf("Local"),
                emissions.last(),
                "the subscription must be live on the first profile before the switch — " +
                    "otherwise the switch would prove nothing about it",
            )

            profiles.switchTo(agentProfile)

            withTimeout(10.seconds) { while (emissions.last() != listOf("Agent")) yield() }

            assertEquals(
                listOf("Agent"),
                emissions.last(),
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
        }

    /**
     * The two stamps that are allowed: the current identity, and the anonymous
     * one — an unstamped entity is what a caller that does not know the identity
     * yet holds.
     */
    @Test
    fun `the write guard allows the current and the anonymous identity`() =
        runTest {
            val context = newContext(backgroundScope, dispatcher = UnconfinedTestDispatcher(testScheduler))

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

    @field:AutoClose
    private val fixture = DatabaseTestFixture.inMemory()
    private val db: AppDatabase by lazy { fixture.database() }
}
