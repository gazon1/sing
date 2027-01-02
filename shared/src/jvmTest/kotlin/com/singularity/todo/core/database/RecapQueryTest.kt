package com.singularity.todo.core.database

import com.singularity.todo.feature.recap.data.RecapEntity
import com.singularity.todo.feature.timetracking.data.TimeEntryEntity
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Tag
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The queries the recaps are made of, run against a **real** Room/SQLite database.
 *
 * The recap is a reading of the user's own rows: how many tasks were completed
 * inside a window, how many notes were written there, how much time was tracked
 * there, and which tasks those were. Every one of those answers is a SQL
 * statement, and a statement that was never executed is a statement that does
 * not answer.
 *
 * Three of the rules the queries implement are the ones a reader would not
 * guess from the SQL:
 *
 * - the window is half-open: a task completed at the moment the window ends
 *   belongs to the next period, not to this one;
 * - the work that happened inside the window is counted even when the entry
 *   that holds it began before the window or is still running;
 * - another profile's rows are not this profile's work.
 */
@Tag("slow")
@Tag("slow:data")
class RecapQueryTest {
    @field:AutoClose
    private val fixture = DatabaseTestFixture.inMemory()
    private lateinit var db: AppDatabase

    @BeforeTest
    fun setUp() {
        db = fixture.database()
    }

    // ── The window under test ─────────────────────────────────────────────────

    private val start = 1_700_000_000_000L
    private val end = 1_700_086_400_000L

    // ── Fixtures ───────────────────────────────────────────────────────────────

    private suspend fun project(
        id: String,
        name: String,
        userId: String = USER_ID,
    ) {
        db.projectDao().upsert(
            ProjectEntity(
                id = id,
                userId = userId,
                name = name,
                color = 0,
                icon = null,
                description = null,
                createdAt = 0L,
                updatedAt = 0L,
                isDefault = false,
                dueDate = null,
                team = null,
                isDeleted = false,
                deletedAt = null,
                parentId = null,
                externalId = null,
            ),
        )
    }

    private suspend fun task(
        id: String,
        title: String,
        completedAt: Long?,
        projectId: String? = null,
        userId: String = USER_ID,
    ) {
        db.taskDao().upsert(
            TaskEntity(
                id = id,
                title = title,
                description = null,
                projectId = projectId,
                dueDate = null,
                dueTime = null,
                startDate = null,
                startTime = null,
                endDate = null,
                endTime = null,
                accentColor = null,
                emoji = null,
                completedAt = completedAt,
                archivedAt = null,
                createdAt = 0L,
                updatedAt = 0L,
                userId = userId,
            ),
        )
    }

    private suspend fun note(
        id: String,
        createdAt: Long,
        deletedAt: Long? = null,
        userId: String = USER_ID,
    ) {
        db.noteDao().upsert(
            NoteEntity(
                id = id,
                userId = userId,
                title = id,
                bodyMarkdown = null,
                bodyHtml = null,
                parentNoteId = null,
                createdAt = createdAt,
                updatedAt = createdAt,
                deletedAt = deletedAt,
                archivedAt = null,
            ),
        )
    }

    private suspend fun timeEntry(
        id: String,
        startedAt: Long,
        endedAt: Long?,
        deletedAt: Long? = null,
        userId: String = USER_ID,
    ) {
        db.timeEntryDao().upsert(
            TimeEntryEntity(
                id = id,
                taskId = "task-$id",
                userId = userId,
                startedAt = startedAt,
                endedAt = endedAt,
                kind = "Work",
                source = "Manual",
                note = null,
                createdAt = 0L,
                updatedAt = 0L,
                deletedAt = deletedAt,
            ),
        )
    }

    // ── The tasks the window holds ─────────────────────────────────────────────

    @Test
    fun `the tasks completed inside the window are counted`() =
        runTest {
            task("t-inside", "Inside", completedAt = start + 1_000)
            task("t-inside-2", "Also inside", completedAt = end - 1_000)

            assertEquals(2, db.recapActivityDao().completedCount(USER_ID, start, end))
        }

    @Test
    fun `the window is half-open and the end belongs to the next period`() =
        runTest {
            task("t-at-the-end", "At the end", completedAt = end)

            assertEquals(
                0,
                db.recapActivityDao().completedCount(USER_ID, start, end),
                "the moment the window ends belongs to the period that follows it",
            )
        }

    @Test
    fun `the tasks completed before the window are not counted`() =
        runTest {
            task("t-before", "Before", completedAt = start - 1)
            task("t-open", "Never finished", completedAt = null)

            assertEquals(0, db.recapActivityDao().completedCount(USER_ID, start, end))
        }

    @Test
    fun `the completed tasks are named, newest first, with their project`() =
        runTest {
            project("p-home", "Home")
            task("t-old", "Older", completedAt = start + 1_000, projectId = "p-home")
            task("t-new", "Newer", completedAt = start + 2_000)

            val named = db.recapActivityDao().completedTasks(USER_ID, start, end, limit = 5)

            assertEquals(
                listOf("Newer", "Older"),
                named.map { row -> row.title },
                "the newest completion comes first",
            )
            assertEquals("Home", named.last().projectName, "the task names the project it belonged to")
            assertNull(named.first().projectName, "a task without a project carries none")
        }

    @Test
    fun `the named tasks are bounded by the limit`() =
        runTest {
            repeat(10) { index -> task("t-$index", "Task $index", completedAt = start + index * 1_000L) }

            assertEquals(2, db.recapActivityDao().completedTasks(USER_ID, start, end, limit = 2).size)
        }

    @Test
    fun `another profile's work is not this profile's work`() =
        runTest {
            task("t-other", "Other", completedAt = start + 1_000, userId = OTHER_USER_ID)

            assertEquals(0, db.recapActivityDao().completedCount(USER_ID, start, end))
        }

    // ── The notes the window holds ─────────────────────────────────────────────

    @Test
    fun `the notes written inside the window are counted`() =
        runTest {
            note("n-inside", createdAt = start + 1_000)
            note("n-inside-2", createdAt = end - 1_000)
            note("n-before", createdAt = start - 1)

            assertEquals(2, db.recapActivityDao().notesCreated(USER_ID, start, end))
        }

    @Test
    fun `a deleted note is not a note the user wrote`() =
        runTest {
            note("n-deleted", createdAt = start + 1_000, deletedAt = start + 2_000)

            assertEquals(0, db.recapActivityDao().notesCreated(USER_ID, start, end))
        }

    @Test
    fun `another profile's notes are not counted`() =
        runTest {
            note("n-other", createdAt = start + 1_000, userId = OTHER_USER_ID)

            assertEquals(0, db.recapActivityDao().notesCreated(USER_ID, start, end))
        }

    // ── The tracked time the window holds ──────────────────────────────────────

    @Test
    fun `the time tracked inside the window is counted`() =
        runTest {
            timeEntry("time-inside", startedAt = start + 60_000, endedAt = start + 360_000)

            assertEquals(
                300_000L,
                db.recapActivityDao().trackedMillis(USER_ID, start, end),
                "five minutes tracked inside the window",
            )
        }

    @Test
    fun `the part of an entry that runs past the window is not counted`() =
        runTest {
            timeEntry("time-over", startedAt = start + 60_000, endedAt = end + 60_000)

            assertEquals(
                end - (start + 60_000),
                db.recapActivityDao().trackedMillis(USER_ID, start, end),
                "only the part of the work that happened inside the window belongs to it",
            )
        }

    @Test
    fun `the part of an entry that began before the window is counted`() =
        runTest {
            timeEntry("time-before", startedAt = start - 60_000, endedAt = start + 60_000)

            assertEquals(
                60_000L,
                db.recapActivityDao().trackedMillis(USER_ID, start, end),
                "the work that happened inside the window is the work inside the window",
            )
        }

    @Test
    fun `an entry that is still running is counted up to the end of the window`() =
        runTest {
            timeEntry("time-running", startedAt = start + 60_000, endedAt = null)

            assertEquals(
                end - (start + 60_000),
                db.recapActivityDao().trackedMillis(USER_ID, start, end),
            )
        }

    @Test
    fun `a deleted entry is not tracked time`() =
        runTest {
            timeEntry(
                "time-deleted",
                startedAt = start + 60_000,
                endedAt = start + 360_000,
                deletedAt = start + 400_000,
            )

            assertEquals(0L, db.recapActivityDao().trackedMillis(USER_ID, start, end))
        }

    @Test
    fun `another profile's tracked time is not counted`() =
        runTest {
            timeEntry("time-other", startedAt = start + 60_000, endedAt = start + 360_000, userId = OTHER_USER_ID)

            assertEquals(0L, db.recapActivityDao().trackedMillis(USER_ID, start, end))
        }

    // ── The table of the recaps ────────────────────────────────────────────────

    private fun recap(
        id: String,
        userId: String = USER_ID,
    ) = RecapEntity(
        id = id,
        userId = userId,
        period = "day",
        periodStart = start,
        periodEnd = end,
        generatedAt = end,
        tasksCompleted = 3,
        notesCreated = 2,
        minutesTracked = 90,
        highlights = "[]",
    )

    @Test
    fun `a recap of a period is read back`() =
        runTest {
            db.recapDao().insert(recap("r1"))

            val found = db.recapDao().find(USER_ID, "day", start)

            assertEquals("r1", found?.id)
            assertEquals(3, found?.tasksCompleted)
        }

    @Test
    fun `a period without a recap is not there`() =
        runTest {
            db.recapDao().insert(recap("r1"))

            assertNull(db.recapDao().find(USER_ID, "day", start + 86_400_000L))
        }

    @Test
    fun `one period holds one recap, whoever writes it`() =
        runTest {
            db.recapDao().insert(recap("r1"))

            val rowId = db.recapDao().insert(recap("r2"))

            assertEquals(
                -1L,
                rowId,
                "the write that comes second is refused by the unique index, and it says so",
            )
            assertEquals(
                "r1",
                db.recapDao().find(USER_ID, "day", start)?.id,
                "the recap that came first is the one that is kept",
            )
        }

    @Test
    fun `two writes of one period at the same time leave one recap`() =
        runTest {
            val first = async { db.recapDao().insert(recap("r1")) }
            val second = async { db.recapDao().insert(recap("r2")) }

            val rowIds = listOf(first.await(), second.await())

            assertEquals(
                1,
                rowIds.count { rowId -> rowId != -1L },
                "one of the two writes wrote the recap, and the other one was told that it was there",
            )
            assertEquals(
                1,
                db
                    .recapDao()
                    .watchAll(USER_ID)
                    .first()
                    .size,
                "the period holds one recap, whichever write landed first",
            )
        }

    @Test
    fun `the recaps of one profile are not the recaps of another`() =
        runTest {
            db.recapDao().insert(recap("r1"))
            db.recapDao().insert(recap("r2", userId = OTHER_USER_ID))

            assertEquals(
                listOf("r1"),
                db
                    .recapDao()
                    .watchAll(USER_ID)
                    .first()
                    .map { row -> row.id },
            )
        }

    @Test
    fun `the erase of a profile takes its recaps with it`() =
        runTest {
            db.recapDao().insert(recap("r1"))
            db.recapDao().insert(recap("r2", userId = OTHER_USER_ID))

            val erased = db.recapDao().deleteAllForUser(USER_ID)

            assertEquals(1, erased)
            assertEquals(
                listOf("r2"),
                db
                    .recapDao()
                    .watchAll(OTHER_USER_ID)
                    .first()
                    .map { row -> row.id },
            )
        }

    private companion object {
        const val USER_ID = "user-1"
        const val OTHER_USER_ID = "user-2"
    }
}
