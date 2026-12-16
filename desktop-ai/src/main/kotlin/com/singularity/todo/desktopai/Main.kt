package com.singularity.todo.desktopai

import org.springframework.ai.agent.InteractionRequiredException
import org.springframework.ai.agent.test.ScriptedChatModel

/**
 * The spike, runnable.
 *
 * ```
 * ./gw :desktop-ai:run
 * ```
 *
 * It needs no key and no network: the model is Spring's own
 * [ScriptedChatModel], and the tools are the application's.
 */
fun main() {
    val spikeScope = SpikeScope()
    try {
        val proposals = FakeProposalRepository()
        val tools = SpikeEnvironment.tools(spikeScope.scope, proposals)
        val bridge = SpringToolBridge(tools)

        println("Tools exposed to the model: " + bridge.exposedToolNames)
        println("Before the first run: " + SpikeMeasurements.report())

        val started = System.nanoTime()
        readOnlyDemo(bridge)
        val firstRunMillis = (System.nanoTime() - started) / 1_000_000
        writeDemo(bridge, proposals)

        println()
        println("--- measurements ---")
        println("First run (agent build + model call + tool call): " + firstRunMillis + " ms")
        println("Steady state: " + SpikeMeasurements.report())
    } finally {
        spikeScope.close()
    }
}

/** A question that only reads. */
private fun readOnlyDemo(bridge: SpringToolBridge) {
    println()
    println("--- read-only ---")
    val model =
        ScriptedChatModel()
            .replyWithToolCall("list_adrs", "{}")
            .reply("The decision records of this checkout are listed above.")
    val agent = SpikeAgent(model, bridge).agent
    println(agent.result("Which decisions does this project have?").output())
}

/** A request that writes — and the human in the middle of it. */
private fun writeDemo(
    bridge: SpringToolBridge,
    proposals: FakeProposalRepository,
) {
    println()
    println("--- write (with approval) ---")
    val model =
        ScriptedChatModel()
            .replyWithToolCall("create_tag", """{"name":"spike"}""")
            .reply("The proposal for the tag is ready.")
    val agent = SpikeAgent(model, bridge).agent

    try {
        val answer = agent.result("Create a tag named spike")
        println(answer.output())
    } catch (interrupted: InteractionRequiredException) {
        val payload = interrupted.payload.toString()
        println("Approval needed: " + payload)
        val decision = ApprovalDesk.decide(payload, approved = true)
        val resumed = agent.resumeResult(interrupted.runId, decision)
        println(resumed.output())
    }
    println("Proposals created: " + proposals.saved.size)
}
