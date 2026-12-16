package com.singularity.todo.core.llm.contract

import kotlinx.serialization.json.JsonElement

/**
 * App-owned tool contract. Replaces Koog [ai.koog.agents.core.tools.Tool]/SimpleTool
 * in application-facing surfaces. Implementations remain serializer-backed.
 */
interface AppTool {
    val definition: ToolDefinition

    suspend fun execute(arguments: JsonElement): String
}
