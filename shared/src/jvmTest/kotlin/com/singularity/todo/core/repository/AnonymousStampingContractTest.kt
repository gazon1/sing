package com.singularity.todo.core.repository

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.textIndex
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.FakeSyncRepository
import com.singularity.todo.feature.agenda.SavedAgendaViewId
import com.singularity.todo.feature.agenda.data.SavedAgendaViewsRepositoryImpl
import com.singularity.todo.feature.agenda.domain.model.SavedAgendaView
import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.notes.data.NotesRepositoryImpl
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.projects.data.ProjectsRepositoryImpl
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.search.data.SavedSearchRepositoryImpl
import com.singularity.todo.feature.search.domain.SavedSearch
import com.singularity.todo.feature.search.domain.SavedSearchId
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tags.data.TagsRepositoryImpl
import com.singularity.todo.feature.tasks.data.TaskRepositoryImpl
import com.singularity.todo.feature.tasks.domain.logic.DependencyValidatorImpl
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeUnitOfWork
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Tag
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import com.singularity.todo.feature.tags.Tag as DomainTag

/**
 * What each repository does with an entity that carries no identity.
 *
 * ## Why this is pinned
 *
 * The generic user-scoped contract says that an anonymous stamp is *accepted* —
 * an unstamped entity is what a caller that does not know the identity yet holds.
 * What happens to it afterwards is not one thing: some repositories re-stamp it
 * with the current identity, some write it under the stamp it was given. The
 * contract in [GenericUserScopedRepository] names the difference per repository,
 * and a contract that describes a stronger guarantee than the code enforces is
 * worse than no contract.
 *
 * So this file checks the table against the real repositories, over a real
 * database: the write is what it says, and the row carries the stamp the
 * repository promised.
 *
 * ## What is deliberately NOT changed
 *
 * The differences are pinned, not fixed. A repository that writes an anonymous
 * entity under the anonymous stamp is not making a mistake this PR is here to
 * repair — changing it would move rows between namespaces and change public
 * behaviour. What this file does is make the difference visible, so a change to
 * one of them has to be a decision rather than a side effect.
 */
@Tag("fast")
class AnonymousStampingContractTest {
    private val current = UserId.fromString("u-current")

    @field:AutoClose
    private val fixture = DatabaseTestFixture.inMemory()

    private lateinit var db: AppDatabase
    private lateinit var currentUser: ProfileAwareCurrentUser

    @BeforeTest
    fun setUp() {
        db = fixture.database()
        currentUser = FakeProfileAwareCurrentUser(initialUserId = current)
    }

    // ─── Notes: the stamp it was given on create, the current one on update ─────

    @Test
    fun `a note created with an anonymous stamp keeps that stamp`() =
        runTest {
            val created = notesRepository().create(note(userId = UserId.anonymous)).getOrThrow()

            assertEquals(
                UserId.anonymous.value,
                created.userId.value,
                "the notes repository writes the stamp it was given on create — the " +
                    "caller owns the stamp there",
            )
            assertNotNull(
                db.noteDao().getByIdForUser("note-1", UserId.anonymous.value),
                "the row itself must be under the anonymous stamp — a returned entity " +
                    "that says so while the row says otherwise is a lie the caller " +
                    "cannot see",
            )
            assertNull(
                db.noteDao().getByIdForUser("note-1", current.value),
                "the row must not be under the current identity's namespace either",
            )
        }

    @Test
    fun `a note updated with an anonymous stamp is re-stamped with the current identity`() =
        runTest {
            val repository = notesRepository()
            val created = repository.create(note(userId = current)).getOrThrow()

            val updated = repository.update(created.copy(userId = UserId.anonymous)).getOrThrow()

            assertEquals(
                current.value,
                updated.userId.value,
                "the notes repository re-stamps an anonymous entity on update — the row " +
                    "would otherwise land in a namespace nobody reads",
            )
            assertNotNull(
                db.noteDao().getByIdForUser("note-1", current.value),
                "the re-stamped row must be under the current identity — the update is " +
                    "where the stamp moves",
            )
            assertNull(
                db.noteDao().getByIdForUser("note-1", UserId.anonymous.value),
                "the row must not be left under the anonymous namespace as well",
            )
        }

    // ─── Projects: the same shape as the notes ─────────────────────────────────

    @Test
    fun `a project created with an anonymous stamp keeps that stamp`() =
        runTest {
            val created = projectsRepository().create(project(userId = UserId.anonymous)).getOrThrow()

            assertEquals(
                UserId.anonymous.value,
                created.userId.value,
                "the projects repository writes the stamp it was given on create",
            )
            assertNotNull(
                db.projectDao().getByIdForUser("project-1", UserId.anonymous.value),
                "the row itself must carry the anonymous stamp the entity reported",
            )
            assertNull(
                db.projectDao().getByIdForUser("project-1", current.value),
                "the row must not be under the current identity's namespace either",
            )
        }

    @Test
    fun `a project updated with an anonymous stamp is re-stamped with the current identity`() =
        runTest {
            val repository = projectsRepository()
            val created = repository.create(project(userId = current)).getOrThrow()

            val updated = repository.update(created.copy(userId = UserId.anonymous)).getOrThrow()

            assertEquals(current.value, updated.userId.value)
            assertNotNull(
                db.projectDao().getByIdForUser("project-1", current.value),
                "the re-stamped row must be under the current identity",
            )
        }

    // ─── Tags: the stamp it was given, on both paths ───────────────────────────

    @Test
    fun `a tag created with an anonymous stamp keeps that stamp`() =
        runTest {
            val created = tagsRepository().create(tag(userId = UserId.anonymous)).getOrThrow()

            assertEquals(
                UserId.anonymous.value,
                created.userId.value,
                "the tags repository writes the entity under the stamp it was given",
            )
            assertEquals(
                1,
                db.tagDao().listAllForUser(UserId.anonymous.value).size,
                "the row itself must be under the anonymous stamp",
            )
            assertTrue(
                db.tagDao().listAllForUser(current.value).isEmpty(),
                "the row must not be under the current identity's namespace either",
            )
        }

    @Test
    fun `a tag updated with an anonymous stamp keeps that stamp`() =
        runTest {
            val repository = tagsRepository()
            val created = repository.create(tag(userId = current)).getOrThrow()

            val updated = repository.update(created.copy(userId = UserId.anonymous)).getOrThrow()

            assertEquals(
                UserId.anonymous.value,
                updated.userId.value,
                "the tags repository writes the entity under the stamp it was given — on " +
                    "the update path as well",
            )
            assertEquals(
                1,
                db.tagDao().listAllForUser(UserId.anonymous.value).size,
                "the row must still be under the anonymous stamp after the update",
            )
        }

    // ─── Saved agenda views: re-stamped ──────────────────────────────────────

    @Test
    fun `a saved agenda view created with an anonymous stamp is re-stamped`() =
        runTest {
            val created = agendaViewsRepository().create(view(userId = UserId.anonymous)).getOrThrow()

            assertEquals(
                current.value,
                created.userId.value,
                "the saved agenda views repository stamps the entity with the current " +
                    "identity",
            )
            assertEquals(
                1,
                db.agendaViewDao().listAllForUser(current.value).size,
                "the row itself must be under the current identity",
            )
        }

    // ─── Saved searches: re-stamped, under the repository's own guard ─────────

    @Test
    fun `a saved search created with an anonymous stamp is re-stamped`() =
        runTest {
            val created = savedSearchRepository().upsert(search(userId = UserId.anonymous)).getOrThrow()

            assertEquals(
                current.value,
                created.userId.value,
                "the saved searches repository stamps the entity with the current identity",
            )
            assertEquals(
                1,
                db.savedSearchDao().listAllForUser(current.value).size,
                "the row itself must be under the current identity",
            )
            assertTrue(
                db.savedSearchDao().listAllForUser(UserId.anonymous.value).isEmpty(),
                "the row must not be left under the anonymous namespace",
            )
        }

    @Test
    fun `a saved search of another user is refused`() =
        runTest {
            val failure = savedSearchRepository().upsert(search(userId = UserId.fromString("somebody-else")))

            assertTrue(
                failure.isFailure,
                "the saved searches repository guards its writes with its own check",
            )
            assertTrue(
                db.savedSearchDao().listAllForUser(UserId.fromString("somebody-else").value).isEmpty(),
                "a refused write must leave no row behind — in the writer's namespace " +
                    "or in the caller's",
            )
            assertTrue(
                db.savedSearchDao().listAllForUser(current.value).isEmpty(),
                "a refused write must leave no row behind — in the writer's namespace " +
                    "or in the caller's",
            )
        }

    // ─── Tasks: re-stamped, on create and on update ───────────────────────────

    @Test
    fun `a task created with an anonymous stamp is re-stamped`() =
        runTest {
            val created = taskRepository().create(task(userId = UserId.anonymous)).getOrThrow()

            assertEquals(
                current.value,
                created.userId.value,
                "the tasks repository stamps the entity with the current identity on create",
            )
            assertEquals(
                1,
                db.taskDao().listAllForUser(current.value).size,
                "the row itself must be under the current identity",
            )
        }

    @Test
    fun `a task updated with an anonymous stamp is re-stamped`() =
        runTest {
            val repository = taskRepository()
            val created = repository.create(task(userId = current)).getOrThrow()

            val updated = repository.update(created.copy(userId = UserId.anonymous)).getOrThrow()

            assertEquals(current.value, updated.userId.value)
            assertEquals(
                1,
                db.taskDao().listAllForUser(current.value).size,
                "the re-stamped row must be under the current identity",
            )
        }

    // ─── The repositories ──────────────────────────────────────────────────────

    private fun notesRepository() =
        NotesRepositoryImpl(
            noteDao = db.noteDao(),
            textIndex = db.textIndex(currentUser),
            clock = Clock.System,
            currentUser = currentUser,
            syncRepository = FakeSyncRepository(),
            unitOfWork = FakeUnitOfWork(),
        )

    private fun projectsRepository() =
        ProjectsRepositoryImpl(
            projectDao = db.projectDao(),
            inheritedTagGroupDao = db.projectInheritedTagGroupDao(),
            clock = Clock.System,
            currentUser = currentUser,
            syncRepository = FakeSyncRepository(),
            unitOfWork = FakeUnitOfWork(),
        )

    private fun tagsRepository() =
        TagsRepositoryImpl(
            tagDao = db.tagDao(),
            clock = Clock.System,
            currentUser = currentUser,
            syncRepository = FakeSyncRepository(),
            unitOfWork = FakeUnitOfWork(),
        )

    private fun agendaViewsRepository() =
        SavedAgendaViewsRepositoryImpl(
            agendaViewDao = db.agendaViewDao(),
            currentUser = currentUser,
            unitOfWork = RoomUnitOfWork(db),
            clock = Clock.System,
        )

    private fun savedSearchRepository() =
        SavedSearchRepositoryImpl(
            savedSearchDao = db.savedSearchDao(),
            currentUser = currentUser,
        )

    private fun taskRepository() =
        TaskRepositoryImpl(
            taskDao = db.taskDao(),
            textIndex = db.textIndex(currentUser),
            clock = Clock.System,
            currentUser = currentUser,
            syncRepository = FakeSyncRepository(),
            dependencyValidator = DependencyValidatorImpl(db.taskDao(), currentUser),
            unitOfWork = FakeUnitOfWork(),
        )

    // ─── The entities ──────────────────────────────────────────────────────────

    private val now = Instant.fromEpochMilliseconds(0)

    private fun note(userId: UserId) =
        Note(
            id = NoteId.fromString("note-1"),
            userId = userId,
            title = "Note",
            createdAt = now,
            updatedAt = now,
        )

    private fun project(userId: UserId) =
        Project(
            id = ProjectId.fromString("project-1"),
            name = "Project",
            color = 0,
            createdAt = now,
            updatedAt = now,
            userId = userId,
        )

    private fun tag(userId: UserId) =
        DomainTag(
            id = TagId.fromString("tag-1"),
            name = "Tag",
            color = 0,
            createdAt = now,
            updatedAt = now,
            userId = userId,
        )

    private fun view(userId: UserId) =
        SavedAgendaView(
            id = SavedAgendaViewId.fromString("view-1"),
            userId = userId,
            name = "View",
            sectionsJson = "[]",
            createdAt = now,
            updatedAt = now,
        )

    private fun search(userId: UserId) =
        SavedSearch(
            id = SavedSearchId.fromString("search-1"),
            userId = userId,
            name = "Search",
            queryString = "q",
            createdAt = now,
            updatedAt = now,
        )

    private fun task(userId: UserId) =
        Task(
            id = TaskId.fromString("task-1"),
            title = "Task",
            createdAt = now,
            updatedAt = now,
            userId = userId,
        )
}
