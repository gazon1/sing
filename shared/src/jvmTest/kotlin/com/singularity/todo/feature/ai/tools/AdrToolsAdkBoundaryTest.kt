package com.singularity.todo.feature.ai.tools

import com.singularity.todo.core.adk.answerFor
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
            val before = snapshot()

            val run =
                runAdkToolCall(
                    tool =
                        WriteAdrTool(storage),
                    args =
                        mapOf(
                            "slug" to "2026-01-01-example-decision",
                            "title" to "Example decision",
                            "tags" to emptyList<String>(),
                            "body" to "The body of the decision.",
                        ),
                )

            assertEquals(before, snapshot(), "write_adr changed the user's data")
            assertNotNull(run.events.answerFor("write_adr"), "the agent's call to write_adr was not answered")
            assertTrue(
                proposals.watchWaitingProposals().first().isEmpty(),
                "write_adr proposed a change; it is a direct write and does not propose",
            )
            val file = storage.filePath("2026-01-01-example-decision")
            assertTrue(File(file).exists(), "the decision was not written: $file")
            assertTrue(
                File(file).readText().contains("The body of the decision."),
                "the decision file does not carry the body",
            )
            cleanUp()
        }

    @Test
    fun `update_adr changes the status of a decision and nothing of the user's data`() =
        runTest {
            val storage = storage()
            storage.writeAdr(
                slug = "2026-01-01-example-decision",
                title = "Example decision",
                tags = emptyList(),
                body = "The body of the decision.",
            )
            val before = snapshot()

            runAdkToolCall(
                tool = UpdateAdrTool(storage),
                args = mapOf("slug" to "2026-01-01-example-decision", "status" to "accepted"),
            )

            assertEquals(before, snapshot(), "update_adr changed the user's data")
            assertTrue(
                proposals.watchWaitingProposals().first().isEmpty(),
                "update_adr proposed a change; it is a direct write and does not propose",
            )
            val file = storage.filePath("2026-01-01-example-decision")
            val text = File(file).readText()
            assertTrue(text.contains("status: accepted"), "the status was not changed: $text")
            assertTrue(
                text.contains("The body of the decision."),
                "the body of the decision was changed; a status change never touches it",
            )
            cleanUp()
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

    /** The state of the user's own data. */
    private suspend fun snapshot(): List<List<String>> =
        listOf(
            tasks.tasks.value.values
                .map { it.title }
                .sorted(),
            notes.notes.values
                .map { it.title }
                .sorted(),
            projects
                .observeAll()
                .first()
                .map { it.name }
                .sorted(),
            tags
                .observeAll()
                .first()
                .map { it.name }
                .sorted(),
        )
}
