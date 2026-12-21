package com.singularity.todo.bootstrap

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.sync.SeedContributor
import com.singularity.todo.core.sync.SyncableEntity
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tags.domain.model.TagGroup
import com.singularity.todo.feature.tags.domain.model.TagGroupId
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeNotesRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeProjectsRepository
import com.singularity.todo.test.fakes.FakeTagGroupRepository
import com.singularity.todo.test.fakes.FakeTagsRepository
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.testNote
import com.singularity.todo.test.fakes.testProject
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Instant
import com.singularity.todo.feature.tags.Tag as TagModel

/**
 * The application's seed composition: which features contribute, in which order,
 * and which of them a profile is incomplete without.
 *
 * ## What is asserted here and why it is not asserted in the planner
 *
 * The order and the set are the product's decision, so they are asserted where the
 * decision is written down. The mechanics that consume them — queue everything,
 * mark the scope only after everything is queued — are asserted in
 * SeedPlannerTest, which knows nothing about features at all.
 */
@Tag("fast")
class AppSeedCompositionTest {
    @Test
    fun `the composition seeds the declared types, in the declared order`() {
        val composition = composition()

        assertEquals(
            listOf(
                DocType.Task,
                DocType.Note,
                DocType.Project,
                DocType.Tag,
                DocType.TagGroup,
            ),
            composition.contributors.map { it.docType },
            "the seed order is the order the receiving device applies the documents in, so it " +
                "must stay the historical one",
        )
        assertEquals(
            AppSeedComposition.SEEDED_TYPES,
            composition.contributors.map { it.docType },
            "the contributors and the declared types are one answer, not two",
        )
    }

    @Test
    fun `every seeded type is mandatory today`() {
        assertEquals(
            AppSeedComposition.SEEDED_TYPES.toSet(),
            AppSeedComposition.MANDATORY_TYPES,
            "a contributor that stops being mandatory is a product decision; until then a " +
                "profile missing one of them is an incomplete profile",
        )
    }

    @Test
    fun `a missing mandatory contributor fails visibly`() {
        val failure =
            assertFailsWith<IllegalStateException> {
                AppSeedComposition(listOf(contributor(DocType.Task)))
            }

        assertTrue(
            failure.message.orEmpty().contains(DocType.Note.name),
            "the failure must name what is missing: ${failure.message}",
        )
    }

    @Test
    fun `two contributors for the same document type fail visibly`() {
        val failure =
            assertFailsWith<IllegalStateException> {
                AppSeedComposition(
                    listOf(contributor(DocType.Task), contributor(DocType.Task)) +
                        AppSeedComposition.SEEDED_TYPES
                            .drop(1)
                            .map { contributor(it) },
                )
            }

        assertTrue(
            failure.message.orEmpty().contains(DocType.Task.name),
            "the failure must name the type that is claimed twice: ${failure.message}",
        )
    }

    @Test
    fun `a document type the application does not declare fails visibly`() {
        val failure =
            assertFailsWith<IllegalStateException> {
                AppSeedComposition(
                    AppSeedComposition.SEEDED_TYPES.map { contributor(it) } +
                        contributor(DocType.TimeEntry),
                )
            }

        assertTrue(
            failure.message.orEmpty().contains(DocType.TimeEntry.name),
            "the failure must name the type that is not declared: ${failure.message}",
        )
    }

    @Test
    fun `contributors outside the declared order fail visibly`() {
        val failure =
            assertFailsWith<IllegalStateException> {
                AppSeedComposition(
                    AppSeedComposition.SEEDED_TYPES.reversed().map { contributor(it) },
                )
            }

        assertTrue(
            failure.message.orEmpty().contains("order"),
            "the failure must say the order is wrong: ${failure.message}",
        )
    }

    @Test
    fun `every contributor reads the active profile's documents only`() =
        runTest {
            // The seed uploads the documents of the profile that is signed in, and
            // only those. A contributor that reached past its repository would break
            // that: the second profile's documents would travel under the first
            // profile's account, and the first profile would receive rows that are
            // not its own. The isolation is the repository's, and the composition
            // inherits it — but only for the contributors that read through the
            // repository, so all five are checked here rather than the one that
            // happened to be written first.
            val currentUser = FakeProfileAwareCurrentUser(initialUserId = UserId("owner-a"))
            val tasks = FakeTaskRepository(explicitCurrentUser = currentUser)
            val notes = FakeNotesRepository(currentUser)
            val projects = FakeProjectsRepository(currentUser)
            val tags = FakeTagsRepository(currentUser)
            val tagGroups = FakeTagGroupRepository(currentUser)

            tasks.seed(task("t-a", UserId("owner-a")), task("t-b", UserId("owner-b")))
            notes.seed(testNote(id = NoteId.fromString("n-a"), userId = UserId("owner-a")))
            notes.seed(testNote(id = NoteId.fromString("n-b"), userId = UserId("owner-b")))
            projects.seed(
                testProject(id = ProjectId.fromString("p-a"), userId = UserId("owner-a")),
                testProject(id = ProjectId.fromString("p-b"), userId = UserId("owner-b")),
            )
            tags.seed(
                tag("g-a", UserId("owner-a")),
                tag("g-b", UserId("owner-b")),
            )
            tagGroups.seed(
                tagGroup("gg-a", UserId("owner-a")),
                tagGroup("gg-b", UserId("owner-b")),
            )

            val composition =
                AppSeedComposition.of(
                    taskRepo = tasks,
                    noteRepo = notes,
                    projectRepo = projects,
                    tagRepo = tags,
                    tagGroupRepo = tagGroups,
                )

            val own =
                mapOf(
                    DocType.Task.key to "t-a",
                    DocType.Note.key to "n-a",
                    DocType.Project.key to "p-a",
                    DocType.Tag.key to "g-a",
                    DocType.TagGroup.key to "gg-a",
                )
            composition.contributors.forEach { contributor ->
                assertEquals(
                    listOf(own[contributor.docType.key]),
                    contributor.collect().map { it.syncId },
                    "the ${contributor.docType.key} contributor must read the active " +
                        "profile's documents and no others",
                )
            }
        }

    // ── Infrastructure ──────────────────────────────────────────────────────

    private fun composition(taskRepo: FakeTaskRepository = FakeTaskRepository()): AppSeedComposition =
        AppSeedComposition.of(
            taskRepo = taskRepo,
            noteRepo = FakeNotesRepository(),
            projectRepo = FakeProjectsRepository(),
            tagRepo = FakeTagsRepository(),
            tagGroupRepo = FakeTagGroupRepository(),
        )

    private fun task(
        id: String,
        userId: UserId,
    ) = Task(
        id = TaskId.fromString(id),
        title = "task $id",
        userId = userId,
        createdAt = Instant.fromEpochMilliseconds(0),
        updatedAt = Instant.fromEpochMilliseconds(0),
    )

    private fun tag(
        id: String,
        userId: UserId,
    ) = TagModel(
        id = TagId.fromString(id),
        name = "tag $id",
        color = 0xFF3F51B5.toInt(),
        createdAt = Instant.fromEpochMilliseconds(0),
        updatedAt = Instant.fromEpochMilliseconds(0),
        userId = userId,
    )

    private fun tagGroup(
        id: String,
        userId: UserId,
    ) = TagGroup(
        id = TagGroupId.fromString(id),
        name = "group $id",
        color = 0xFF3F51B5.toInt(),
        createdAt = Instant.fromEpochMilliseconds(0),
        updatedAt = Instant.fromEpochMilliseconds(0),
        userId = userId,
    )

    private fun contributor(docType: DocType): SeedContributor =
        object : SeedContributor {
            override val docType: DocType = docType

            override suspend fun collect(): List<SyncableEntity> = emptyList()
        }
}
