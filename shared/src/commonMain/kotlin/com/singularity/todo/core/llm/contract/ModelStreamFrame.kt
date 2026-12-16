package com.singularity.todo.core.llm.contract

sealed interface ModelStreamFrame {
    data class TextDelta(val text: String) : ModelStreamFrame

    data class ToolCallComplete(val id: String?, val name: String, val arguments: String) : ModelStreamFrame
}
