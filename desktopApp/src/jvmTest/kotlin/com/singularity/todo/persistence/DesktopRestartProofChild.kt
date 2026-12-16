package com.singularity.todo.persistence

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.di.jvmPlatformModule
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.notes.data.NotesRepositoryImpl
import com.singularity.todo.feature.projects.data.ProjectsRepositoryImpl
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.projects.domain.model.ProjectDocument
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.search.data.SearchTextIndexImpl
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tags.data.TagsRepositoryImpl
import com.singularity.todo.feature.tasks.data.TaskRepositoryImpl
import com.singularity.todo.feature.tasks.domain.logic.DependencyValidatorImpl
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeSyncRepository
import kotlinx.coroutines.runBlocking
import org.koin.dsl.koinApplication
import java.io.File
import kotlin.system.exitProcess
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Clock
import com.singularity.todo.feature.tags.Tag as DomainTag

/**
 * The child process of the desktop restart proof.
 *
 * ## Why a child process at all
 *
 * The contract the desktop client owes the person is that an acknowledged save survives a
 * restart. A restart is the death of a process: the file the application opens on the next
 * start has to hold the work, because nothing else will. Opening the database twice inside
 * one JVM proves something weaker — that Room can close a file and open it again — and it
 * proves it with the very objects the first start left in memory: the same class loader, the
 * same connection pool, the same process.
 *
 * So the proof runs the two starts in two processes. This file is the entry point of each
 * of them: the parent test starts a JVM, hands it the application data directory and a
 * phase, and waits for it to finish.
 *
 * ## What the child does
 *
 * - `write`: opens the production application against the given directory, writes the
 *   profile through the production repositories, closes the database and the application,
 *   and only then says it is done. A write that is still in the WAL when the process dies
 *   is a write that was never committed, so the close is part of the success.
 * - `read`: opens the production application against the same directory and reads the
 *   profile back, checking the values and the relations between them.
 *
 * The two phases share nothing but the directory: no object, no connection, no DI
 * container crosses the process boundary. The profile the phases write and read is named
 * by a fixed id, so both processes agree on whose rows they are looking at.
 *
 * The child exits with 0 when the phase succeeded and with a non-zero code when it did
 * not; the failure, with its stack trace, goes to the output the parent reads. A parent
 * that sees a non-zero code reports the child's own words rather than its own guess.
 *
 * The phase runs in `runBlocking`: the child is a process entry point, not a test, and
 * the write path has to run the way the application runs it — with the real clock and
 * the real dispatchers, not with the virtual time of a test scheduler.
 */
@Suppress("NoRunBlocking")
fun main(args: Array<String>) {
    val phase = args.getOrNull(0)
    val applicationRoot = args.getOrNull(1)?.let { File(it) }
    val pidFile = args.getOrNull(2)?.let { File(it) }

    if (phase == null || applicationRoot == null) {
        System.err.println("usage: <write|read> <applicationRoot> [<pidFile>]")
        exitProcess(2)
    }

    try {
        pidFile?.parentFile?.mkdirs()
        pidFile?.writeText(ProcessHandle.current().pid().toString())
        val account = DesktopRestartProofAccount(applicationRoot)
        when (phase) {
            "write" -> runBlocking { account.writeTheProfile() }
            "read" -> runBlocking { account.readTheProfile() }
            else -> throw IllegalArgumentException("unknown phase: $phase")
        }
        println(SUCCESS_MARKER)
        exitProcess(0)
    } catch (failure: Throwable) {
        System.err.println("the $phase phase of the desktop restart proof failed: ${failure.message}")
        failure.printStackTrace()
        exitProcess(1)
    }
}

/** The line the child prints when the phase it was given succeeded. */
internal const val SUCCESS_MARKER: String = "RESTART-PROOF-OK"

/** The id of the profile the proof writes under and reads back. The same in both processes. */
internal const val PROFILE_ID: String = "desktop-restart-owner"

/**
 * The account the proof writes under and reads back, in whichever process runs it.
 *
 * The repositories are the production ones, and they write through the production unit of
 * work: the durable side of a write — the database, the transaction, the file — is the
 * real one. What is faked is the environment around it: the identity of the profile and the
 * sync transport.
 */
internal class DesktopRestartProofAccount(private val applicationRoot: File) {
    private val owner = UserId(PROFILE_ID)

    /** Writes the profile through the production write path, and closes the database. */
    suspend fun writeTheProfile() {
        withApplication { database -> TheAccount(database).writeTheProfile() }
    }

    /** Reads the profile back through the production repositories. */
    suspend fun readTheProfile() {
        withApplication { database -> TheAccount(database).readTheProfile() }
    }

    /**
     * The application, started against the application data directory.
     *
     * The platform module is the desktop app's own, so the database is opened the way the
     * application opens it — the same path, the same factory, the same migrations.
     *
     * The database is closed first, and the application after it: that is what closing the
     * application does, and it is what turns the writes into committed ones. A failure in
     * the body still closes the database — and still fails the phase.
     */
    private suspend fun <T> withApplication(block: suspend (AppDatabase) -> T): T {
        val application = koinApplication { modules(listOf(jvmPlatformModule(applicationRoot))) }
        val database = application.koin.get<AppDatabase>()
        return try {
            block(database)
        } finally {
            database.close()
            application.close()
        }
    }

    /**
     * The profile the person leaves behind.
     *
     * A task that is created, edited, completed and reopened; a sub-task that hangs off it;
     * the project the work belongs to; the tag the task carries; a note of the project,
     * edited after it was written.
     */
    private inner class TheAccount(private val database: AppDatabase) {
        private val currentUser = FakeProfileAwareCurrentUser(initialUserId = owner)
        private val now = Clock.System.now()
        private val projects =
            ProjectsRepositoryImpl(
                projectDao = database.projectDao(),
                inheritedTagGroupDao = database.projectInheritedTagGroupDao(),
                clock = Clock.System,
                currentUser = currentUser,
                syncRepository = FakeSyncRepository(),
                unitOfWork = RoomUnitOfWork(database),
            )
        private val notes =
            NotesRepositoryImpl(
                noteDao = database.noteDao(),
                textIndex =
                    SearchTextIndexImpl(
                        ftsDao = database.ftsDao(),
                        taskDao = database.taskDao(),
                        currentUser = currentUser,
                    ),
                clock = Clock.System,
                currentUser = currentUser,
                syncRepository = FakeSyncRepository(),
                unitOfWork = RoomUnitOfWork(database),
            )
        private val tags =
            TagsRepositoryImpl(
                tagDao = database.tagDao(),
                clock = Clock.System,
                currentUser = currentUser,
                syncRepository = FakeSyncRepository(),
                unitOfWork = RoomUnitOfWork(database),
            )
        private val tasks =
            TaskRepositoryImpl(
                taskDao = database.taskDao(),
                textIndex =
                    SearchTextIndexImpl(
                        ftsDao = database.ftsDao(),
                        taskDao = database.taskDao(),
                        currentUser = currentUser,
                    ),
                clock = Clock.System,
                currentUser = currentUser,
                syncRepository = FakeSyncRepository(),
                dependencyValidator = DependencyValidatorImpl(database.taskDao(), currentUser),
                unitOfWork = RoomUnitOfWork(database),
            )

        /** Writes the profile the person leaves behind. */
        suspend fun writeTheProfile() {
            writeTheProject()
            writeTheTag()
            writeTheTasks()
            writeTheNote()
            completeTheWork()
        }

        /** Reads the profile back, checking the values and the relations between them. */
        suspend fun readTheProfile() {
            verifyTheTasks()
            verifyTheProject()
            verifyTheNote()
            verifyTheTag()
            verifyTheTagOfTheTask()
        }

        private suspend fun writeTheProject() {
            projects.upsert(
                ProjectDocument(
                    project =
                        Project(
                            id = ProjectId("project-home"),
                            name = "Home",
                            color = 0,
                            createdAt = now,
                            updatedAt = now,
                            userId = owner,
                        ),
                    inheritedTagGroupIds = null,
                ),
            )
        }

        private suspend fun writeTheTag() {
            tags.upsert(
                DomainTag(
                    id = TagId("tag-errands"),
                    name = "Errands",
                    color = 0,
                    createdAt = now,
                    updatedAt = now,
                    userId = owner,
                ),
            )
        }

        private suspend fun writeTheTasks() {
            tasks
                .create(
                    Task(
                        id = TaskId("task-parent"),
                        title = "Buy milk",
                        userId = owner,
                        createdAt = now,
                        updatedAt = now,
                        projectId = ProjectId("project-home"),
                    ),
                ).getOrThrow()

            tasks
                .create(
                    Task(
                        id = TaskId("task-child"),
                        title = "Buy oat milk",
                        userId = owner,
                        createdAt = now,
                        updatedAt = now,
                        parentTaskId = TaskId("task-parent"),
                    ),
                ).getOrThrow()

            // The edit of the sub-task.
            tasks
                .update(
                    Task(
                        id = TaskId("task-child"),
                        title = "Buy oat milk, two litres",
                        userId = owner,
                        createdAt = now,
                        updatedAt = now,
                        parentTaskId = TaskId("task-parent"),
                    ),
                ).getOrThrow()

            // The tag of the sub-task.
            tasks.setTags(TaskId("task-child"), listOf(TagId("tag-errands"))).getOrThrow()
        }

        private suspend fun writeTheNote() {
            notes.upsert(
                Note(
                    id = NoteId("note-shopping"),
                    userId = owner,
                    title = "The shopping list",
                    projectId = ProjectId("project-home"),
                    createdAt = now,
                    updatedAt = now,
                ),
            )
            notes.upsert(
                Note(
                    id = NoteId("note-shopping"),
                    userId = owner,
                    title = "The shopping list (edited)",
                    projectId = ProjectId("project-home"),
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        }

        /**
         * The completion of the sub-task, and the completion and the reopening of the
         * parent: the two states a restart has to tell apart.
         */
        private suspend fun completeTheWork() {
            tasks.complete(TaskId("task-child")).getOrThrow()
            tasks.complete(TaskId("task-parent")).getOrThrow()
            tasks.reopen(TaskId("task-parent")).getOrThrow()
        }

        private suspend fun verifyTheTasks() {
            val parent =
                assertNotNull(
                    tasks.get(TaskId("task-parent")),
                    "the task the account saved is not there after the restart",
                )
            assertEquals("Buy milk", parent.title, "the saved task must come back with the words it was saved with")
            assertEquals(
                ProjectId("project-home"),
                parent.projectId,
                "the task must still belong to its project after the restart",
            )
            assertNull(
                parent.completedAt,
                "the reopened task must be open again after the restart",
            )

            val child =
                assertNotNull(
                    tasks.get(TaskId("task-child")),
                    "the sub-task the account saved is not there after the restart",
                )
            assertEquals(
                "Buy oat milk, two litres",
                child.title,
                "the edit the account saved must come back, not the words it was created with",
            )
            assertEquals(
                TaskId("task-parent"),
                child.parentTaskId,
                "the sub-task must still hang off its parent after the restart",
            )
            assertNotNull(
                child.completedAt,
                "the completed task must still be completed after the restart",
            )
        }

        private suspend fun verifyTheProject() {
            val project =
                assertNotNull(
                    projects.get(ProjectId("project-home")),
                    "the project the account saved is not there after the restart",
                )
            assertEquals("Home", project.name)
        }

        private suspend fun verifyTheNote() {
            val note =
                assertNotNull(
                    notes.get(NoteId("note-shopping")),
                    "the note the account saved is not there after the restart",
                )
            assertEquals(
                "The shopping list (edited)",
                note.title,
                "the edit the account saved must come back, not the words it was written with",
            )
            assertEquals(
                ProjectId("project-home"),
                note.projectId,
                "the note must still belong to its project after the restart",
            )
        }

        private suspend fun verifyTheTag() {
            val tag =
                assertNotNull(
                    tags.get(TagId("tag-errands")),
                    "the tag the account saved is not there after the restart",
                )
            assertEquals("Errands", tag.name)
        }

        /**
         * The tag of the task is a relation of its own: the link table is where it lives,
         * and a link that is not there is a task that lost its tag.
         */
        private suspend fun verifyTheTagOfTheTask() {
            assertEquals(
                listOf("tag-errands"),
                database
                    .taskDao()
                    .listAllTagsForUser(owner.value)
                    .map { it.tagId },
                "the tag of the task must still be attached to it after the restart",
            )
        }
    }
}
