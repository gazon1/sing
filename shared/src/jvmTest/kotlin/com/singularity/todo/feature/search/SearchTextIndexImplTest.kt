@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.search

import com.singularity.todo.core.auth.CurrentUser
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.NoteEntity
import com.singularity.todo.core.database.ProjectEntity
import com.singularity.todo.core.database.TagEntity
import com.singularity.todo.core.database.TaskEntity
import com.singularity.todo.core.database.textIndex
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.search.SearchColumn
import com.singularity.todo.core.search.TextMatchQuery
import com.singularity.todo.core.search.TextMatchRange
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.feature.search.domain.port.SearchTextIndex
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tasks.domain.model.DependencyVerb
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.FakeProfileRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Tag
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The search index, read through the port the application reads it through.
 *
 * ## Why a real SQLite
 *
 * The answers this port gives are the answers of SQLite: the `unicode61`
 * tokenizer, FTS4's `offsets()`, the order the index's SQL states. None of
 * them can be faked — a fake would answer with a rule of its own, and the
 * rule would be a second answer to a question only the index can answer.
 *
 * ## What is pinned here
 *
 * 1. the index is scoped to the active profile, and it re-subscribes when the
 *    profile changes;
 * 2. a task the index found carries its tags and its dependencies — the same
 *    task the task list shows;
 * 3. the order of the answer is the order the index's SQL states;
 * 4. the position of a match is in the characters of the text, not in its
 *    bytes;
 * 5. the terms of a query are requirements, unless the query says they are
 *    alternatives; and the recent titles are the most recent ones, up to the
 *    limit.
 */
@Tag("slow")
@Tag("slow:data")
class SearchTextIndexImplTest {
    @field:AutoClose
    private val fixture = DatabaseTestFixture.inMemory()

    private lateinit var db: AppDatabase
    private lateinit var authRepository: FakeAuthRepository
    private lateinit var profileRepository: FakeProfileRepository

    @BeforeTest
    fun setUp() {
        db = fixture.database()
    }

    @Test
    fun `the index answers with the tasks of the active profile`() =
        runTest {
            val index = index(backgroundScope)
            seedTask(id = "t-personal", title = "Personal plan", userId = USER)
            seedTask(id = "t-work", title = "Work plan", userId = "work/$USER")

            val found = index.observeTasks(query("plan")).first()

            assertEquals(listOf("Personal plan"), found.map { it.record.title })
        }

    @Test
    fun `the index re-subscribes when the profile changes`() =
        runTest {
            val index = index(backgroundScope)
            seedTask(id = "t-personal", title = "Personal plan", userId = USER)
            seedTask(id = "t-work", title = "Work plan", userId = "work/$USER")

            val seen = Channel<List<String>>(Channel.UNLIMITED)
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                index.observeTasks(query("plan")).collect { records ->
                    seen.send(records.map { it.record.title })
                }
            }

            assertEquals(
                listOf("Personal plan"),
                awaitEmission(seen),
            )

            profileRepository.setActiveProfile(ProfileId("work"))

            assertEquals(
                listOf("Work plan"),
                awaitEmission(seen),
            )
        }

    @Test
    fun `a task the index found carries its tags and its dependencies`() =
        runTest {
            val index = index(backgroundScope)
            seedTask(id = "t-dep", title = "Something else", userId = USER)
            seedTask(id = "t-1", title = "Plan the house", userId = USER)
            seedTag(id = "tag-1", name = "house", userId = USER)
            db.taskDao().upsertTagCrossRefForUser(taskId = "t-1", tagId = "tag-1", userId = USER)
            db.taskDao().upsertDependencyForUser(
                taskId = "t-1",
                depId = "t-dep",
                verb = DependencyVerb.BLOCKS.name,
                userId = USER,
            )

            val task =
                index
                    .observeTasks(query("plan"))
                    .first()
                    .single()
                    .record

            assertEquals(listOf(TagId.fromString("tag-1")), task.tags)
            assertEquals(setOf(TaskId.fromString("t-dep")), task.blockedBy)
        }

    @Test
    fun `the enrichment of a task stays live while the search stays open`() =
        runTest {
            // The index and the enrichment are two flows, and the enrichment
            // emits on its own when a tag changes: the index says nothing then,
            // because no row of the index moved. The two are paired by their
            // latest values, so the tag reaches the search while it stays open.
            val index = index(backgroundScope)
            seedTask(id = "t-1", title = "Plan the house", userId = USER)
            seedTag(id = "tag-1", name = "house", userId = USER)

            val seen = Channel<List<Task>>(Channel.UNLIMITED)
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                index.observeTasks(query("plan")).collect { records ->
                    seen.send(records.map { it.record })
                }
            }

            assertEquals(
                listOf("Plan the house"),
                awaitEmission(seen).map { it.title },
            )

            db.taskDao().upsertTagCrossRefForUser(taskId = "t-1", tagId = "tag-1", userId = USER)

            val enriched = awaitEmission(seen, until = { tasks -> tasks.any { it.tags.isNotEmpty() } })

            assertEquals(listOf(TagId.fromString("tag-1")), enriched.single().tags)
        }

    @Test
    fun `the record that is drawn is the record the index found`() =
        runTest {
            // The pairing must not drift: an enrichment that arrives on its own
            // does not shift the rows of the index by one, so a task that is
            // edited after a tag was added is the edited task — with its tag.
            val index = index(backgroundScope)
            seedTask(id = "t-1", title = "Plan the house", userId = USER)
            seedTag(id = "tag-1", name = "house", userId = USER)

            val seen = Channel<List<Task>>(Channel.UNLIMITED)
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                index.observeTasks(query("plan")).collect { records ->
                    seen.send(records.map { it.record })
                }
            }

            assertEquals(
                listOf("Plan the house"),
                awaitEmission(seen).map { it.title },
            )

            db.taskDao().upsertTagCrossRefForUser(taskId = "t-1", tagId = "tag-1", userId = USER)
            seedTask(id = "t-1", title = "Plan the roof", userId = USER)

            val task =
                awaitEmission(
                    seen,
                    // The wait is for the record the search is meant to draw: the
                    // edited task WITH its tag. The two are two flows, and the
                    // edit of the title and the arrival of the tag are two
                    // changes; a record that carries the new title and the old
                    // edges is a transient state of the pairing, not the answer.
                    // Against the pairing by position the answer never arrives —
                    // the enrichment that came alone is waited for, and the pair
                    // that is finally made is the new rows with the old task.
                    until = { tasks -> tasks.any { it.title == "Plan the roof" && it.tags.isNotEmpty() } },
                ).single()

            assertEquals("Plan the roof", task.title)
            assertEquals(listOf(TagId.fromString("tag-1")), task.tags)
        }

    @Test
    fun `the tasks come back in the order the index states`() =
        runTest {
            val index = index(backgroundScope)
            seedTask(id = "t-a", title = "Plan A", dueDate = "2026-01-10", userId = USER)
            seedTask(id = "t-b", title = "Plan B", dueDate = "2026-01-10", pinned = true, userId = USER)
            seedTask(id = "t-c", title = "Plan C", dueDate = "2026-02-10", pinned = true, userId = USER)

            val found = index.observeTasks(query("plan")).first()

            assertEquals(listOf("Plan B", "Plan A", "Plan C"), found.map { it.record.title })
        }

    @Test
    fun `the position of a match in an accented title is in characters`() =
        runTest {
            val index = index(backgroundScope)
            seedTask(id = "t-1", title = "Ünicode quarterly plan", userId = USER)

            val found = index.observeTasks(query("plan")).first().single()

            assertEquals(
                listOf(TextMatchRange(SearchColumn.TITLE, 18, 22)),
                found.ranges.toList(),
            )
            assertEquals(
                "plan",
                found.record.title.substring(found.ranges.single().start, found.ranges.single().end),
            )
        }

    @Test
    fun `the terms of a query are requirements unless the query says they are alternatives`() =
        runTest {
            val index = index(backgroundScope)
            seedTask(id = "t-both", title = "Quarterly plan", userId = USER)
            seedTask(id = "t-one", title = "Plan only", userId = USER)
            seedTask(id = "t-other", title = "Alpha report", userId = USER)

            val both = index.observeTasks(query("quarterly", "plan")).first()
            assertEquals(listOf("Quarterly plan"), both.map { it.record.title })

            val either = index.observeTasks(query("alpha", "report", combinesWithOr = true)).first()
            assertEquals(listOf("Alpha report"), either.map { it.record.title })

            assertTrue(
                index.observeTasks(TextMatchQuery.EMPTY).first().isEmpty(),
                "a query with no terms matches nothing",
            )
        }

    @Test
    fun `the recent titles are the most recent ones, up to the limit`() =
        runTest {
            val index = index(backgroundScope)
            seedTask(id = "t-old", title = "Plan old", updatedAt = 1_000L, userId = USER)
            seedTask(id = "t-mid", title = "Plan mid", updatedAt = 2_000L, userId = USER)
            seedTask(id = "t-new", title = "Plan new", updatedAt = 3_000L, userId = USER)

            val recent = index.recentTaskTitles(query("plan"), limit = 2)

            assertEquals(listOf("Plan new", "Plan mid"), recent.map { it.title })
        }

    @Test
    fun `the index answers with the notes, the projects and the tags that carry the word`() =
        runTest {
            val index = index(backgroundScope)
            db.noteDao().upsert(
                NoteEntity(
                    id = "n-1",
                    userId = USER,
                    title = "Plan the notes",
                    bodyMarkdown = null,
                    bodyHtml = null,
                    isFolder = false,
                    parentNoteId = null,
                    createdAt = 1_000L,
                    updatedAt = 1_000L,
                    deletedAt = null,
                    archivedAt = null,
                ),
            )
            db.projectDao().upsert(
                ProjectEntity(
                    id = "p-1",
                    userId = USER,
                    name = "Plan the project",
                    color = 0,
                    icon = null,
                    description = null,
                    createdAt = 1_000L,
                    updatedAt = 1_000L,
                    isDefault = false,
                    dueDate = null,
                    team = null,
                    isDeleted = false,
                    deletedAt = null,
                    parentId = null,
                    sortOrder = 0,
                    externalId = null,
                ),
            )
            db.tagDao().upsert(
                TagEntity(
                    id = "tag-1",
                    userId = USER,
                    name = "Plan the tag",
                    nameNormalized = "plan the tag",
                    color = 0,
                    createdAt = 1_000L,
                    updatedAt = 1_000L,
                    deletedAt = null,
                ),
            )

            assertEquals(listOf("Plan the notes"), index.observeNotes(query("plan")).first().map { it.record.title })
            assertEquals(
                listOf("Plan the project"),
                index.observeProjects(query("plan")).first().map { it.record.name },
            )
            assertEquals(listOf("Plan the tag"), index.observeTags(query("plan")).first().map { it.record.name })
        }

    /** The port over this database, scoped to the default profile of [USER]. */
    private fun index(scope: CoroutineScope): SearchTextIndex {
        authRepository = FakeAuthRepository(Session.Anonymous(UserId(USER)))
        profileRepository = FakeProfileRepository()
        val currentUser =
            ProfileAwareCurrentUser(
                currentUser = CurrentUser(authRepository, scope),
                profileRepository = profileRepository,
                scope = scope,
            )
        return db.textIndex(currentUser)
    }

    private suspend fun seedTask(
        id: String,
        title: String,
        userId: String = USER,
        dueDate: String? = null,
        pinned: Boolean = false,
        updatedAt: Long = 1_000L,
    ) {
        db.taskDao().upsert(
            TaskEntity(
                id = id,
                title = title,
                description = null,
                projectId = null,
                dueDate = dueDate,
                dueTime = null,
                startDate = null,
                startTime = null,
                endDate = null,
                endTime = null,
                accentColor = null,
                emoji = null,
                completedAt = null,
                archivedAt = null,
                isPinned = pinned,
                createdAt = 1_000L,
                updatedAt = updatedAt,
                userId = userId,
            ),
        )
    }

    private suspend fun seedTag(
        id: String,
        name: String,
        userId: String,
    ) {
        db.tagDao().upsert(
            TagEntity(
                id = id,
                userId = userId,
                name = name,
                nameNormalized = name.trim().lowercase(),
                color = 0,
                createdAt = 1_000L,
                updatedAt = 1_000L,
                deletedAt = null,
            ),
        )
    }

    /** A query for the terms, all of them required unless [combinesWithOr]. */
    private fun query(
        vararg terms: String,
        combinesWithOr: Boolean = false,
    ): TextMatchQuery = TextMatchQuery(terms.toList(), combinesWithOr)

    /**
     * Waits for the next emission of [channel].
     *
     * The wait is in real time, not in the test scheduler's virtual clock: the
     * Room tiers' flows emit from the database's own dispatcher, which the
     * test scheduler does not drive. A virtual timeout would fire the moment
     * the test's own queue went idle — before the database had answered.
     *
     * An emission that never arrives fails the test through `runTest`'s own
     * timeout, which is measured in real time.
     */
    private suspend fun <T> awaitEmission(channel: ReceiveChannel<T>): T = channel.receive()

    /**
     * The next emission of [channel] that [until] accepts.
     *
     * The wait is in real time, like the wait above: the database answers on
     * its own dispatcher, and the test scheduler does not drive it. An emission
     * that never arrives fails the test through the timeout of [runTest].
     */
    private suspend fun <T> awaitEmission(
        channel: ReceiveChannel<T>,
        until: (T) -> Boolean,
    ): T {
        while (true) {
            val value = channel.receive()
            if (until(value)) return value
        }
    }

    private companion object {
        /** The owner of every row this test seeds. */
        const val USER = "u1"
    }
}
