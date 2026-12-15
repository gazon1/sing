package com.singularity.todo.persistence

import android.content.Context
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.MediumTest
import androidx.test.platform.app.InstrumentationRegistry
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.AppDatabaseFactory
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.contract.createSqlDriver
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.time.Clock
import com.singularity.todo.feature.tags.Tag as DomainTag

/**
 * The Android client: the data the account committed is there after the process that wrote it is gone.
 *
 * ## What this is about
 *
 * The personal-use readiness contract says that an acknowledged save survives a
 * restart: the person closes the app, opens it again, and the work they saved is
 * still there — the tasks, the notes, the projects, and the relations between
 * them. Nothing in the unit tests said so. They wrote a row and read it back
 * through the same connection, which proves that Room can write a row, not that
 * the file the application opens on the next start holds it.
 *
 * So this test does what a restart is: it writes through the production write
 * path, closes the database the way closing the application closes it, and then
 * reads the profile back from a process that did not exist when the rows were
 * written.
 *
 * ## How the process really dies
 *
 * An instrumentation test runs *inside* the application process. A test that
 * killed that process would be killed with it, so the death has to happen
 * between two runs of the test, and the test has to be able to say which run it
 * is:
 *
 * 1. The **write** run writes the profile through the production repositories,
 *    closes the database — the close is the commit — and writes down the id of
 *    the process that did it.
 * 2. The process is terminated. `scripts/run-android-restart-proof.py` does it
 *    with `am force-stop`, which ends the process without uninstalling the app
 *    and without clearing its data. Nothing of the writing process is left;
 *    the rows are on the disk.
 * 3. The **read** run is a new process, started after the first one died. It
 *    finds the note the write run left behind, checks that the process that
 *    wrote the rows is gone, checks that it is a different process, and reads
 *    the profile back through the production repositories.
 *
 * The phase comes from the instrumentation argument `restartProofPhase`
 * (`write` or `read`). Without it the test decides for itself: a note from a
 * process that is no longer alive means the read run, anything else means the
 * write run. So a plain device run still proves the write path and the values,
 * and the orchestrated run proves the survival across the death.
 *
 * ## Why not a second process in the same APK
 *
 * The usual way to have a second process of the same application is a
 * component declared with `android:process`. On some vendor ROMs — the one this
 * proof was written on refuses every APK that declares it — that attribute
 * makes the package un-installable, so the proof would have cost the debug
 * build its ability to be installed at all. Two runs and a real termination say
 * the same thing and cost nothing outside the test.
 *
 * ## What is committed and what is not
 *
 * The rows are the ones of an ordinary working session: a task, a sub-task of
 * it, a tag on the sub-task, a project, and a note in the project. The task is
 * completed and reopened, so what is written is a state that changed and was
 * committed. Nothing here is a draft: a draft is held by the editor and is not
 * a row, and this contract says nothing about drafts surviving.
 *
 * ## The profile is disposable
 *
 * The rows are written under a profile id of the test's own, into a database
 * file of the test's own, in the application's own database directory: the
 * same directory, the same factory, the same migrations and the same SQLite
 * the application ships. The file is deleted afterwards. The person's own rows
 * are never read and never written.
 *
 * ## The two platforms are separate
 *
 * The desktop tier covers the other half — the application closed and started
 * again against the same application data directory — and it is a different
 * test on a different platform. One of them passing says nothing about the
 * other.
 */
@RunWith(AndroidJUnit4::class)
@MediumTest
@Suppress("NoRunBlocking") // Instrumented tests use runBlocking to drive suspend functions synchronously.
class CommittedDataSurvivesRestartTest {
    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    /** The account the proof writes under. */
    private val owner = UserId("android-restart-owner")

    /** Which half of the proof this run is. */
    private val phase: String
        get() =
            InstrumentationRegistry
                .getArguments()
                .getString(PHASE_ARGUMENT)
                ?: PHASE_AUTO

    @Test
    fun theDataTheAccountCommittedIsThereAfterTheProcessThatWroteItIsGone() {
        when (phase) {
            PHASE_WRITE -> writeTheProfile()
            PHASE_READ -> readTheProfile()
            else -> if (theWritingProcessIsGone()) readTheProfile() else writeTheProfile()
        }
    }

    /**
     * A database that cannot be read is reported — not replaced by an empty account.
     *
     * The failure mode this guards is the quiet one: the application cannot open
     * the file, falls back to a fresh database, and shows an account with nothing
     * in it. The person sees an empty application and concludes that their work
     * is gone. The startup must surface the failure instead, and it must leave
     * the file alone: the file that cannot be read may be the only copy of the
     * data.
     */
    @Test
    fun aDatabaseThatCannotBeReadIsReportedNotReplacedByAnEmptyAccount() {
        val broken = context.getDatabasePath(BROKEN_DATABASE_NAME)
        broken.parentFile?.mkdirs()
        broken.writeText("this file is not a database")

        try {
            // The failure may come at the open or at the first read; both are the
            // startup reporting the failure, and both must be a failure.
            val read =
                runCatching {
                    runBlocking {
                        val database = AppDatabaseFactory.build(createSqlDriver(), broken.absolutePath)
                        try {
                            database.taskDao().listAllForUser(owner.value)
                        } finally {
                            // The close does not depend on the read. A database
                            // that cannot be read is still a database that has to
                            // be closed, and a read that throws must not leave
                            // the connection open behind it.
                            database.close()
                        }
                    }
                }
            assertTrue(
                "an unreadable database must be reported; an empty account is not a recovery",
                read.isFailure,
            )
            assertTrue(
                "the unreadable file must be left alone — it may be the only copy of the data",
                broken.isFile,
            )
        } finally {
            // The fixture is disposable, and it is disposable on every outcome:
            // a run that failed the assertion above must not leave the broken
            // file behind for the next run to trip over. The cleanup is quiet —
            // a cleanup error must not mask the failure the test is about.
            deleteQuietly(broken)
            deleteQuietly(File(broken.path + "-wal"))
            deleteQuietly(File(broken.path + "-shm"))
        }
    }

    // ─── the two halves of the proof ───────────────────────────────────────────

    /**
     * The first half: the person works, the writes are committed, the process
     * writes down that it was here.
     */
    private fun writeTheProfile() {
        // A fresh fixture: the rows of a previous run would be in the way of a
        // write that is supposed to create them.
        deleteTheFixture()

        val database = openTheDatabase()
        try {
            runBlocking { TheAccount(database).writeTheProfile() }
        } finally {
            // The close is the commit. The note below is written after it, so
            // the note can only exist if the rows were committed.
            database.close()
        }

        theNote().writeText("pid=${Process.myPid()}\n")

        // The rows are there, right now: this run says so about the write path
        // and about the values, so a plain device run is not silent.
        assertTheProfile()
    }

    /**
     * The second half: the process that wrote the rows is gone, and this is a
     * different process reading what it left behind.
     */
    private fun readTheProfile() {
        try {
            val note = theNote().takeIf { it.isFile }
            val writingProcess =
                note
                    .mustBeThere(
                        "the run that writes the rows never ran, or its note is gone — there is nothing to read back",
                    ).readText()
                    .trim()
                    .removePrefix("pid=")
                    .toInt()

            assertTrue(
                "the process that wrote the rows ($writingProcess) must be gone before they are read back; " +
                    "a process that is still alive has not been terminated, and nothing has been proven",
                !isAlive(writingProcess),
            )
            assertNotEquals(
                "the reader must be a process that did not write the rows",
                writingProcess,
                Process.myPid(),
            )

            assertTheProfile()
        } finally {
            // The fixture is disposable: the next run starts from nothing.
            deleteTheFixture()
        }
    }

    /** The profile, read back through the production repositories. */
    private fun assertTheProfile() {
        val database = openTheDatabase()
        try {
            runBlocking { TheAccount(database).verifyTheProfile() }
        } finally {
            database.close()
        }
    }

    /** The row that has to be there, with the message that says what is missing. */
    private fun <T : Any> T?.mustBeThere(message: String): T {
        assertNotNull(message, this)
        return this!!
    }

    /** Whether the process that wrote the rows is still alive. */
    private fun isAlive(processId: Int): Boolean = File("/proc/$processId").exists()

    /** Whether the note of the writing process is there, and names a process that is gone. */
    private fun theWritingProcessIsGone(): Boolean {
        val note = theNote()
        if (!note.isFile) return false
        val processId =
            note
                .readText()
                .trim()
                .removePrefix("pid=")
                .toIntOrNull() ?: return false
        return !isAlive(processId)
    }

    /** The note that says which process wrote the rows. */
    private fun theNote(): File = File(context.filesDir, NOTE_NAME)

    /** The application's own database file, opened the way the application opens it. */
    private fun openTheDatabase(): AppDatabase {
        val file = context.getDatabasePath(DATABASE_NAME)
        file.parentFile?.mkdirs()
        return AppDatabaseFactory.build(createSqlDriver(), file.absolutePath)
    }

    /** The file the proof writes into, and the two companions SQLite keeps beside it. */
    private fun deleteTheFixture() {
        val file = context.getDatabasePath(DATABASE_NAME)
        file.delete()
        File(file.path + "-wal").delete()
        File(file.path + "-shm").delete()
        theNote().delete()
    }

    /**
     * Deletes a file of the fixture, quietly.
     *
     * The cleanup of a test must not be the reason a test fails: the file is
     * gone either way, and a failure to remove it says nothing about the
     * failure the test is about.
     */
    private fun deleteQuietly(file: File) {
        runCatching { file.delete() }
    }

    // ─── the account the proof writes and reads ─────────────────────────────────

    /**
     * The account the proof writes under and reads back.
     *
     * The repositories are the production ones, and they write through the
     * production unit of work: the durable side of a write — the database, the
     * transaction, the file — is the real one. What is faked is the environment
     * around it: the identity of the profile and the sync transport.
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

        /**
         * The profile the person leaves behind.
         *
         * A task that is created, edited, completed and reopened; a sub-task that
         * hangs off it; the project the work belongs to; the tag the task carries; a
         * note of the project, edited after it was written.
         */
        suspend fun writeTheProfile() {
            writeTheProject()
            writeTheTag()
            writeTheTasks()
            writeTheNote()
            completeTheWork()
        }

        /** The profile, read back through the production repositories. */
        suspend fun verifyTheProfile() {
            verifyTheTasks()
            verifyTheProject()
            verifyTheNote()
            verifyTheTag()
        }

        private suspend fun writeTheProject() {
            projects.upsert(
                ProjectDocument(
                    project =
                        Project(
                            id = ProjectId(PROJECT_ID),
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
                    id = TagId(TAG_ID),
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
                        id = TaskId(PARENT_TASK_ID),
                        title = "Buy milk",
                        userId = owner,
                        createdAt = now,
                        updatedAt = now,
                        projectId = ProjectId(PROJECT_ID),
                    ),
                ).getOrThrow()

            tasks
                .create(
                    Task(
                        id = TaskId(CHILD_TASK_ID),
                        title = "Buy oat milk",
                        userId = owner,
                        createdAt = now,
                        updatedAt = now,
                        parentTaskId = TaskId(PARENT_TASK_ID),
                    ),
                ).getOrThrow()

            // The edit of the sub-task.
            tasks
                .update(
                    Task(
                        id = TaskId(CHILD_TASK_ID),
                        title = "Buy oat milk, two litres",
                        userId = owner,
                        createdAt = now,
                        updatedAt = now,
                        parentTaskId = TaskId(PARENT_TASK_ID),
                    ),
                ).getOrThrow()

            // The tag of the sub-task.
            tasks.setTags(TaskId(CHILD_TASK_ID), listOf(TagId(TAG_ID))).getOrThrow()
        }

        private suspend fun writeTheNote() {
            notes.upsert(
                Note(
                    id = NoteId(NOTE_ID),
                    userId = owner,
                    title = "The shopping list",
                    projectId = ProjectId(PROJECT_ID),
                    createdAt = now,
                    updatedAt = now,
                ),
            )
            notes.upsert(
                Note(
                    id = NoteId(NOTE_ID),
                    userId = owner,
                    title = "The shopping list (edited)",
                    projectId = ProjectId(PROJECT_ID),
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        }

        /**
         * The completion of the sub-task, and the completion and the reopening of
         * the parent: the two states a restart has to tell apart.
         */
        private suspend fun completeTheWork() {
            tasks.complete(TaskId(CHILD_TASK_ID)).getOrThrow()
            tasks.complete(TaskId(PARENT_TASK_ID)).getOrThrow()
            tasks.reopen(TaskId(PARENT_TASK_ID)).getOrThrow()
        }

        private suspend fun verifyTheTasks() {
            val parent =
                tasks
                    .get(TaskId(PARENT_TASK_ID))
                    .mustBeThere("the task the account saved is not there after the restart")
            assertEquals(
                "the saved task must come back with the words it was saved with",
                "Buy milk",
                parent.title,
            )
            assertEquals(
                "the task must still belong to its project after the restart",
                ProjectId(PROJECT_ID),
                parent.projectId,
            )
            assertNull(
                "the reopened task must be open again after the restart",
                parent.completedAt,
            )

            val child =
                tasks
                    .get(TaskId(CHILD_TASK_ID))
                    .mustBeThere("the sub-task the account saved is not there after the restart")
            assertEquals(
                "the edit the account saved must come back, not the words it was created with",
                "Buy oat milk, two litres",
                child.title,
            )
            assertEquals(
                "the sub-task must still hang off its parent after the restart",
                TaskId(PARENT_TASK_ID),
                child.parentTaskId,
            )
            assertNotNull(
                "the completed task must still be completed after the restart",
                child.completedAt,
            )
        }

        private suspend fun verifyTheProject() {
            val project =
                projects
                    .get(ProjectId(PROJECT_ID))
                    .mustBeThere("the project the account saved is not there after the restart")
            assertEquals("the project must come back with the name it was saved with", "Home", project.name)
        }

        private suspend fun verifyTheNote() {
            val note =
                notes
                    .get(NoteId(NOTE_ID))
                    .mustBeThere("the note the account saved is not there after the restart")
            assertEquals(
                "the edit the account saved must come back, not the words it was written with",
                "The shopping list (edited)",
                note.title,
            )
            assertEquals(
                "the note must still belong to its project after the restart",
                ProjectId(PROJECT_ID),
                note.projectId,
            )
        }

        private suspend fun verifyTheTag() {
            val tag =
                tags
                    .get(TagId(TAG_ID))
                    .mustBeThere("the tag the account saved is not there after the restart")
            assertEquals("the tag must come back with the name it was saved with", "Errands", tag.name)

            // The tag of the task is a relation of its own: the link table is where
            // it lives, and a link that is not there is a task that lost its tag.
            assertEquals(
                "the tag of the task must still be attached to it after the restart",
                listOf(TAG_ID),
                database
                    .taskDao()
                    .listAllTagsForUser(owner.value)
                    .map { it.tagId },
            )
        }
    }

    private companion object {
        /** The file the proof writes into; the application's own database directory. */
        const val DATABASE_NAME = "restart-proof.db"

        /** The note that says which process wrote the rows. */
        const val NOTE_NAME = "restart-proof-process.txt"

        /** A file of the test's own, used by the case that needs an unreadable database. */
        const val BROKEN_DATABASE_NAME = "restart-proof-broken.db"

        /** The instrumentation argument that says which half of the proof this run is. */
        const val PHASE_ARGUMENT = "restartProofPhase"

        /** The half that writes the rows. */
        const val PHASE_WRITE = "write"

        /** The half that reads the rows back, in a process that did not write them. */
        const val PHASE_READ = "read"

        /** No half was named: the test decides for itself. */
        const val PHASE_AUTO = "auto"

        /** The task the account leaves behind, and the one that hangs off it. */
        const val PARENT_TASK_ID = "task-parent"

        /** The sub-task of the parent task. */
        const val CHILD_TASK_ID = "task-child"

        /** The project of the account. */
        const val PROJECT_ID = "project-home"

        /** The tag on the sub-task. */
        const val TAG_ID = "tag-errands"

        /** The note of the account. */
        const val NOTE_ID = "note-shopping"
    }
}
