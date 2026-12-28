package com.singularity.todo.feature.ai.tools

import com.singularity.todo.core.adk.AdkBoundaryWorld
import com.singularity.todo.core.adk.Entity
import com.singularity.todo.core.adk.productionToolbox
import com.singularity.todo.core.adk.toJsonElement
import com.singularity.todo.core.platform.HostEnvironmentPort
import com.singularity.todo.feature.ai.McpToolCatalog
import com.singularity.todo.feature.ai.WriteBehavior
import com.singularity.todo.test.fakes.TEST_TZ
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import org.koin.dsl.module
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The two direct-write exceptions.
 *
 * ## The promise under test
 *
 * `write_adr` and `update_adr` write immediately -- they are the only tools that do, and
 * the catalogue says why: they write a *decision*, not the user's data. What this test
 * proves is that the exception is as narrow as the catalogue says it is: they change a
 * decision file and nothing else. Not a task, not a note, not a project, not a tag.
 *
 * ## Where the tools come from
 *
 * The tools are the app's own: they are resolved from the app's own Koin graph, with only
 * the storage they write to and the repositories they would touch replaced. So the tools
 * that write here are the very instances the app hands to the agent -- and the repositories
 * they would write to are the fakes the rows are read from, which is what makes "they wrote
 * nothing of the user's data" a statement about the wired tool and not about a stand-in.
 *
 * ## Why the tools are called directly
 *
 * The exception is a property of the tools, not of the path the model takes to them: a tool
 * that writes a decision file writes it the same way whether a runner is around it or not.
 * The path is proved once, in the runner-level smoke test.
 */
@Tag("slow")
@Tag("slow:data")
class AdrDirectWriteToolsTest {
    /**
     * The world one scenario acts on.
     *
     * A world per scenario: the rows and the proposals of one scenario are not the rows
     * and the proposals of another, and a test that shares them measures the other test as
     * well.
     */
    private class World {
        val boundary = AdkBoundaryWorld()

        /** The temporary directory the decisions are written to. */
        val temporary: File = createTempDirectory("adr-direct-write").toFile()

        /** A storage over a checkout of its own, so the test writes nothing into the repository. */
        fun storage(): AdrStorage {
            temporary.resolve("docs/decisions").mkdirs()
            return AdrStorage(
                host = FakeHost(temporary.absolutePath, temporary.absolutePath),
                clock = boundary.clock,
                timeZone = TEST_TZ,
            )
        }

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

    @Test
    fun `write_adr writes a decision and nothing of the user's data`() =
        runTest {
            val world = World()
            try {
                val storage = world.storage()
                val before = userRows(world)

                withToolbox(world, storage) { toolbox ->
                    val answer =
                        toolbox.tool("write_adr").execute(
                            mapOf(
                                "slug" to SLUG,
                                "title" to "Example decision",
                                "tags" to emptyList<String>(),
                                "body" to "The body of the decision.",
                            ).toJsonElement(),
                        )
                    assertTrue(answer.contains(SLUG), "write_adr did not answer with the decision it wrote: $answer")
                }

                assertEquals(before, userRows(world), "write_adr changed the user's data")
                assertTrue(
                    world.boundary.proposals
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
                val before = userRows(world)
                val bodyBefore = bodyOf(file.readText())

                withToolbox(world, storage) { toolbox ->
                    val answer =
                        toolbox.tool("update_adr").execute(
                            mapOf("slug" to SLUG, "status" to "accepted").toJsonElement(),
                        )
                    assertTrue(
                        answer.contains("accepted"),
                        "update_adr did not answer with the status it wrote: $answer",
                    )
                }

                assertEquals(before, userRows(world), "update_adr changed the user's data")
                assertTrue(
                    world.boundary.proposals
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
        block: suspend (com.singularity.todo.core.adk.ProductionToolbox) -> T,
    ): T =
        productionToolbox(
            world.boundary.overrides(),
            module { single<AdrStorage> { storage } },
        ).use { toolbox -> block(toolbox) }

    /**
     * The rows of the user's own data, one entity at a time.
     *
     * The ADR tools touch no entity of their own -- they write a decision file -- so every
     * entity is looked at: the promise is that they write nothing the user owns.
     */
    private suspend fun userRows(world: World): List<Map<String, Any>> = Entity.entries.map { world.boundary.rows(it) }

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
