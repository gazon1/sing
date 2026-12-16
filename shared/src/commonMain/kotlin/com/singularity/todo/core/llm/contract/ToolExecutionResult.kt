package com.singularity.todo.core.llm.contract

data class ToolExecutionResult(
    val callId: String,
    val toolName: String,
    val content: String,
    val isError: Boolean,
)
