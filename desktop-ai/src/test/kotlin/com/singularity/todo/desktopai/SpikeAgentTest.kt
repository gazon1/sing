package com.singularity.todo.desktopai

import kotlinx.serialization.json.Json
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.ai.agent.InteractionRequiredException
import org.springframework.ai.agent.test.ScriptedChatModel
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.ToolResponseMessage
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The workflow the spike exists to measure: a model that may read, and a model that
 * may only write after a human said yes.
 *
 * Every test runs on Spring's own scripted model, so the suite needs no key, no
 * network and no provider.
 */
@Tag("fast")
class SpikeAgentTest {
    private val spikeScope = SpikeScope()
    private val scope = spikeScope.scope
    private val proposals = FakeProposalRepository()

    @AfterEach
    fun tearDown() {
        spikeScope.close()
    }

    private fun agent(model: ScriptedChatModel) =
        SpikeAgent(model, SpringToolBridge(SpikeEnvironment.tools(scope, proposals))).agent

    /**
     * A model that asks for a read and a write in the same turn.
     *
     * The two calls are in one message on purpose: a plan is what the model asks for
     * in one turn, and a plan that mixes a read and a write is the case that used to
     * lose the read.
     */
    private fun mixedModel(finalAnswer: String): ScriptedChatModel =
        ScriptedChatModel()
            .reply(
                AssistantMessage
                    .builder()
                    .toolCalls(
                        listOf(
                            AssistantMessage.ToolCall("read-1", "function", "list_adrs", "{}"),
                            AssistantMessage.ToolCall("write-1", "function", "create_tag", """{"name":"spike"}"""),
                        ),
                    ).build(),
            )
            .reply(finalAnswer)

    /** The tools that ran, as the model saw them. */
    private fun toolsThatRan(model: ScriptedChatModel): List<String> =
        model
            .lastPrompt()
            .instructions
            .filterIsInstance<ToolResponseMessage>()
            .flatMap { it.responses }
            .map { it.name() }

    @Test
    fun `a read-only question is answered after the tool ran`() {
        val model =
            ScriptedChatModel()
                .replyWithToolCall("list_adrs", "{}")
                .reply("The decisions are listed.")

        val answer = agent(model).result("Which decisions exist?").output()

        assertEquals("The decisions are listed.", answer)
    }

    @Test
    fun `a write asks a human before it writes`() {
        val model =
            ScriptedChatModel()
                .replyWithToolCall("create_tag", """{"name":"spike"}""")
                .reply("The proposal is ready.")

        val failure =
            assertFailsWith<InteractionRequiredException> {
                agent(model).result("Create a tag named spike")
            }

        assertTrue(failure.payload.toString().contains("create_tag"), "the question has to name the write")
        assertTrue(proposals.saved.isEmpty(), "nothing may be written before the human answers")
    }

    @Test
    fun `an approved write reaches the tool`() {
        val model =
            ScriptedChatModel()
                .replyWithToolCall("create_tag", """{"name":"spike"}""")
                .reply("The proposal is ready.")
        val spike = agent(model)

        val failure =
            assertFailsWith<InteractionRequiredException> {
                spike.result("Create a tag named spike")
            }
        val decision = ApprovalDesk.decide(failure.payload.toString(), approved = true)

        val answer = spike.resumeResult(failure.runId, decision).output()

        assertEquals("The proposal is ready.", answer)
        assertEquals(1, proposals.saved.size, "the approved write has to reach the tool")
    }

    @Test
    fun `a declined write writes nothing`() {
        val model =
            ScriptedChatModel()
                .replyWithToolCall("create_tag", """{"name":"spike"}""")
                .reply("The proposal is ready.")
        val spike = agent(model)

        val failure =
            assertFailsWith<InteractionRequiredException> {
                spike.result("Create a tag named spike")
            }
        val decision = ApprovalDesk.decide(failure.payload.toString(), approved = false)

        val answer = spike.resumeResult(failure.runId, decision).output()

        assertTrue(answer.contains("declined"), "the answer has to say that nothing was written")
        assertTrue(proposals.saved.isEmpty(), "a declined write must not reach the tool")
    }

    @Test
    fun `the human is asked about the write and not about the read`() {
        val model = mixedModel("Both are done.")

        val failure =
            assertFailsWith<InteractionRequiredException> {
                agent(model).result("List the decisions and create a tag named spike")
            }

        val request = Json.decodeFromString(ApprovalRequest.serializer(), failure.payload.toString())

        assertEquals(
            listOf("create_tag"),
            request.calls.map { it.name },
            "the question may only ask about the write",
        )
        assertEquals(
            listOf("list_adrs", "create_tag"),
            request.plannedCalls.map { it.name },
            "the plan has to survive the interruption whole",
        )
    }

    @Test
    fun `an approved write keeps the read-only call of the same plan`() {
        val model = mixedModel("The decisions are listed and the proposal is ready.")
        val spike = agent(model)

        val failure =
            assertFailsWith<InteractionRequiredException> {
                spike.result("List the decisions and create a tag named spike")
            }
        val decision = ApprovalDesk.decide(failure.payload.toString(), approved = true)

        val answer = spike.resumeResult(failure.runId, decision).output()

        assertEquals(
            listOf("list_adrs", "create_tag"),
            toolsThatRan(model),
            "the read of the plan may not be lost at the approval",
        )
        assertEquals(1, proposals.saved.size, "the approved write has to reach the tool")
        assertEquals("The decisions are listed and the proposal is ready.", answer)
    }

    @Test
    fun `a declined write does not stop the read-only call of the same plan`() {
        val model = mixedModel("The decisions are listed.")
        val spike = agent(model)

        val failure =
            assertFailsWith<InteractionRequiredException> {
                spike.result("List the decisions and create a tag named spike")
            }
        val decision = ApprovalDesk.decide(failure.payload.toString(), approved = false)

        val answer = spike.resumeResult(failure.runId, decision).output()

        assertEquals(
            listOf("list_adrs"),
            toolsThatRan(model),
            "the read of the plan still has to run when the write is declined",
        )
        assertTrue(proposals.saved.isEmpty(), "a declined write must not reach the tool")
        assertTrue(answer.contains("declined"), "the answer has to say that the write was declined")
    }

    @Test
    fun `a failing model fails the run and writes nothing`() {
        val model = ScriptedChatModel().failure("the model is down")

        val failure =
            assertFailsWith<Exception> {
                agent(model).result("Create a tag named spike")
            }

        assertTrue(
            failure.message.orEmpty().contains("the model is down") ||
                failure.cause
                    ?.message
                    .orEmpty()
                    .contains("the model is down"),
            "the failure has to say what went wrong",
        )
        assertTrue(proposals.saved.isEmpty())
    }

    @Test
    fun `cancelling a run reaches the tool it is stuck in`() {
        proposals.blockOnSave = true
        val model = ScriptedChatModel().replyWithToolCall("create_tag", """{"name":"spike"}""")
        val spike = agent(model)

        val failure =
            assertFailsWith<InteractionRequiredException> {
                spike.result("Create a tag named spike")
            }
        val decision = ApprovalDesk.decide(failure.payload.toString(), approved = true)
        val run = spike.resumeRun(failure.runId, decision)

        assertTrue(
            proposals.awaitSaveStarted(),
            "the run has to be inside the tool before it can be cancelled",
        )
        run.cancel()

        assertTrue(
            proposals.awaitInterrupted(),
            "the cancellation has to reach the tool",
        )
        assertTrue(proposals.saved.isEmpty())
    }

    @Test
    fun `closing a run stops it`() {
        proposals.blockOnSave = true
        val model = ScriptedChatModel().replyWithToolCall("create_tag", """{"name":"spike"}""")
        val spike = agent(model)

        val failure =
            assertFailsWith<InteractionRequiredException> {
                spike.result("Create a tag named spike")
            }
        val decision = ApprovalDesk.decide(failure.payload.toString(), approved = true)
        val run = spike.resumeRun(failure.runId, decision)

        assertTrue(
            proposals.awaitSaveStarted(),
            "the run has to be inside the tool before it can be closed",
        )
        run.close()

        assertTrue(
            proposals.awaitInterrupted(),
            "closing the run has to stop the tool",
        )
        assertTrue(proposals.saved.isEmpty())
    }
}
