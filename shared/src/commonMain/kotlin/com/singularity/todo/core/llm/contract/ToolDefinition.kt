package com.singularity.todo.core.llm.contract

/**
 * App-owned tool definition. Canonical source remains [com.singularity.todo.feature.ai.McpToolCatalog].
 */
data class ToolDefinition(
    val name: String,
    val description: String,
    val parametersJsonSchema: String,
)
