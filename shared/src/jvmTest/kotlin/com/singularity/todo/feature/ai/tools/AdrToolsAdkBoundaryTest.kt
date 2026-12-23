package com.singularity.todo.feature.ai.tools

import com.singularity.todo.core.adk.UserDataSnapshot
import com.singularity.todo.core.adk.answerFor
import com.singularity.todo.core.adk.carriesResult
import com.singularity.todo.core.adk.runAdkToolCall
import com.singularity.todo.core.platform.HostEnvironmentPort
import com.singularity.todo.feature.ai.McpToolCatalog
import com.singularity.todo.feature.ai.WriteBehavior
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
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
    private val temporaries = mutableListOf<File>()

    private val clock = FakeClock()
    private val user = TestUsers.DEFAULT
    private val currentUser = FakeProfileAwareCurrentUser(user)
    private val proposals = FakeProposalRepository(clock)
    private val tasks = FakeTaskRepository(explicitCurrentUser = currentUser)
    private val notes = FakeNotesRepository(currentUser = currentUser)
    private val projects = FakeProjectsRepository(currentUser = currentUser)
    private val tags = FakeTagsRepository(currentUser = currentUser)

    /** The host the ADR storage is pointed at. */
    private class FakeHost(private val workingDir: String, private val homeDir: String) : HostEnvironmentPort {
        override fun workingDirectory(): String = workingDir

        override fun homeDirectory(): String = homeDir

        override fun applicationDataDirectory(): String = homeDir + "/.singularity-todo"
    }

    /** A storage over a checkout of its own, so the test writes nothing into the repository. */
    private fun storage(): AdrStorage {
        val working = createTempDirectory("adr-adk-boundary").toFile().also { temporaries += it }
        working.resolve("docs/decisions").mkdirs()
        return AdrStorage(
            host = FakeHost(working.absolutePath, working.absolutePath),
            clock = clock,
            timeZone = TEST_TZ,
        )
    }

    private fun cleanUp() {
        temporaries.forEach { it.deleteRecursively() }
        temporaries.clear()
    }

    @Test
    fun `write_adr writes a decision and nothing of the user's data`() =
        runTest {
            val storage = storage()
            try {
                val before = snapshot()

                val run =
                    runAdkToolCall(
                        tool =
                            WriteAdrTool(storage),
                        args =
                            mapOf(
                                "slug" to SLUG,
                                "title" to "Example decision",
                                "tags" to emptyList<String>(),
                                "body" to "The body of the decision.",
                            ),
                    )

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
                assertEquals(before, snapshot(), "write_adr changed the user's data")
                assertTrue(
                    proposals.watchWaitingProposals().first().isEmpty(),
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
                cleanUp()
            }
        }

    @Test
    fun `update_adr changes the status of a decision and nothing of the user's data`() =
        runTest {
            val storage = storage()
            try {
                storage.writeAdr(
                    slug = SLUG,
                    title = "Example decision",
                    tags = emptyList(),
                    body = "The body of the decision.",
                )
                val file = File(storage.filePath(SLUG))
                val before = snapshot()
                val bodyBefore = bodyOf(file.readText())

                val run =
                    runAdkToolCall(
                        tool = UpdateAdrTool(storage),
                        args = mapOf("slug" to SLUG, "status" to "accepted"),
                    )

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
                assertEquals(before, snapshot(), "update_adr changed the user's data")
                assertTrue(
                    proposals.watchWaitingProposals().first().isEmpty(),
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
                cleanUp()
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

    /**
     * The state of the user's own data.
     *
     * Every row the user owns, every field of it — not only the names, which a
     * change of anything else would leave alone.
     */
    private suspend fun snapshot(): UserDataSnapshot =
        UserDataSnapshot.of(
            tasks = tasks,
            notes = notes,
            projects = projects,
            tags = tags,
        )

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
