package com.singularity.todo.feature.ai

import com.singularity.todo.core.ai.AppTool
import com.singularity.todo.core.ai.JsonTool
import com.singularity.todo.core.config.RemoteConfigPort
import com.singularity.todo.core.config.RemoteConfigSnapshot
import com.singularity.todo.core.llm.AgentEvent
import com.singularity.todo.core.llm.ModelCatalogPort
import com.singularity.todo.core.llm.ModelResolver
import com.singularity.todo.core.llm.OpenAiConfig
import com.singularity.todo.core.llm.SettingsModelResolver
import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.core.llm.contract.ModelId
import com.singularity.todo.core.llm.contract.ModelStreamFrame
import com.singularity.todo.core.llm.contract.ToolDefinition
import com.singularity.todo.core.security.ProfileAwareSecureStorage
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.test.fakes.FakeProfileRepository
import com.singularity.todo.test.fakes.FakeSecureStorage
import com.singularity.todo.test.fakes.FakeSettingsRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The in-app agent: the key it needs, the model it asks and the tools it offers.
 *
 * Three facts decide whether the chat works at all, and none of them is visible in the
 * code that does the work:
 *
 * - **the key.** The API key belongs to the *active profile*. A user with two profiles,
 *   one of them configured and one not, gets a configured app in one profile and an
 *   unconfigured app in the other.
 * - **the model.** The model comes from the settings and from the remote config, and the
 *   remote config can switch a model off.
 * - **the tools.** A tool whose remote-config flag is false is not offered to the model
 *   at all — the switch is applied before the request, not after the call.
 */
@Tag("fast")
class AiAgentServiceTest {
    @Serializable
    data class EchoInput(val value: String = "")

    private class EchoTool(private val toolName: String = "echo") :
        JsonTool<EchoInput>(EchoInput.serializer(), toolName, "Echoes the value back.") {
        override suspend fun execute(args: EchoInput): String = "echoed:${args.value}"
    }

    /** The model the service asked, and the tools it offered. */
    private class RecordingPort(private val answer: String = "The answer.") : CompletionPort {
        val asked = mutableListOf<Pair<List<ChatMessage>, List<ToolDefinition>>>()
        val models = mutableListOf<ModelId>()

        override suspend fun complete(
            messages: List<ChatMessage>,
            model: ModelId,
            tools: List<ToolDefinition>,
        ): ChatMessage.Assistant {
            asked += messages to tools
            models += model
            return ChatMessage.Assistant(answer)
        }

        override fun stream(
            messages: List<ChatMessage>,
            model: ModelId,
            tools: List<ToolDefinition>,
        ): Flow<ModelStreamFrame> {
            asked += messages to tools
            models += model
            return flowOf(ModelStreamFrame.TextDelta(answer))
        }
    }

    private class FakeCatalog : ModelCatalogPort {
        override suspend fun list(
            baseUrl: String,
            apiKey: String,
        ): List<String> = listOf("gpt-4o-mini")
    }

    /** A remote config whose flags the test decides. */
    private class FakeRemoteConfig(
        toolFlags: Map<String, Boolean> = emptyMap(),
        modelFlags: Map<String, Boolean> = emptyMap(),
    ) : RemoteConfigPort {
        private val snapshot =
            RemoteConfigSnapshot.defaults().copy(
                mcpToolFlags = toolFlags,
                modelFlags = modelFlags,
            )
        private val state = MutableStateFlow(snapshot)

        override suspend fun snapshot(): RemoteConfigSnapshot = state.value

        override suspend fun refresh(): Result<RemoteConfigSnapshot> = Result.success(state.value)

        override fun observe(): MutableStateFlow<RemoteConfigSnapshot> = state
    }

    private val profiles = FakeProfileRepository()
    private val storage = FakeSecureStorage()
    private val settings = FakeSettingsRepository()

    /**
     * The key of the profile that is active.
     *
     * The key belongs to a profile, not to the app: the storage namespaces it under the
     * active profile, and the agent reads it from there.
     */
    private suspend fun giveTheKeyTo(
        profileId: ProfileId,
        key: String = "sk-test",
    ) {
        storage.write("profiles/${profileId.value}/${OpenAiConfig.KEY_OPENAI}", key)
    }

    private fun service(
        port: RecordingPort = RecordingPort(),
        tools: List<AppTool> = listOf(EchoTool()),
        remoteConfig: RemoteConfigPort = FakeRemoteConfig(),
        modelResolver: ModelResolver =
            object : ModelResolver {
                override suspend fun resolve(): ModelId = ModelId("openai", "gpt-4o-mini")
            },
    ): AiAgentService =
        AiAgentService(
            completionPort = port,
            models = modelResolver,
            modelCatalog = FakeCatalog(),
            secureStorage = ProfileAwareSecureStorage(storage, profiles),
            settings = settings,
            allTools = tools,
            remoteConfigPort = remoteConfig,
        )

    @Test
    fun withoutAnApiKeyTheAnswerSaysSoAndNoModelIsAsked() =
        runTest {
            val port = RecordingPort()

            val answer = service(port).generate("What did I say?", systemPrompt = null, model = null)

            assertTrue(
                answer.getOrNull()!!.contains("API key not configured"),
                "the answer says what is missing: ${answer.getOrNull()}",
            )
            assertTrue(port.asked.isEmpty(), "no model was asked: ${port.asked}")
        }

    @Test
    fun aStreamWithoutAnApiKeyNeverCompletesTheTurn() =
        runTest {
            val port = RecordingPort()

            val events = service(port).streamChat("What did I say?", instructions = "").toList()

            assertEquals(1, events.size, "only the notice is emitted: $events")
            assertTrue(events.single() is AgentEvent.TextDelta, "the notice is text: $events")
            assertTrue(
                events.none { it is AgentEvent.TurnCompleted },
                "a turn that never started does not complete: $events",
            )
        }

    @Test
    fun theKeyOfTheActiveProfileIsTheOneThatCounts() =
        runTest {
            val port = RecordingPort()
            val other = ProfileId.fromString("other-profile")
            profiles.setActiveProfile(other)

            // The other profile has no key: the app is unconfigured there.
            assertTrue(
                service(port).generate("hello", null, null).getOrNull()!!.contains("API key not configured"),
                "a profile without a key has no model",
            )
            assertTrue(port.asked.isEmpty(), "no model was asked: ${port.asked}")

            // The key of the profile that is active is the key that is used.
            giveTheKeyTo(other)
            service(port).generate("hello", null, null)
            assertEquals(1, port.asked.size, "the model was asked with the other profile's key")
        }

    @Test
    fun aToolSwitchedOffIsNotOfferedToTheModel() =
        runTest {
            giveTheKeyTo(ProfileId.default)
            val port = RecordingPort()
            val kept = EchoTool("kept")
            val switchedOff = EchoTool("switched_off")

            service(
                port = port,
                tools = listOf(kept, switchedOff),
                remoteConfig = FakeRemoteConfig(toolFlags = mapOf("switched_off" to false)),
            ).generate("hello", null, null)

            val offered =
                port.asked
                    .single()
                    .second
                    .map { it.name }
            assertEquals(listOf("kept"), offered, "the switched-off tool is not offered")
        }

    @Test
    fun aToolWithNoFlagIsOffered() =
        runTest {
            giveTheKeyTo(ProfileId.default)
            val port = RecordingPort()

            service(
                port = port,
                tools = listOf(EchoTool("kept"), EchoTool("unmentioned")),
                remoteConfig = FakeRemoteConfig(toolFlags = mapOf("kept" to true)),
            ).generate("hello", null, null)

            val offered =
                port.asked
                    .single()
                    .second
                    .map { it.name }
            assertEquals(listOf("kept", "unmentioned"), offered, "a tool with no flag stays enabled")
        }

    @Test
    fun theModelTheSettingsAskForIsTheModelThatIsAsked() =
        runTest {
            giveTheKeyTo(ProfileId.default)
            val port = RecordingPort()
            val remoteConfig = FakeRemoteConfig()
            val resolver = SettingsModelResolver(settings, remoteConfig)
            settings.setAiModel("gpt-4o")

            service(port = port, modelResolver = resolver).generate("hello", null, null)

            assertEquals("gpt-4o", port.models.single().model)
        }

    @Test
    fun aModelTheRemoteConfigSwitchedOffFallsBackToTheModelThatAlwaysAnswers() =
        runTest {
            giveTheKeyTo(ProfileId.default)
            val port = RecordingPort()
            val remoteConfig = FakeRemoteConfig(modelFlags = mapOf("model.gpt-4o" to false))
            val resolver = SettingsModelResolver(settings, remoteConfig)
            settings.setAiModel("gpt-4o")

            service(port = port, modelResolver = resolver).generate("hello", null, null)

            assertEquals(
                "gpt-4o-mini",
                port.models.single().model,
                "a model that is switched off is replaced by the one that always answers",
            )
        }

    @Test
    fun anExplicitModelTheRemoteConfigSwitchedOffFallsBackToTheModelThatAlwaysAnswers() =
        runTest {
            giveTheKeyTo(ProfileId.default)
            val port = RecordingPort()
            val remoteConfig = FakeRemoteConfig(modelFlags = mapOf("model.gpt-4o" to false))

            service(port = port, remoteConfig = remoteConfig)
                .generate("hello", null, "gpt-4o")

            assertEquals(
                "gpt-4o-mini",
                port.models.single().model,
                "an explicitly named model that is switched off does not reach the provider",
            )
        }

    @Test
    fun anExplicitModelTheRemoteConfigAllowsIsTheModelThatIsAsked() =
        runTest {
            giveTheKeyTo(ProfileId.default)
            val port = RecordingPort()
            val remoteConfig = FakeRemoteConfig(modelFlags = mapOf("model.gpt-4o" to true))

            service(port = port, remoteConfig = remoteConfig)
                .generate("hello", null, "gpt-4o")

            assertEquals(
                "gpt-4o",
                port.models.single().model,
                "an explicitly named model that is allowed stays the model that is asked",
            )
        }
}
