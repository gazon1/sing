package com.singularity.todo.core.backup

import co.touchlab.kermit.Logger
import com.singularity.todo.core.attachments.AttachmentStorage
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.AppDatabaseFactory
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.contract.createSqlDriver
import com.singularity.todo.core.files.JvmFileSourceFactory
import com.singularity.todo.core.files.JvmFileSystem
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.importer.GenerateParams
import com.singularity.todo.importer.SyntheticBackupArchive
import com.singularity.todo.importer.SyntheticBackupGenerator
import com.singularity.todo.test.fakes.FakeTasksSettingsRepository
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The generated dataset reaches the database through the app's own importer (#3447).
 *
 * The generator has its own tests, and the importer has its own tests, and the
 * importer's own tests build their payloads by hand. Between them there was no
 * single test that took a **generated** dataset — one with the seven additional
 * collections filled — through the **production** import path and checked that
 * the rows landed. A generator that produced a payload the importer silently
 * dropped would have passed every test that existed.
 *
 * So this test does exactly that join: [SyntheticBackupGenerator] writes the
 * dataset, the app's [BackupImporter] restores it, and the rows are read back
 * out of a real Room database.
 *
 * Both output forms are covered: the archive the app restores, and the dataset
 * directory the generator writes when the dataset does not fit the archive
 * budget (#3197). Only the reader differs between them — the importer is the
 * same one, and the importer is what is under test.
 */
@Tag("slow")
@Tag("slow:data")
class GeneratedDatasetRestoreIntegrationTest {
    private lateinit var database: AppDatabase

    /** A directory of this test's own: the database and the dataset live in it. */
    @TempDir
    lateinit var workspace: Path

    @AfterTest
    fun tearDown() {
        if (::database.isInitialized) database.close()
    }

    @Test
    fun `a generated dataset restores through the app's own importer`() =
        runTest {
            openDatabase()
            val dataset = SyntheticBackupGenerator.generate(PARAMS)
            val archive = workspace.resolve("dataset.zip").toFile()
            SyntheticBackupArchive.write(PARAMS, archive.path)

            val restored = restore(archive.path, JvmBackupCodec(), OWNER)

            assertRestored(restored, dataset.payload, OWNER)
        }

    @Test
    fun `the same dataset restores from a dataset directory through the same importer`() =
        runTest {
            openDatabase()
            val dataset = SyntheticBackupGenerator.generate(PARAMS)
            val directory = workspace.resolve("dataset-directory").toFile()
            SyntheticBackupArchive.writeDirectory(PARAMS, directory.path)

            val restored = restore(directory.path, DesktopDatasetDirectoryBackupCodec(directory), OWNER)

            assertRestored(restored, dataset.payload, OWNER)
        }

    /**
     * Restores through the production importer and returns what it reported.
     *
     * The importer is the app's own: the real DAOs of a real Room database, the
     * real unit of work, the real codec of the form under test.
     */
    private suspend fun restore(
        datasetPath: String,
        codec: BackupCodec,
        owner: UserId,
    ): RestoreResult {
        val fs = JvmFileSystem()
        val importer =
            BackupImporter(
                log = Logger.withTag("GeneratedDatasetRestoreIntegrationTest"),
                taskDao = database.taskDao(),
                noteDao = database.noteDao(),
                projectDao = database.projectDao(),
                tagDao = database.tagDao(),
                reminderDao = database.reminderDao(),
                projectReminderDao = database.projectReminderDao(),
                checklistDao = database.checklistDao(),
                tagGroupDao = database.tagGroupDao(),
                projectTagGroupDao = database.projectInheritedTagGroupDao(),
                savedSearchDao = database.savedSearchDao(),
                timeEntryDao = database.timeEntryDao(),
                profileDao = database.profileDao(),
                agendaViewDao = database.agendaViewDao(),
                attachmentDao = database.attachmentDao(),
                annotationDao = database.annotationDao(),
                chatConversationDao = database.chatConversationDao(),
                chatMessageDao = database.chatMessageDao(),
                attachmentStorage = AttachmentStorage(fs, workspace.resolve("attachments").toFile().absolutePath),
                codec = codec,
                createFileSource = JvmFileSourceFactory(),
                tasksSettings = FakeTasksSettingsRepository(),
                unitOfWork = RoomUnitOfWork(database),
            )
        val result =
            importer.import(
                importOptions {
                    sourcePath = datasetPath
                    targetUserId = owner
                },
            )
        assertTrue(result.isSuccess, "the restore failed: ${result.exceptionOrNull()}")
        return result.getOrThrow()
    }

    /**
     * Checks that the rows of the generated dataset landed, and that they landed
     * whole: the counts of every selected collection, the references between
     * them, and the owner they belong to.
     */
    private suspend fun assertRestored(
        restored: RestoreResult,
        payload: BackupPayload,
        owner: UserId,
    ) {
        assertImporterCounts(restored, payload)

        assertAgendaViews(payload, owner)
        assertReminders(payload, owner)
        assertTagGroups(payload, owner)
        assertSavedSearches(payload, owner)
        assertTimeEntries(payload, owner)
        assertNoLeakToAnotherProfile()
    }

    /**
     * What the importer says it applied.
     *
     * A count the importer reports is a count of the payload, not a count of
     * the database — the rows themselves are read back out below.
     */
    private fun assertImporterCounts(
        restored: RestoreResult,
        payload: BackupPayload,
    ) {
        val counts = restored.entityCounts
        assertEquals(
            payload.agendaViews.size,
            counts.agendaViews,
            "the importer reports the agenda views of the dataset",
        )
        assertEquals(payload.taskReminders.size, counts.taskReminders, "the importer reports the task reminders")
        assertEquals(
            payload.projectReminders.size,
            counts.projectReminders,
            "the importer reports the project reminders",
        )
        assertEquals(payload.tagGroups.size, counts.tagGroups, "the importer reports the tag groups")
        assertEquals(
            payload.projectTagGroups.size,
            counts.projectTagGroups,
            "the importer reports the project tag group links",
        )
        assertEquals(payload.savedSearches.size, counts.savedSearches, "the importer reports the saved searches")
        assertEquals(payload.timeEntries.size, counts.timeEntries, "the importer reports the time entries")
    }

    /** The agenda views: the rows the person saved, with their sections. */
    private suspend fun assertAgendaViews(
        payload: BackupPayload,
        owner: UserId,
    ) {
        val views = database.agendaViewDao().listAllForUser(owner.value)
        val actualById = views.associateBy { it.id }
        assertEquals(
            payload.agendaViews.map { it.id }.toSet(),
            actualById.keys,
            "every generated agenda view is restored under its own id",
        )
        payload.agendaViews.forEach { generated ->
            val row = actualById.getValue(generated.id)
            assertEquals(generated.name, row.name, "the agenda view '${generated.id}' keeps its name")
            assertEquals(
                generated.sectionsJson,
                row.sectionsJson,
                "the agenda view '${generated.id}' keeps its sections",
            )
            assertEquals(
                generated.createdAt,
                row.createdAt,
                "the agenda view '${generated.id}' keeps its creation time",
            )
            assertEquals(
                generated.updatedAt,
                row.updatedAt,
                "the agenda view '${generated.id}' keeps its update time",
            )
        }
    }

    /**
     * The reminders: the row, the task or the project it hangs off, and the
     * agenda view the task reminder points at.
     */
    private suspend fun assertReminders(
        payload: BackupPayload,
        owner: UserId,
    ) {
        assertTaskReminders(payload, owner)
        assertProjectReminders(payload, owner)
    }

    /**
     * The task reminders: the task each one hangs off and the agenda view it
     * points at — the two references the generated payload carried.
     */
    private suspend fun assertTaskReminders(
        payload: BackupPayload,
        owner: UserId,
    ) {
        val taskIds =
            database
                .taskDao()
                .listAllForUser(owner.value)
                .map { it.id }
                .toSet()
        val viewIds =
            database
                .agendaViewDao()
                .listAllForUser(owner.value)
                .map { it.id }
                .toSet()

        val taskReminders = database.reminderDao().listAllForUser(owner.value)
        val actualById = taskReminders.associateBy { it.id }
        assertEquals(
            payload.taskReminders.map { it.id }.toSet(),
            actualById.keys,
            "every generated task reminder is restored under its own id",
        )
        payload.taskReminders.forEach { generated ->
            val row = actualById.getValue(generated.id)
            assertEquals(
                generated.taskId,
                row.taskId,
                "the reminder '${generated.id}' hangs off the task it was generated for",
            )
            assertTrue(row.taskId in taskIds, "the reminder '${generated.id}' points at a restored task")
            assertEquals(
                generated.viewId,
                row.viewId,
                "the reminder '${generated.id}' keeps the agenda view it was generated for",
            )
            row.viewId?.let { viewId ->
                assertTrue(viewId in viewIds, "the reminder '${generated.id}' points at a restored agenda view")
            }
            assertEquals(
                generated.type,
                row.type,
                "the reminder '${generated.id}' keeps its kind",
            )
            assertEquals(
                generated.offsetMinutes,
                row.offsetMinutes,
                "the reminder '${generated.id}' keeps its offset",
            )
            assertEquals(
                generated.fireAt,
                row.fireAt,
                "the reminder '${generated.id}' keeps its fire time",
            )
            assertEquals(
                generated.recurringPattern,
                row.recurringPattern,
                "the reminder '${generated.id}' keeps its recurrence",
            )
            assertEquals(
                generated.lastFiredAt,
                row.lastFiredAt,
                "the reminder '${generated.id}' keeps its last fire time",
            )
            assertEquals(
                generated.createdAt,
                row.createdAt,
                "the reminder '${generated.id}' keeps its creation time",
            )
            assertEquals(
                generated.updatedAt,
                row.updatedAt,
                "the reminder '${generated.id}' keeps its update time",
            )
            assertEquals(owner.value, row.userId, "the reminder '${generated.id}' belongs to the restoring profile")
        }
    }

    /**
     * The project reminders: the project each one hangs off.
     */
    private suspend fun assertProjectReminders(
        payload: BackupPayload,
        owner: UserId,
    ) {
        val projectIds =
            database
                .projectDao()
                .listAllForUser(owner.value)
                .map { it.id }
                .toSet()

        val projectReminders = database.projectReminderDao().listAllForUser(owner.value)
        val actualProjectById = projectReminders.associateBy { it.id }
        assertEquals(
            payload.projectReminders.map { it.id }.toSet(),
            actualProjectById.keys,
            "every generated project reminder is restored under its own id",
        )
        payload.projectReminders.forEach { generated ->
            val row = actualProjectById.getValue(generated.id)
            assertEquals(
                generated.projectId,
                row.projectId,
                "the project reminder '${generated.id}' hangs off the project it was generated for",
            )
            assertTrue(row.projectId in projectIds, "the reminder '${generated.id}' points at a restored project")
            assertEquals(
                generated.fireAt,
                row.fireAt,
                "the project reminder '${generated.id}' keeps its fire time",
            )
            assertEquals(
                generated.lastFiredAt,
                row.lastFiredAt,
                "the project reminder '${generated.id}' keeps its last fire time",
            )
            assertEquals(
                generated.createdAt,
                row.createdAt,
                "the project reminder '${generated.id}' keeps its creation time",
            )
            assertEquals(
                generated.updatedAt,
                row.updatedAt,
                "the project reminder '${generated.id}' keeps its update time",
            )
            assertEquals(owner.value, row.userId, "the reminder '${generated.id}' belongs to the restoring profile")
        }
    }

    /**
     * The tag groups: the rows, the tags that hang off them, and the projects
     * that inherit them.
     */
    private suspend fun assertTagGroups(
        payload: BackupPayload,
        owner: UserId,
    ) {
        val projectIds =
            database
                .projectDao()
                .listAllForUser(owner.value)
                .map { it.id }
                .toSet()
        val groupIds =
            database
                .tagGroupDao()
                .listAllForUser(owner.value)
                .map { it.id }
                .toSet()
        val groups = database.tagGroupDao().listAllForUser(owner.value)
        val actualById = groups.associateBy { it.id }
        assertEquals(
            payload.tagGroups.map { it.id }.toSet(),
            actualById.keys,
            "every generated tag group is restored under its own id",
        )
        payload.tagGroups.forEach { generated ->
            val row = actualById.getValue(generated.id)
            assertEquals(generated.name, row.name, "the tag group '${generated.id}' keeps its name")
            assertEquals(generated.color, row.color, "the tag group '${generated.id}' keeps its color")
            assertEquals(
                generated.createdAt,
                row.createdAt,
                "the tag group '${generated.id}' keeps its creation time",
            )
            assertEquals(
                generated.updatedAt,
                row.updatedAt,
                "the tag group '${generated.id}' keeps its update time",
            )
            assertEquals(
                generated.deletedAt,
                row.deletedAt,
                "the tag group '${generated.id}' keeps its trashed state",
            )
        }
        val tagsById = database.tagDao().listAllForUser(owner.value).associateBy { it.id }
        payload.tags.forEach { generated ->
            val row = tagsById[generated.id]
            assertTrue(row != null, "the tag '${generated.id}' is restored under its own id")
            row ?: return@forEach
            assertEquals(
                generated.groupId,
                row.groupId,
                "the tag '${generated.id}' hangs off the group it was generated for",
            )
            row.groupId?.let { groupId ->
                assertTrue(groupId in groupIds, "the tag '${generated.id}' hangs off a restored tag group")
            }
        }
        val links = database.projectInheritedTagGroupDao().listAllForUser(owner.value)
        assertEquals(
            payload.projectTagGroups.map { it.projectId to it.tagGroupId }.toSet(),
            links.map { it.projectId to it.tagGroupId }.toSet(),
            "every generated project tag group link is restored",
        )
        links.forEach { link ->
            assertTrue(link.projectId in projectIds, "the link points at a restored project")
            assertTrue(link.tagGroupId in groupIds, "the link points at a restored tag group")
        }
    }

    /** The saved searches: standalone rows, but they are still rows of the profile. */
    private suspend fun assertSavedSearches(
        payload: BackupPayload,
        owner: UserId,
    ) {
        val searches = database.savedSearchDao().listAllForUser(owner.value)
        val actualById = searches.associateBy { it.id }
        assertEquals(
            payload.savedSearches.map { it.id }.toSet(),
            actualById.keys,
            "every generated saved search is restored under its own id",
        )
        payload.savedSearches.forEach { generated ->
            val row = actualById.getValue(generated.id)
            assertEquals(generated.name, row.name, "the saved search '${generated.id}' keeps its name")
            assertEquals(generated.queryString, row.queryString, "the saved search '${generated.id}' keeps its query")
            assertEquals(
                generated.createdAt,
                row.createdAt,
                "the saved search '${generated.id}' keeps its creation time",
            )
            assertEquals(
                generated.updatedAt,
                row.updatedAt,
                "the saved search '${generated.id}' keeps its update time",
            )
            assertEquals(owner.value, row.userId, "the saved search '${generated.id}' belongs to the restoring profile")
        }
    }

    /** The time entries: the row and the task it was spent on. */
    private suspend fun assertTimeEntries(
        payload: BackupPayload,
        owner: UserId,
    ) {
        val taskIds =
            database
                .taskDao()
                .listAllForUser(owner.value)
                .map { it.id }
                .toSet()
        val entries = database.timeEntryDao().listAllForUser(owner.value)
        val actualById = entries.associateBy { it.id }
        assertEquals(
            payload.timeEntries.map { it.id }.toSet(),
            actualById.keys,
            "every generated time entry is restored under its own id",
        )
        payload.timeEntries.forEach { generated ->
            val row = actualById.getValue(generated.id)
            assertEquals(
                generated.taskId,
                row.taskId,
                "the time entry '${generated.id}' was spent on the task it was generated for",
            )
            assertTrue(row.taskId in taskIds, "the time entry '${generated.id}' points at a restored task")
            assertEquals(
                generated.startedAt,
                row.startedAt,
                "the time entry '${generated.id}' keeps its start time",
            )
            assertEquals(
                generated.endedAt,
                row.endedAt,
                "the time entry '${generated.id}' keeps its end time",
            )
            assertEquals(generated.kind, row.kind, "the time entry '${generated.id}' keeps its kind")
            assertEquals(generated.source, row.source, "the time entry '${generated.id}' keeps its source")
            assertEquals(generated.note, row.note, "the time entry '${generated.id}' keeps its note")
            assertEquals(
                generated.createdAt,
                row.createdAt,
                "the time entry '${generated.id}' keeps its creation time",
            )
            assertEquals(
                generated.updatedAt,
                row.updatedAt,
                "the time entry '${generated.id}' keeps its update time",
            )
            assertEquals(owner.value, row.userId, "the time entry '${generated.id}' belongs to the restoring profile")
        }
    }

    /** The owner boundary: another profile sees none of it. */
    private suspend fun assertNoLeakToAnotherProfile() {
        val stranger = UserId("someone-else")
        assertEquals(
            0,
            database.agendaViewDao().listAllForUser(stranger.value).size,
            "no agenda view leaks to another profile",
        )
        assertEquals(
            0,
            database.reminderDao().listAllForUser(stranger.value).size,
            "no task reminder leaks to another profile",
        )
        assertEquals(
            0,
            database.projectReminderDao().listAllForUser(stranger.value).size,
            "no project reminder leaks to another profile",
        )
        assertEquals(
            0,
            database.tagGroupDao().listAllForUser(stranger.value).size,
            "no tag group leaks to another profile",
        )
        assertEquals(
            0,
            database.savedSearchDao().listAllForUser(stranger.value).size,
            "no saved search leaks to another profile",
        )
        assertEquals(
            0,
            database.timeEntryDao().listAllForUser(stranger.value).size,
            "no time entry leaks to another profile",
        )
    }

    /**
     * The database the restore writes into: a real Room database on a file of its
     * own, so the rows are the rows the app's own queries would read.
     */
    private fun openDatabase() {
        database =
            AppDatabaseFactory.build(
                createSqlDriver(),
                workspace.resolve("restore.db").toFile().absolutePath,
            )
    }

    private companion object {
        val OWNER = UserId("generated-dataset-owner")

        /**
         * One mixed scenario: every collection the generator can fill is filled.
         *
         * Small on purpose — the test is about the join between the generator and
         * the importer, not about the size of a dataset. The counts are not zero,
         * because a collection of zero rows proves nothing about a collection.
         */
        val PARAMS =
            GenerateParams(
                seed = 3447L,
                tasks = 40,
                projects = 6,
                taskHierarchyDepth = 2,
                subtaskShare = 0.25,
                tags = 12,
                dependencyDensity = 0.1,
                notes = 5,
                checklistItems = 10,
                agendaViews = 3,
                taskReminders = 6,
                projectReminders = 3,
                tagGroups = 3,
                projectTagGroups = 4,
                savedSearches = 2,
                timeEntries = 5,
            )
    }
}
