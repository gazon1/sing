package com.singularity.todo.feature.recap.data

import com.singularity.todo.core.ids.RecapId
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.repository.CurrentUserContext
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.feature.profile.scopedUserIdFor
import com.singularity.todo.feature.recap.domain.logic.RecapComposer
import com.singularity.todo.feature.recap.domain.logic.RecapWindows
import com.singularity.todo.feature.recap.domain.model.Recap
import com.singularity.todo.feature.recap.domain.model.RecapPeriod
import com.singularity.todo.feature.recap.domain.model.RecapWrite
import com.singularity.todo.feature.recap.domain.usecase.GenerateRecapUseCase
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeProfileRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Instant

/**
 * The recaps belong to the profile they were written for.
 *
 * A generation is three reads: the stored recap of the period, the facts of the
 * window, the write of the record. The profile can change between them — the
 * user switches to the other profile while the facts are being read — and an
 * operation that reads the facts of one profile and writes them into the other
 * puts one person's week into another person's record. The unique index on the
 * recaps does not catch it: the row it wrote is a legal row of the wrong
 * profile.
 *
 * The tests below pin the profile once per operation and watch what the write
 * did.
 */
@Tag("fast")
class RecapProfileIsolationTest {
    private val clock = FakeClock(Instant.parse("2026-03-10T12:00:00Z"))
    private val zone = TimeZone.UTC
    private val window = RecapWindows.windowOf(RecapPeriod.Day, LocalDate(2026, 3, 9), zone)

    @Test
    fun `the recap is written under the profile the operation started in`() =
        runTest {
            val profiles = FakeProfileRepository()
            val currentUser = FakeProfileAwareCurrentUser(profileRepository = profiles)
            val recaps = FakeRecapDao()
            val activity = FakeRecapActivityDao()
            val useCase = generateUseCase(recaps, activity, currentUser)

            profiles.setActiveProfile(workProfile)
            // The user switches to the other profile while the facts are read.
            activity.onRead = { profiles.setActiveProfile(otherProfile) }

            val outcome = useCase(RecapPeriod.Day, window).getOrThrow()

            assertIs<RecapWrite.Written>(outcome, "the recap was written")
            assertEquals(
                listOf(scopedUserIdFor(workProfile, userId).value),
                recaps.writtenFor,
                "the facts of one profile are not written into another one",
            )
        }

    @Test
    fun `the subscription follows the profile the user switched to`() =
        runTest {
            val identity = MutableStateFlow(userId)
            val currentUser = StaleCachedIdentity(identity)
            val recaps = FakeRecapDao()
            val repository = RecapRepositoryImpl(recaps, currentUser)

            val job = launch { repository.watchRecaps().collect { } }
            runCurrent()

            identity.value = UserId.fromString("other-user")
            runCurrent()

            assertEquals(
                listOf(userId.value, "other-user"),
                recaps.watchedFor,
                "the subscription follows the identity that is true now, not the cached one",
            )
            job.cancel()
        }

    @Test
    fun `the recap that is already there is not rewritten`() =
        runTest {
            val recaps = FakeRecapDao()
            val repository = RecapRepositoryImpl(recaps, FakeCurrentUserContext())
            val first = recap("first")
            val second = recap("second")

            val written = repository.save(first).getOrThrow()
            val kept = repository.save(second).getOrThrow()

            assertIs<RecapWrite.Written>(written, "the first write wrote the recap")
            val existing = assertIs<RecapWrite.Existing>(kept, "the second write did not rewrite it")
            assertEquals(first.id, existing.recap.id, "the recap that is there is the one that is kept")
            assertEquals(
                listOf(first.id.value),
                recaps.rows.value.map { it.id },
                "the period holds one recap, and it is the one that came first",
            )
        }

    @Test
    fun `two generations of one period leave one recap`() =
        runTest {
            val recaps = FakeRecapDao()
            val activity = FakeRecapActivityDao()
            val useCase = generateUseCase(recaps, activity, FakeCurrentUserContext())
            // Both generations reach the write before either of them lands.
            val gate = CompletableDeferred<Unit>()
            recaps.gate = gate

            val first = async { useCase(RecapPeriod.Day, window) }
            val second = async { useCase(RecapPeriod.Day, window) }
            runCurrent()
            gate.complete(Unit)
            runCurrent()

            val outcomes = listOf(first.await().getOrThrow(), second.await().getOrThrow())
            assertEquals(1, outcomes.count { it is RecapWrite.Written }, "one of them wrote the recap")
            assertEquals(1, outcomes.count { it is RecapWrite.Existing }, "the other was told that it was there")
            assertEquals(
                1,
                recaps.rows.value.size,
                "the period holds one recap, whichever generation wrote it",
            )
        }

    @Test
    fun `the activity asks for the highlights the recap names`() =
        runTest {
            val activity = FakeRecapActivityDao()
            val source = RecapActivitySourceImpl(activity, FakeCurrentUserContext())

            source.activityFor(window)

            assertEquals(
                RecapComposer.MAX_HIGHLIGHTS,
                activity.lastLimit,
                "the query asks for the titles the recap keeps, not for fifty of them",
            )
        }

    private fun generateUseCase(
        recaps: FakeRecapDao,
        activity: FakeRecapActivityDao,
        currentUser: CurrentUserContext,
    ) = GenerateRecapUseCase(
        activity = RecapActivitySourceImpl(activity, currentUser),
        repository = RecapRepositoryImpl(recaps, currentUser),
        clock = clock,
        currentUser = currentUser,
    )

    private fun recap(id: String) =
        Recap(
            id = RecapId.fromString(id),
            period = RecapPeriod.Day,
            window = window,
            generatedAt = clock.now(),
            tasksCompleted = 1,
            notesCreated = 0,
            minutesTracked = 0,
            highlights = listOf("A task"),
        )

    private companion object {
        val userId = UserId.fromString("test-user")
        val workProfile = ProfileId.fromString("work")
        val otherProfile = ProfileId.fromString("other")
    }
}

/** The recaps, in memory — and the unique index the real table has. */
private class FakeRecapDao : RecapDao {
    /** The stored rows. */
    val rows = MutableStateFlow<List<RecapEntity>>(emptyList())

    /** The profiles the writes were made under, in the order they were made. */
    val writtenFor: MutableList<String> = mutableListOf()

    /** The profiles the subscription was made for, in the order they were made. */
    val watchedFor: MutableList<String> = mutableListOf()

    /** The gate the writes wait at, when the test wants them to meet. */
    var gate: CompletableDeferred<Unit>? = null

    override fun watchAll(userId: String): Flow<List<RecapEntity>> {
        watchedFor += userId
        return rows.map { list -> list.filter { it.userId == userId } }
    }

    override suspend fun find(
        userId: String,
        period: String,
        periodStart: Long,
    ): RecapEntity? =
        rows.value.firstOrNull {
            it.userId == userId && it.period == period && it.periodStart == periodStart
        }

    override suspend fun insert(entity: RecapEntity): Long {
        gate?.await()
        writtenFor += entity.userId
        val taken =
            rows.value.any {
                it.userId == entity.userId && it.period == entity.period && it.periodStart == entity.periodStart
            }
        if (taken) {
            return -1L
        }
        rows.value = rows.value + entity
        return 1L
    }

    override suspend fun deleteAllForUser(userId: String): Int {
        val before = rows.value.size
        rows.value = rows.value.filterNot { it.userId == userId }
        return before - rows.value.size
    }
}

/** The facts of a window, in memory — and the moment the test switches profile. */
private class FakeRecapActivityDao : RecapActivityDao {
    /** What happens while the facts are read. */
    var onRead: (() -> Unit)? = null

    /** The limit the last read asked for. */
    var lastLimit: Int? = null

    override suspend fun completedTasks(
        userId: String,
        startMs: Long,
        endMs: Long,
        limit: Int,
    ): List<CompletedTaskRow> {
        lastLimit = limit
        onRead?.invoke()
        return listOf(CompletedTaskRow(title = "A task of $userId", projectName = null))
    }

    override suspend fun completedCount(
        userId: String,
        startMs: Long,
        endMs: Long,
    ): Int = 1

    override suspend fun notesCreated(
        userId: String,
        startMs: Long,
        endMs: Long,
    ): Int = 0

    override suspend fun trackedMillis(
        userId: String,
        startMs: Long,
        endMs: Long,
    ): Long = 0L
}

/**
 * An identity whose cached half never catches up.
 *
 * The cached identity of the real one is corrected a dispatch later, and a
 * subscription that reads it right after a profile switch watches the profile
 * the user just left. The fake makes that lag permanent, so the test says what
 * it means: the subscription has to follow the identity that is true now.
 */
private class StaleCachedIdentity(private val live: MutableStateFlow<UserId>) : CurrentUserContext {
    override val scopedUserId = MutableStateFlow(live.value)

    override val liveScopedUserId: Flow<UserId> = live

    override val current: UserId get() = live.value
}

/** The profile the operation belongs to — one profile, and it does not move. */
private class FakeCurrentUserContext : CurrentUserContext {
    private val identity = MutableStateFlow(UserId.fromString("test-user"))

    override val scopedUserId = identity

    override val liveScopedUserId: Flow<UserId> = identity

    override val current: UserId get() = identity.value
}
