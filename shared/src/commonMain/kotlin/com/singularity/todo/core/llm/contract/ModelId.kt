package com.singularity.todo.core.llm.contract

/**
 * App-owned model identity. Replaces Koog [ai.koog.prompt.llm.LLModel] in application contracts.
 */
data class ModelId(
    val provider: String,
    val model: String,
)
