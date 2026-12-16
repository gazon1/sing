package com.singularity.todo.desktopai

import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.model.ChatModel

/**
 * The same workflow, on the **stable** Spring AI API.
 *
 * The issue the spike answers asks for a comparison, and a comparison needs both
 * sides to be running. This is the stable side: Spring AI's [ChatClient], with the
 * same canonical tools behind the same bridge.
 *
 * ## What the stable API does not have
 *
 * There is no interrupt here. The human-in-the-loop of the stable API is a loop the
 * application writes: the client asks, the app asks the human, the app calls the
 * model again. That loop is the application's own code, and it is exactly the code
 * the graph of [SpikeAgent] replaces with an `interrupt` node and a checkpoint.
 *
 * The permit still travels the same way: the tool context carries it, and the bridge
 * still refuses a write that has no permit. The difference is not in the safety rule —
 * it is in who owns the pause.
 */
class ChatClientSpike(private val bridge: SpringToolBridge) {
    /**
     * Asks the model, with the application's tools available.
     *
     * @param permit the tools a human approved, comma-separated. `null` means nobody
     *   approved anything, and a write is then refused by the bridge.
     */
    fun answer(
        request: String,
        model: ChatModel,
        permit: String? = null,
    ): String {
        val client = ChatClient.create(model)
        // `toolCallbacks(...)` is deprecated in Spring AI 2.1; `tools(...)` is its
        // replacement and takes the same `ToolCallback` instances.
        val spec = client.prompt().user(request).tools(bridge.callbacks().toTypedArray())
        val withPermit = if (permit == null) spec else spec.toolContext(mapOf(PERMIT_KEY to permit))
        return withPermit.call().content().orEmpty()
    }
}
