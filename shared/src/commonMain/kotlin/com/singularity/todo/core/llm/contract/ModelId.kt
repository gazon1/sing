package com.singularity.todo.core.llm.contract

/**
 * App-owned model identity: the provider and the model name, and nothing else.
 */
data class ModelId(val provider: String, val model: String)
