package com.singularity.todo.core.llm

import com.singularity.todo.core.config.RemoteConfigPort
import com.singularity.todo.core.llm.contract.ModelId
import kotlinx.coroutines.flow.first

/**
 * The model the app asks for.
 *
 * Resolved per call rather than held in a field: the model the user picked in the
 * settings, and the remote config's opinion about it, both change while the app runs,
 * and a model resolved once at startup is a model the user cannot change.
 */
interface ModelResolver {
    suspend fun resolve(): ModelId
}

/**
 * The model the settings ask for, with the remote config's fallback applied.
 *
 * The remote config can switch a model off (`model.gpt-4o` → `false`); a model that is
 * switched off is replaced by [KnownModels.GPT_4O_MINI], which always answers.
 */
class SettingsModelResolver(private val settings: SettingsReader, private val remoteConfig: RemoteConfigPort) :
    ModelResolver {
    override suspend fun resolve(): ModelId {
        val requested = settings.aiModel.first().ifBlank { OpenAiConfig.DEFAULT_MODEL }
        val provider = LlmProvider.fromId(settings.aiProvider.first())
        return resolveModelWithFlags(requested, remoteConfig.observe().value.modelFlags, provider)
    }
}

/**
 * Resolves [modelId] through [flags], falling back to [KnownModels.GPT_4O_MINI]
 * when the flag explicitly disables the requested model.
 */
fun resolveModelWithFlags(
    modelId: String,
    flags: Map<String, Boolean>,
    provider: LlmProvider = LlmProvider.OPENAI,
): ModelId =
    if (flags["model.$modelId"] == false) {
        resolveModel(KnownModels.GPT_4O_MINI, provider)
    } else {
        resolveModel(modelId, provider)
    }
