package com.singularity.todo.core.llm

import com.singularity.todo.core.llm.contract.ModelId

/**
 * The chat models the app knows by name.
 *
 * These are the model identifiers an OpenAI-compatible endpoint is asked for by name.
 * A model the app does not know falls back to [GPT4oMini], the cheapest model that
 * answers.
 */
object KnownModels {
    const val GPT_4O: String = "gpt-4o"
    const val GPT_4O_MINI: String = "gpt-4o-mini"
    const val GPT_4_1: String = "gpt-4.1"
    const val GPT_4_1_NANO: String = "gpt-4.1-nano"
    const val GPT_4_1_MINI: String = "gpt-4.1-mini"
    const val O1: String = "o1"
    const val O3: String = "o3"
    const val O3_MINI: String = "o3-mini"
    const val O4_MINI: String = "o4-mini"
    const val GPT5: String = "gpt-5"
    const val GPT5_MINI: String = "gpt-5-mini"

    /** The provider every model above belongs to. */
    const val PROVIDER: String = "openai"

    /** Every model id the app knows and will ask for by name. */
    val ALL: List<String> =
        listOf(
            GPT_4O,
            GPT_4O_MINI,
            GPT_4_1,
            GPT_4_1_NANO,
            GPT_4_1_MINI,
            O1,
            O3,
            O3_MINI,
            O4_MINI,
            GPT5,
            GPT5_MINI,
        )
}

/**
 * Maps a user-supplied model identifier to the model the app will ask for.
 *
 * An identifier the app does not know is answered with [KnownModels.GPT_4O_MINI]: the
 * endpoint may well know it, but the app does not, and guessing is worse than asking
 * for the model that always works.
 */
fun resolveModel(modelId: String): ModelId =
    ModelId(
        provider = KnownModels.PROVIDER,
        model = if (modelId in KnownModels.ALL) modelId else KnownModels.GPT_4O_MINI,
    )
