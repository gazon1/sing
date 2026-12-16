package com.singularity.todo.desktopai

import kotlinx.serialization.json.Json
import org.springframework.ai.agent.Agent
import org.springframework.ai.agent.AgentEvent
import org.springframework.ai.agent.ModelExecutionContext
import org.springframework.ai.agent.RunEvent.RunCompletedEvent
import org.springframework.ai.agent.RunEvent.RunFailedEvent
import org.springframework.ai.agent.RunEvent.RunInterruptedEvent
import org.springframework.ai.agent.checkpoint.CheckpointFeature
import org.springframework.ai.agent.checkpoint.CheckpointStore
import org.springframework.ai.agent.checkpoint.InMemoryCheckpointStore
import org.springframework.ai.agent.graph.modelGraphAgent
import org.springframework.ai.agent.model.ModelEvent.ModelFrameEvent
import org.springframework.ai.agent.tools.ToolEvent.ToolCallFailedEvent
import org.springframework.ai.agent.tools.ToolEvent.ToolCallStartedEvent
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.frame.ChatModelFrame.TextComplete
import org.springframework.ai.chat.model.frame.ChatModelFrame.TextDelta

/**
 * The spike's workflow: ask the model, read what it wants to do, ask a human when it
 * wants to write, and only then write.
 *
 * ## The shape
 *
 * ```
 *   start → plan ──(read-only calls)──→ execute → end
 *              └──(a write)──────────→ approve → execute → end
 * ```
 *
 * The branch is the spike's whole point: it is decided by the *application's* rule
 * ([SpringToolBridge.needsPermit], which reads the application's catalogue), not by
 * the model and not by a heuristic about the tool's name. The same catalogue that
 * tells the MCP server what a tool does tells this graph what needs a human.
 *
 * ## Why the values are strings
 *
 * Every value that crosses a node boundary is a small serializable object rendered as
 * JSON text. The run may be interrupted and resumed later, possibly by another
 * process, and a checkpoint has to survive that — so the values in flight are values
 * the checkpoint store can write, not framework objects it happens to know today.
 */
class SpikeAgent(
    chatModel: ChatModel,
    private val bridge: SpringToolBridge,
    checkpointStore: CheckpointStore = InMemoryCheckpointStore(),
) {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = false
        }

    /** The agent the spike runs. */
    val agent: Agent<String, String> =
        modelGraphAgent(chatModel) {
            name("spike-agent")
            instructions(
                "You are a careful assistant. Use the canonical tools of this app; " +
                    "never invent a tool, and never write without the user's approval.",
            )
            toolCallbacks(bridge.callbacks())
            enable(CheckpointFeature(checkpointStore))

            val plan = node<String, String>("plan") { request, ctx -> planTurn(request, ctx) }
            val approve = interrupt<String, String>("approve") { payload -> approvalPayload(payload) }
            val execute = node<String, String>("execute") { decision, ctx -> executeTurn(decision, ctx) }

            start then plan
            transformingEdge(plan, approve, condition = { needsApproval(it) }) { it }
            transformingEdge(plan, execute, condition = { !needsApproval(it) }) { approveWithoutAsking(it) }
            approve then execute
            execute then end
        }

    private fun planTurn(
        request: String,
        ctx: ModelExecutionContext,
    ): String {
        val reply = ctx.call(UserMessage(request))
        val plan =
            Plan(
                text = reply.text.orEmpty(),
                calls =
                    reply.toolCalls.map { call ->
                        PlannedCall(id = call.id(), name = call.name(), arguments = call.arguments())
                    },
            )
        return json.encodeToString(Plan.serializer(), plan)
    }

    /** Whether the plan asks for something that writes. */
    private fun needsApproval(planJson: String): Boolean =
        decodePlan(planJson).calls.any { bridge.needsPermit(it.name) }

    /**
     * The question the human is asked, with the plan it covers.
     *
     * The question names the writes - that is what the human is asked about. The
     * payload carries the whole plan as well, so a plan that mixes reads and writes
     * keeps both across the interruption.
     */
    private fun approvalPayload(planJson: String): String {
        val plan = decodePlan(planJson)
        val writes = plan.calls.filter { bridge.needsPermit(it.name) }
        return ApprovalDesk.request(writes, plan.calls)
    }

    /** A plan with nothing to approve is a plan that may run as it is. */
    private fun approveWithoutAsking(planJson: String): String {
        val plan = decodePlan(planJson)
        return json.encodeToString(
            ApprovalDecision.serializer(),
            ApprovalDecision(approved = true, calls = plan.calls),
        )
    }

    private fun executeTurn(
        decisionJson: String,
        ctx: ModelExecutionContext,
    ): String {
        val decision = json.decodeFromString(ApprovalDecision.serializer(), decisionJson)

        // The plan and the plan's writes are two lists, and the split is the
        // application's own rule - the catalogue - not a heuristic about a tool's
        // name, and not a second registry of permissions.
        val writes = decision.calls.filter { bridge.needsPermit(it.name) }
        val reads = decision.calls.filterNot { bridge.needsPermit(it.name) }

        // A declined write does not cancel the reads. The human was asked about the
        // write, not about the reads, and the reads were always allowed.
        val executable = if (decision.approved) decision.calls else reads

        if (!decision.approved && executable.isEmpty()) {
            return "The user declined the proposed change; nothing was written."
        }

        // The permit names the tools the human approved. It is written here, from the
        // human's answer, and nowhere else. A read-only tool is never named in it.
        if (decision.approved && writes.isNotEmpty()) {
            ctx.setAttribute(WRITE_PERMIT, writes.joinToString(",") { it.name })
        }

        val toolCalls =
            executable.map { call ->
                AssistantMessage.ToolCall(call.id, "function", call.name, call.arguments)
            }
        val results = ctx.executeToolCalls(toolCalls)
        val reply = ctx.call(results)
        val answer = reply.text.orEmpty()
        return if (decision.approved) {
            answer
        } else {
            "The user declined the proposed change; the read-only calls still ran. " + answer
        }
    }

    private fun decodePlan(planJson: String): Plan = json.decodeFromString(Plan.serializer(), planJson)
}

/**
 * The app-facing shape of Spring's event stream.
 *
 * `null` means "this event says nothing the app cares about" — Spring publishes more
 * events than an application has to show.
 */
fun reviewEventOf(event: AgentEvent): ReviewEvent? =
    when (event) {
        is ToolCallStartedEvent -> {
            ReviewEvent.ToolCall(name = event.name(), arguments = event.arguments())
        }

        is ToolCallFailedEvent -> {
            ReviewEvent.ToolFailed(name = event.name(), error = event.error().message ?: event.error().toString())
        }

        is RunInterruptedEvent -> {
            ReviewEvent.ApprovalRequired(payload = event.payload().toString())
        }

        is RunCompletedEvent -> {
            ReviewEvent.Completed(answer = event.output().toString())
        }

        is RunFailedEvent -> {
            ReviewEvent.Failed(error = event.error().message ?: event.error().toString())
        }

        is ModelFrameEvent -> {
            when (val frame = event.frame()) {
                is TextDelta -> ReviewEvent.ModelText(text = frame.text())
                is TextComplete -> ReviewEvent.ModelText(text = frame.text())
                else -> null
            }
        }

        else -> {
            null
        }
    }
