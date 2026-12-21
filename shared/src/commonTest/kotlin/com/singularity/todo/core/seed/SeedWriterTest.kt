package com.singularity.todo.core.seed

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.links.InternalLinkSchemes
import com.singularity.todo.core.links.InternalLinks
import com.singularity.todo.feature.notes.domain.NoteContentMapper
import com.singularity.todo.feature.notes.domain.port.NotesRepository
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.reminders.Reminder
import com.singularity.todo.feature.reminders.ReminderId
import com.singularity.todo.feature.reminders.ReminderType
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeNotesRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeProjectsRepository
import com.singularity.todo.test.fakes.FakeReminderRepository
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.testReminderCleanup
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The seed replaces; it does not append.
 *
 * A flow asserts on a row it seeded, and it addresses that row by name — the test
 * tag of a task row is the slug of its title. A seed that appended would leave the
 * flow with two candidates and no way to say which one it meant, so the "exactly
 * one row" assumption every flow makes would be false.
 *
 * These tests hold that rule: the same title seeded twice leaves one row, and the
 * second seed rewrites that row rather than adding a second one.
 */
@Tag("fast")
class SeedWriterTest {
    private val currentUser = FakeProfileAwareCurrentUser()
    private val tasks: FakeTaskRepository = FakeTaskRepository(explicitCurrentUser = currentUser)
    private val notes: NotesRepository = FakeNotesRepository(currentUser = currentUser)
    private val projects: ProjectsRepository = FakeProjectsRepository(currentUser = currentUser)
    private val writer =
        SeedWriter(tasks, notes, projects, currentUser, seedTasks = tasks, reminderCleanup = testReminderCleanup())

    private val stamp = Instant.fromEpochMilliseconds(1_767_225_600_000)

    @Test
    fun `seeding the same title twice leaves exactly one task`() =
        runTest {
            val first = writer.writeTask(TaskSeed(title = "PinnedTask2026", stamp = stamp))
            val second = writer.writeTask(TaskSeed(title = "PinnedTask2026", stamp = stamp))

            assertEquals(SeedOutcome.Created, first.outcome)
            assertEquals(SeedOutcome.Updated, second.outcome)
            assertEquals(1, liveTasks("PinnedTask2026").size)
        }

    @Test
    fun `createTasks writes every row in one pass`() =
        runTest {
            val ids =
                writer.createTasks(
                    (1..3).map { TaskSeed(title = "Bulk$it", stamp = stamp) },
                )

            assertEquals(3, ids.size)
            assertEquals(1, liveTasks("Bulk1").size)
            assertEquals(1, liveTasks("Bulk2").size)
            assertEquals(1, liveTasks("Bulk3").size)
        }

    @Test
    fun `createTasks goes through the fixture writer, not the ordinary create`() =
        runTest {
            // The row counts above cannot tell the two paths apart: both store the row,
            // and only production knows that the ordinary one also enqueues a patch per
            // row — which is the whole cost this change removed. A future refactor that
            // routed here through `tasks.create` would keep every other test in this
            // file green while quietly bringing the 30 ms back.
            var ordinaryCreates = 0
            tasks.createCallOverride = { _ ->
                ordinaryCreates++
                null
            }

            writer.createTasks((1..5).map { TaskSeed(title = "Bulk$it", stamp = stamp) })

            assertEquals(1, tasks.fixtureBatches, "the bulk must reach the fixture writer, in one batch")
            assertEquals(0, ordinaryCreates, "and must not go through the ordinary per-row create")
        }

    @Test
    fun `the second seed rewrites the row instead of adding one`() =
        runTest {
            val first =
                writer.writeTask(
                    TaskSeed(
                        title = "PinnedTask2026",
                        dueDate = LocalDate(2026, 10, 21),
                        stamp = stamp,
                    ),
                )
            val second =
                writer.writeTask(
                    TaskSeed(
                        title = "PinnedTask2026",
                        dueDate = LocalDate(2026, 10, 22),
                        stamp = stamp,
                    ),
                )

            // Same row, rewritten: the id is the fixture's identity, and it survives
            // the re-seed — that is what makes the name in a failure message enough.
            assertEquals(first.id, second.id)
            assertEquals(LocalDate(2026, 10, 22), liveTasks("PinnedTask2026").single().dueDate)
        }

    @Test
    fun `a task an earlier run completed and trashed is seeded back into the live set`() =
        runTest {
            val first = writer.writeTask(TaskSeed(title = "PinnedTask2026", stamp = stamp))
            tasks.complete(first.id).getOrThrow()
            tasks.softDelete(first.id).getOrThrow()

            val second = writer.writeTask(TaskSeed(title = "PinnedTask2026", stamp = stamp))

            assertEquals(first.id, second.id)
            val live = liveTasks("PinnedTask2026")
            assertEquals(1, live.size)
            assertNull(live.single().completedAt)
        }

    @Test
    fun `a seeded dependency is set on the task`() =
        runTest {
            writer.writeTask(TaskSeed(title = "Blocker", stamp = stamp))
            val blocked =
                writer.writeTask(
                    TaskSeed(
                        title = "Blocked Task",
                        stamp = stamp,
                        dependsOnTitle = "Blocker",
                    ),
                )

            assertNull(blocked.missingDependency)
            val blocker = liveTasks("Blocker").single()
            assertEquals(setOf(blocker.id), tasks.observe(blocked.id).first()?.blockedBy)
        }

    @Test
    fun `a dependency that does not exist is reported rather than silently dropped`() =
        runTest {
            val blocked =
                writer.writeTask(
                    TaskSeed(
                        title = "Blocked Task",
                        stamp = stamp,
                        dependsOnTitle = "Blocker",
                    ),
                )

            assertEquals("Blocker", blocked.missingDependency)
            assertEquals(emptySet(), tasks.observe(blocked.id).first()?.blockedBy)
        }

    @Test
    fun `seeding the same note title twice leaves exactly one note`() =
        runTest {
            val first = writer.writeNote(NoteSeed(title = "Meeting notes"))
            val second = writer.writeNote(NoteSeed(title = "Meeting notes"))

            assertEquals(SeedOutcome.Created, first.outcome)
            assertEquals(SeedOutcome.Updated, second.outcome)
            assertEquals(1, notes.observeAll().first().count { it.title == "Meeting notes" })
        }

    @Test
    fun `seeding the same project name twice leaves exactly one project`() =
        runTest {
            val first = writer.writeProject(ProjectSeed(name = "Work", color = 0xFF2196F3.toInt(), stamp = stamp))
            val second = writer.writeProject(ProjectSeed(name = "Work", color = 0xFF2196F3.toInt(), stamp = stamp))

            assertEquals(SeedOutcome.Created, first.outcome)
            assertEquals(SeedOutcome.Updated, second.outcome)
            assertEquals(1, projects.observeAll().first().count { it.name == "Work" })
        }

    @Test
    fun `a project seed that names an id owns it`() =
        runTest {
            val result =
                writer.writeProject(
                    ProjectSeed(
                        name = "Work",
                        color = 0xFF2196F3.toInt(),
                        stamp = stamp,
                        id = ProjectId.fromString("fixed01"),
                    ),
                )

            assertEquals(ProjectId.fromString("fixed01"), result.id)
            assertEquals(ProjectId.fromString("fixed01"), liveProjects("Work").single().id)
        }

    @Test
    fun `a project seed that names the id of a project renames it`() =
        runTest {
            writer.writeProject(
                ProjectSeed(
                    name = "Work",
                    color = 0xFF2196F3.toInt(),
                    stamp = stamp,
                    id = ProjectId.fromString("fixed01"),
                ),
            )

            val renamed =
                writer.writeProject(
                    ProjectSeed(
                        name = "Play",
                        color = 0xFF2196F3.toInt(),
                        stamp = stamp,
                        id = ProjectId.fromString("fixed01"),
                    ),
                )

            assertEquals(SeedOutcome.Updated, renamed.outcome)
            assertEquals(ProjectId.fromString("fixed01"), renamed.id)
            // The row is the same row: a rename changes the copy, not the row.
            assertEquals(listOf(ProjectId.fromString("fixed01")), liveProjects("Play").map { it.id })
            assertEquals(emptyList(), liveProjects("Work"))
        }

    @Test
    fun `a project seed that names a parent hangs below it`() =
        runTest {
            writer.writeProject(
                ProjectSeed(
                    name = "Parent",
                    color = 0xFF2196F3.toInt(),
                    stamp = stamp,
                    id = ProjectId.fromString("parent01"),
                ),
            )

            writer.writeProject(
                ProjectSeed(
                    name = "Child",
                    color = 0xFF2196F3.toInt(),
                    stamp = stamp,
                    id = ProjectId.fromString("child001"),
                    parentId = ProjectId.fromString("parent01"),
                ),
            )

            assertEquals(ProjectId.fromString("parent01"), liveProjects("Child").single().parentId)
        }

    @Test
    fun `a project seed that names a parent that is not there fails and writes nothing`() =
        runTest {
            val failure =
                assertFailsWith<IllegalArgumentException> {
                    writer.writeProject(
                        ProjectSeed(
                            name = "Child",
                            color = 0xFF2196F3.toInt(),
                            stamp = stamp,
                            parentId = ProjectId.fromString("nobody01"),
                        ),
                    )
                }

            // The failure says which parent is missing and which project wanted
            // it: the reader is the one who has to fix the seed, and they cannot
            // do that from "illegal argument".
            assertTrue(
                failure.message.orEmpty().contains("nobody01"),
                "the failure must name the missing parent; it said ${failure.message}",
            )
            assertTrue(
                failure.message.orEmpty().contains("Child"),
                "the failure must name the project; it said ${failure.message}",
            )

            // Nothing was written: a project that hangs below nothing is a root,
            // and a root is the row the Android menu lists — the fixture would
            // have put a row in the menu that the flow never seeded.
            assertEquals(emptyList(), liveProjects("Child"))
        }

    @Test
    fun `a project seed that names a parent that is not there leaves the project where it is`() =
        runTest {
            writer.writeProject(
                ProjectSeed(
                    name = "Parent",
                    color = 0xFF2196F3.toInt(),
                    stamp = stamp,
                    id = ProjectId.fromString("parent01"),
                ),
            )
            writer.writeProject(
                ProjectSeed(
                    name = "Child",
                    color = 0xFF2196F3.toInt(),
                    stamp = stamp,
                    id = ProjectId.fromString("child001"),
                    parentId = ProjectId.fromString("parent01"),
                ),
            )

            assertFailsWith<IllegalArgumentException> {
                writer.writeProject(
                    ProjectSeed(
                        name = "Child",
                        color = 0xFF2196F3.toInt(),
                        stamp = stamp,
                        id = ProjectId.fromString("child001"),
                        parentId = ProjectId.fromString("nobody01"),
                    ),
                )
            }

            // The failed seed changed nothing: the project keeps the parent it
            // had, so the hierarchy is the one the fixture meant.
            val child = liveProjects("Child").single()
            assertEquals(ProjectId.fromString("child001"), child.id)
            assertEquals(ProjectId.fromString("parent01"), child.parentId)
        }

    @Test
    fun `a project seed that names the project itself as its parent fails`() =
        runTest {
            val failure =
                assertFailsWith<IllegalArgumentException> {
                    writer.writeProject(
                        ProjectSeed(
                            name = "Loop",
                            color = 0xFF2196F3.toInt(),
                            stamp = stamp,
                            id = ProjectId.fromString("loop0001"),
                            parentId = ProjectId.fromString("loop0001"),
                        ),
                    )
                }

            assertTrue(
                failure.message.orEmpty().contains("own parent"),
                "the failure must say the project is its own parent",
            )
            assertEquals(emptyList(), liveProjects("Loop"))
        }

    @Test
    fun `a project seed that names a descendant as its parent fails`() =
        runTest {
            writer.writeProject(
                ProjectSeed(
                    name = "Top",
                    color = 0xFF2196F3.toInt(),
                    stamp = stamp,
                    id = ProjectId.fromString("top0001"),
                ),
            )
            writer.writeProject(
                ProjectSeed(
                    name = "Middle",
                    color = 0xFF2196F3.toInt(),
                    stamp = stamp,
                    id = ProjectId.fromString("middle1"),
                    parentId = ProjectId.fromString("top0001"),
                ),
            )
            writer.writeProject(
                ProjectSeed(
                    name = "Bottom",
                    color = 0xFF2196F3.toInt(),
                    stamp = stamp,
                    id = ProjectId.fromString("bottom1"),
                    parentId = ProjectId.fromString("middle1"),
                ),
            )

            // Top below Bottom would close the loop Top → Middle → Bottom → Top.
            val failure =
                assertFailsWith<IllegalArgumentException> {
                    writer.writeProject(
                        ProjectSeed(
                            name = "Top",
                            color = 0xFF2196F3.toInt(),
                            stamp = stamp,
                            id = ProjectId.fromString("top0001"),
                            parentId = ProjectId.fromString("bottom1"),
                        ),
                    )
                }

            assertTrue(failure.message.orEmpty().contains("cycle"), "the failure must say it is a cycle")
            assertNull(liveProjects("Top").single().parentId)
        }

    @Test
    fun `a project seed that names a descendant as its parent fails when the row is reseeded under a new id`() =
        runTest {
            writer.writeProject(
                ProjectSeed(
                    name = "Top",
                    color = 0xFF2196F3.toInt(),
                    stamp = stamp,
                    id = ProjectId.fromString("top0001"),
                ),
            )
            writer.writeProject(
                ProjectSeed(
                    name = "Middle",
                    color = 0xFF2196F3.toInt(),
                    stamp = stamp,
                    id = ProjectId.fromString("middle1"),
                    parentId = ProjectId.fromString("top0001"),
                ),
            )

            // The seed names the row by its name and gives it a new id. The row
            // answers to both ids until the seed lands: the children still point
            // at the old one, and a cycle through it is a cycle through the
            // project. Comparing only the new id would let Top hang below its own
            // descendant and orphan the middle row.
            val failure =
                assertFailsWith<IllegalArgumentException> {
                    writer.writeProject(
                        ProjectSeed(
                            name = "Top",
                            color = 0xFF2196F3.toInt(),
                            stamp = stamp,
                            id = ProjectId.fromString("top0002"),
                            parentId = ProjectId.fromString("middle1"),
                        ),
                    )
                }

            assertTrue(failure.message.orEmpty().contains("cycle"), "the failure must say it is a cycle")
            assertNull(liveProjects("Top").single().parentId)
        }

    @Test
    fun `a project seed that names the old id of its own row as its parent fails`() =
        runTest {
            writer.writeProject(
                ProjectSeed(
                    name = "Loop",
                    color = 0xFF2196F3.toInt(),
                    stamp = stamp,
                    id = ProjectId.fromString("loop0001"),
                ),
            )

            // The row is reseeded under a new id and hung below the id it still
            // has — below itself, which is a cycle whichever id is looked at.
            val failure =
                assertFailsWith<IllegalArgumentException> {
                    writer.writeProject(
                        ProjectSeed(
                            name = "Loop",
                            color = 0xFF2196F3.toInt(),
                            stamp = stamp,
                            id = ProjectId.fromString("loop0002"),
                            parentId = ProjectId.fromString("loop0001"),
                        ),
                    )
                }

            assertTrue(
                failure.message.orEmpty().contains("own parent"),
                "the failure must say the project is its own parent",
            )
            assertNull(liveProjects("Loop").single().parentId)
        }

    @Test
    fun `a project seed that names no parent leaves the parent the row already has`() =
        runTest {
            writer.writeProject(
                ProjectSeed(
                    name = "Parent",
                    color = 0xFF2196F3.toInt(),
                    stamp = stamp,
                    id = ProjectId.fromString("parent01"),
                ),
            )
            writer.writeProject(
                ProjectSeed(
                    name = "Child",
                    color = 0xFF2196F3.toInt(),
                    stamp = stamp,
                    id = ProjectId.fromString("child001"),
                    parentId = ProjectId.fromString("parent01"),
                ),
            )

            val reseeded =
                writer.writeProject(
                    ProjectSeed(
                        name = "Child",
                        color = 0xFF2196F3.toInt(),
                        stamp = stamp,
                        id = ProjectId.fromString("child001"),
                    ),
                )

            // The same row, and still the same child of the same parent: a seed
            // that names no parent does not move the project to the top.
            assertEquals(SeedOutcome.Updated, reseeded.outcome)
            val child = liveProjects("Child").single()
            assertEquals(ProjectId.fromString("child001"), child.id)
            assertEquals(ProjectId.fromString("parent01"), child.parentId)
        }

    @Test
    fun `a project seed that names another parent moves the project under it`() =
        runTest {
            writer.writeProject(
                ProjectSeed(
                    name = "First",
                    color = 0xFF2196F3.toInt(),
                    stamp = stamp,
                    id = ProjectId.fromString("first001"),
                ),
            )
            writer.writeProject(
                ProjectSeed(
                    name = "Second",
                    color = 0xFF2196F3.toInt(),
                    stamp = stamp,
                    id = ProjectId.fromString("second01"),
                ),
            )
            writer.writeProject(
                ProjectSeed(
                    name = "Child",
                    color = 0xFF2196F3.toInt(),
                    stamp = stamp,
                    id = ProjectId.fromString("child001"),
                    parentId = ProjectId.fromString("first001"),
                ),
            )

            writer.writeProject(
                ProjectSeed(
                    name = "Child",
                    color = 0xFF2196F3.toInt(),
                    stamp = stamp,
                    id = ProjectId.fromString("child001"),
                    parentId = ProjectId.fromString("second01"),
                ),
            )

            assertEquals(ProjectId.fromString("second01"), liveProjects("Child").single().parentId)
        }

    @Test
    fun `a task seed that names an id owns it`() =
        runTest {
            val result =
                writer.writeTask(
                    TaskSeed(title = "Link target", stamp = stamp, id = TaskId.fromString("fixed01")),
                )

            assertEquals(TaskId.fromString("fixed01"), result.id)
            assertEquals(TaskId.fromString("fixed01"), liveTasks("Link target").single().id)
        }

    @Test
    fun `a task seed that names an id replaces the row of the same title under another id`() =
        runTest {
            val first = writer.writeTask(TaskSeed(title = "Link target", stamp = stamp))
            val second =
                writer.writeTask(
                    TaskSeed(title = "Link target", stamp = stamp, id = TaskId.fromString("fixed01")),
                )

            assertEquals(TaskId.fromString("fixed01"), second.id)
            // The row the seed replaced leaves the live set: two live rows with one name
            // is a state no flow can assert on.
            assertEquals(listOf(TaskId.fromString("fixed01")), liveTasks("Link target").map { it.id })
        }

    /**
     * The row the seed replaces takes its reminders with it.
     *
     * The replaced row leaves the live set, and `softDelete` writes the task row and
     * touches nothing in the reminder store: a reminder row left behind is armed,
     * deliverable, and attached to a task that is out of the list.
     */
    @Test
    fun `a replaced seed row takes its reminders with it`() =
        runTest {
            val reminders = FakeReminderRepository()
            val seeded =
                SeedWriter(
                    tasks,
                    notes,
                    projects,
                    currentUser,
                    seedTasks = tasks,
                    reminderCleanup = testReminderCleanup(reminderRepo = reminders),
                )
            val first = seeded.writeTask(TaskSeed(title = "Link target", stamp = stamp))
            reminders.seed(
                Reminder(
                    id = ReminderId("r1"),
                    taskId = first.id,
                    userId = UserId("seed-user"),
                    type = ReminderType.Gentle,
                    offsetMinutes = -10,
                    fireAt = 1_000L,
                    recurringPattern = null,
                ),
            )

            seeded.writeTask(
                TaskSeed(title = "Link target", stamp = stamp, id = TaskId.fromString("fixed01")),
            )

            assertEquals(
                0,
                reminders.reminders.value.size,
                "the reminder row of the replaced seed row is gone",
            )
        }

    @Test
    fun `a note seed that links to a task writes the link the grammar defines`() =
        runTest {
            val task = writer.writeTask(TaskSeed(title = "Link target", stamp = stamp))

            val result = writer.writeNoteLinkingToTask(NoteSeed(title = "Link source"), "Link target")

            assertNull(result.missingLinkTarget)
            val note = notes.observeAll().first().single { it.id == result.id }
            val url = InternalLinks.urlFor(InternalLinkSchemes.TASK, task.id.value)
            assertEquals(listOf(url), note.outgoingLinks)
            assertTrue(
                note.bodyHtml.orEmpty().contains("href=\"$url\""),
                "the body must carry the link the grammar defines; it carried ${note.bodyHtml}",
            )
        }

    @Test
    fun `a task title with markdown punctuation cannot break the note's link`() =
        runTest {
            val title = "Buy milk] (2)"
            val task = writer.writeTask(TaskSeed(title = title, stamp = stamp))

            val result = writer.writeNoteLinkingToTask(NoteSeed(title = "Link source"), title)

            assertNull(result.missingLinkTarget)
            val note = notes.observeAll().first().single { it.id == result.id }
            val url = InternalLinks.urlFor(InternalLinkSchemes.TASK, task.id.value)
            val html = note.bodyHtml.orEmpty()
            assertEquals(
                1,
                Regex("<a\\b").findAll(html).count(),
                "the note must carry exactly one link; it carried $html",
            )
            assertTrue(
                html.contains("href=\"$url\""),
                "the link must point at the task; it carried $html",
            )
            assertTrue(
                html.contains(">$title</a>"),
                "the title must be the link's text and not part of its markup; it carried $html",
            )
            // The markdown is the note's other representation: a reader of it has
            // to find the link there too, or the title has taken the link with it.
            val fromMarkdown = NoteContentMapper.toHtml(note.bodyMarkdown.orEmpty())
            assertEquals(
                1,
                Regex("<a\\b").findAll(fromMarkdown).count(),
                "the markdown must carry the link; it was ${note.bodyMarkdown}",
            )
        }

    @Test
    fun `a note seed whose link target does not exist says so`() =
        runTest {
            val result = writer.writeNoteLinkingToTask(NoteSeed(title = "Link source"), "Nowhere")

            assertEquals("Nowhere", result.missingLinkTarget)
            val note = notes.observeAll().first().single { it.id == result.id }
            assertEquals(emptyList(), note.outgoingLinks)
        }

    @Test
    fun `the bulk projects are written under ids a flow can address`() =
        runTest {
            val written = writer.writeProjects(count = 3, prefix = "Bulk", stamp = stamp)

            assertEquals(
                listOf("bulk-001", "bulk-002", "bulk-003"),
                written.map { it.value },
            )
            assertEquals(
                listOf("Bulk 001", "Bulk 002", "Bulk 003"),
                liveProjectsStartingWith("Bulk").map { it.name }.sorted(),
            )
        }

    @Test
    fun `the bulk projects are the same rows when they are seeded twice`() =
        runTest {
            writer.writeProjects(count = 3, prefix = "Bulk", stamp = stamp)
            writer.writeProjects(count = 3, prefix = "Bulk", stamp = stamp)

            assertEquals(3, liveProjectsStartingWith("Bulk").size)
        }

    /** The rows the task list shows: the ones that are neither trashed nor completed. */
    private suspend fun liveTasks(title: String) =
        tasks.observeAll().first().filter { it.title == title && !it.isTrashed }

    /** The rows the projects list shows: the ones that are not deleted. */
    private suspend fun liveProjects(name: String) =
        projects.observeAll().first().filter { it.name == name && !it.isDeleted }

    /** The rows whose name starts with [prefix]. */
    private suspend fun liveProjectsStartingWith(prefix: String) =
        projects.observeAll().first().filter { it.name.startsWith(prefix) && !it.isDeleted }
}
