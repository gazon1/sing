package com.singularity.todo.feature.ai.tools

import com.singularity.todo.core.adk.ProductionToolbox
import com.singularity.todo.core.adk.UserDataSnapshot
import com.singularity.todo.core.adk.answerFor
import com.singularity.todo.core.adk.carriesResult
import com.singularity.todo.core.adk.productionToolbox
import com.singularity.todo.core.adk.runAdkToolCall
import com.singularity.todo.core.llm.ModelResolver
import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.core.llm.contract.ModelId
import com.singularity.todo.core.platform.HostEnvironmentPort
import com.singularity.todo.feature.ai.McpToolCatalog
import com.singularity.todo.feature.ai.WriteBehavior
import com.singularity.todo.feature.notes.domain.port.NotesRepository
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.proposals.domain.port.ProposalRepository
import com.singularity.todo.feature.tags.TagsRepository
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeNotesRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeProjectsRepository
import com.singularity.todo.test.fakes.FakeProposalRepository
import com.singularity.todo.test.fakes.FakeTagsRepository
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.TEST_TZ
import com.singularity.todo.test.fakes.TestUsers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import org.koin.core.module.Module
import org.koin.dsl.module
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * The two direct-write exceptions, driven through the in-app agent.
 *
 * ## The promise under test
 *
 * `write_adr` and `update_adr` write immediately -- they are the only tools that do, and
 * the catalogue says why: they write a *decision*, not the user's data. What this test
 * proves is that the exception is as narrow as the catalogue says it is: driven through
 * the agent, they change a decision file and nothing else. Not a task, not a note, not a
 * project, not a tag.
 *
 * ## Where the tools come from
 *
 * The tools are the app's own: they are resolved from the app's own Koin graph, with only
 * the storage they write to and the repositories they would touch replaced. So the tools
 * that write here are the very instances the app hands to the agent -- and the repositories
 * they would write to are the fakes the snapshot reads, which is what makes "they wrote
 * nothing of the user's data" a statement about the wired tool and not about a stand-in.
 *
 * ## Why this is a separate file
 *
 * The other half of this boundary -- every proposal-gated tool, driven through the agent --
 * is in `core/adk`, and it runs on the JVM *and* on the Android host. This half writes
 * real files, so it stays on the JVM: the ADR storage resolves its directory from the
 * host environment, and the JVM is the platform whose decisions directory the tools are
 * pointed at.
 */
@Tag("slow")
@Tag("slow:data")
class AdrToolsAdkBoundaryTest {
    /**
     * The world one scenario acts on.
     *
     * A world per scenario: the rows and the proposals of one scenario are not the
     * rows and the proposals of another, and a test that shares them measures the
     * other test as well.
     */
    private class World {
        val clock = FakeClock()
        val user = TestUsers.DEFAULT
        val currentUser = FakeProfileAwareCurrentUser(user)
        val proposals = FakeProposalRepository(clock)
        val tasks = FakeTaskRepository(explicitCurrentUser = currentUser)
        val notes = FakeNotesRepository(currentUser = currentUser)
        val projects = FakeProjectsRepository(currentUser = currentUser)
        val tags = FakeTagsRepository(currentUser = currentUser)

        /** The temporary directory the decisions are written to. */
        val temporary: File = createTempDirectory("adr-adk-boundary").toFile()

        /** A storage over a checkout of its own, so the test writes nothing into the repository. */
        fun storage(): AdrStorage {
            temporary.resolve("docs/decisions").mkdirs()
            return AdrStorage(
                host = FakeHost(temporary.absolutePath, temporary.absolutePath),
                clock = clock,
                timeZone = TEST_TZ,
            )
        }

        /** The state of the user's own data. */
        suspend fun snapshot(): UserDataSnapshot =
            UserDataSnapshot.of(
                tasks = tasks,
                notes = notes,
                projects = projects,
                tags = tags,
            )

        /** Removes what the test wrote. */
        fun cleanUp() {
            temporary.deleteRecursively()
        }
    }

    /** The host the ADR storage is pointed at. */
    private class FakeHost(private val workingDir: String, private val homeDir: String) : HostEnvironmentPort {
        override fun workingDirectory(): String = workingDir

        override fun homeDirectory(): String = homeDir

        override fun applicationDataDirectory(): String = homeDir + "/.singularity-todo"
    }

    /**
     * The app's own graph, with the storage the tools write to and the repositories they
     * would touch replaced.
     *
     * The tools are the app's own; only what they write to is replaced. Everything else --
     * the tool list, the tool factories -- is production, so the tool under test is the
     * instance the app hands to the agent.
     */
    private fun overrides(
        world: World,
        storage: AdrStorage,
    ): Module =
        module {
            single<AdrStorage> { storage }
            single<ProposalRepository> { world.proposals }
            single<TaskRepository> { world.tasks }
            single<NotesRepository> { world.notes }
            single<ProjectsRepository> { world.projects }
            single<TagsRepository> { world.tags }
            single<ProfileAwareCurrentUser> { world.currentUser }
            single<Clock> { world.clock }
            single<CompletionPort> {
                object : CompletionPort {
                    override suspend fun complete(
                        messages: List<ChatMessage>,
                        model: ModelId,
                    ): ChatMessage.Assistant = ChatMessage.Assistant(text = "{}")
                }
            }
            single<ModelResolver> {
                object : ModelResolver {
                    override suspend fun resolve(): ModelId = ModelId(provider = "scripted", model = "scripted")
                }
            }
        }

    @Test
    fun `write_adr writes a decision and nothing of the user's data`() =
        runTest {
            val world = World()
            try {
                val storage = world.storage()
                val before = world.snapshot()

                val run =
                    withToolbox(world, storage) { toolbox ->
                        runAdkToolCall(
                            tool = toolbox.tool("write_adr"),
                            args =
                                mapOf(
                                    "slug" to SLUG,
                                    "title" to "Example decision",
                                    "tags" to emptyList<String>(),
                                    "body" to "The body of the decision.",
                                ),
                        )
                    }

                assertNull(run.failure, "the run of write_adr failed: ${run.failure?.message}")
                val answer =
                    assertNotNull(
                        run.events.answerFor("write_adr"),
                        "the agent's call to write_adr was not answered",
                    )
                assertTrue(
                    answer.carriesResult(),
                    "write_adr did not answer with its result: ${answer.response}",
                )
                assertEquals(before, world.snapshot(), "write_adr changed the user's data")
                assertTrue(
                    world.proposals
                        .watchWaitingProposals()
                        .first()
                        .isEmpty(),
                    "write_adr proposed a change; it is a direct write and does not propose",
                )
                val file = File(storage.filePath(SLUG))
                assertTrue(file.exists(), "the decision was not written: $file")
                val text = file.readText()
                assertTrue(
                    text.contains("title: \"Example decision\""),
                    "the decision file does not carry the title:\n$text",
                )
                assertTrue(
                    text.contains("status: open"),
                    "the decision was not born open:\n$text",
                )
                assertTrue(
                    text.contains("The body of the decision."),
                    "the decision file does not carry the body:\n$text",
                )
                assertEquals(
                    listOf("$SLUG.md"),
                    decisionFiles(storage),
                    "write_adr wrote something besides the decision",
                )
            } finally {
                world.cleanUp()
            }
        }

    @Test
    fun `update_adr changes the status of a decision and nothing of the user's data`() =
        runTest {
            val world = World()
            try {
                val storage = world.storage()
                storage.writeAdr(
                    slug = SLUG,
                    title = "Example decision",
                    tags = emptyList(),
                    body = "The body of the decision.",
                )
                val file = File(storage.filePath(SLUG))
                val before = world.snapshot()
                val bodyBefore = bodyOf(file.readText())

                val run =
                    withToolbox(world, storage) { toolbox ->
                        runAdkToolCall(
                            tool = toolbox.tool("update_adr"),
                            args = mapOf("slug" to SLUG, "status" to "accepted"),
                        )
                    }

                assertNull(run.failure, "the run of update_adr failed: ${run.failure?.message}")
                val answer =
                    assertNotNull(
                        run.events.answerFor("update_adr"),
                        "the agent's call to update_adr was not answered",
                    )
                assertTrue(
                    answer.carriesResult(),
                    "update_adr did not answer with its result: ${answer.response}",
                )
                assertEquals(before, world.snapshot(), "update_adr changed the user's data")
                assertTrue(
                    world.proposals
                        .watchWaitingProposals()
                        .first()
                        .isEmpty(),
                    "update_adr proposed a change; it is a direct write and does not propose",
                )
                val text = file.readText()
                assertTrue(text.contains("status: accepted"), "the status was not changed: $text")
                assertEquals(
                    bodyBefore,
                    bodyOf(text),
                    "the body of the decision was changed; a status change never touches it",
                )
                assertEquals(
                    listOf("$SLUG.md"),
                    decisionFiles(storage),
                    "update_adr wrote a decision of its own",
                )
            } finally {
                world.cleanUp()
            }
        }

    @Test
    fun `the exceptions are the only tools that write without a proposal`() {
        val exceptions =
            McpToolCatalog.catalog
                .filter { it.writeBehavior == WriteBehavior.DIRECT_WRITE_EXCEPTION }
                .map { it.name }
                .toSet()

        assertEquals(
            setOf("write_adr", "update_adr"),
            exceptions,
            "the set of tools that write without proposing changed. A new exception has to be " +
                "argued for here, not slipped in.",
        )
        assertFalse(
            exceptions.any {
                it.contains(
                    "task",
                ) || it.contains("note") || it.contains("project") || it.contains("tag")
            },
            "an exception touches the user's own data",
        )
    }

    /** The app's own toolbox, pointed at this storage, closed when the test is over. */
    private suspend fun <T> withToolbox(
        world: World,
        storage: AdrStorage,
        block: suspend (ProductionToolbox) -> T,
    ): T = productionToolbox(overrides(world, storage)).use { toolbox -> block(toolbox) }

    /** The decisions the storage wrote, without the backups it keeps beside them. */
    private fun decisionFiles(storage: AdrStorage): List<String> =
        File(storage.decisionsDir())
            .listFiles()
            .orEmpty()
            .map { it.name }
            .filter { !it.contains(".bak.") }
            .sorted()

    /** The body of an ADR: everything after the frontmatter, as it was written. */
    private fun bodyOf(text: String): String {
        val lines = text.lines()
        val fences = lines.withIndex().filter { it.value.trim() == "---" }.map { it.index }
        require(fences.size >= 2) { "the ADR has no frontmatter: $text" }
        return lines.subList(fences[1] + 1, lines.size).joinToString("\n")
    }

    private companion object {
        /** The slug both tools act on. */
        const val SLUG = "2026-01-01-example-decision"
    }
}
