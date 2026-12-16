package com.singularity.todo.core.llm.contract

object FrameAdapter {
    fun textDelta(text: String): ModelStreamFrame = ModelStreamFrame.TextDelta(text)

    fun toolCall(
        id: String?,
        name: String,
        arguments: String,
    ): ModelStreamFrame = ModelStreamFrame.ToolCallComplete(id, name, arguments)
}
