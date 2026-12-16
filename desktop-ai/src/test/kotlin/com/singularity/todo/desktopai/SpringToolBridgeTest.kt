package com.singularity.todo.desktopai

import ai.koog.agents.core.tools.SimpleTool
import ai.koog.serialization.TypeToken
import com.singularity.todo.feature.ai.WriteBehavior
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The bridge between the application's tools and Spring's model.
 *
 * The tests are about the *rules*: which tools the model may see, what schema it is
 * told about, and what happens when it asks for a write nobody approved.
 */
@Tag("fast")
class SpringToolBridgeTest {
    private val spikeScope = SpikeScope()
    private val scope = spikeScope.scope

    @AfterEach
    fun tearDown() {
        spikeScope.close()
    }

    private fun bridge(
        flags: Map<String, Boolean> = emptyMap(),
        proposals: FakeProposalRepository = FakeProposalRepository(),
        springConfirmation: Boolean = false,
    ): SpringToolBridge = SpringToolBridge(SpikeEnvironment.tools(scope, proposals), flags, springConfirmation)

    @Test
    fun `exposes the tools the catalogue declares`() {
        val bridge = bridge()

        assertEquals(listOf("create_tag", "list_adrs"), bridge.exposedToolNames.sorted())
        assertTrue(bridge.undeclaredTools.isEmpty())
        assertTrue(bridge.disabledTools.isEmpty())
    }

    @Test
    fun `the kill switch takes a tool away`() {
        val bridge = bridge(flags = mapOf("list_adrs" to false))

        assertEquals(listOf("create_tag"), bridge.exposedToolNames)
        assertEquals(listOf("list_adrs"), bridge.disabledTools)
    }

    @Test
    fun `the write behaviour is the catalogue's, not the spike's`() {
        val bridge = bridge()

        assertEquals(WriteBehavior.PROPOSAL_WRITE, bridge.writeBehaviorOf("create_tag"))
        assertEquals(WriteBehavior.READ_ONLY, bridge.writeBehaviorOf("list_adrs"))
    }

    @Test
    fun `an unknown tool is treated as a writer`() {
        val bridge = bridge()

        assertEquals(WriteBehavior.PROPOSAL_WRITE, bridge.writeBehaviorOf("a_tool_nobody_declared"))
        assertTrue(bridge.needsPermit("a_tool_nobody_declared"))
    }

    @Test
    fun `the input schema is the application's own translation`() {
        val callback = bridge().callbacks().first { it.toolDefinition.name() == "create_tag" }

        val schema = Json.parseToJsonElement(callback.toolDefinition.inputSchema()).jsonObject
        assertEquals("object", schema["type"]?.jsonPrimitive?.content)
        val properties = schema["properties"]?.jsonObject ?: error("the schema has no properties")
        assertTrue(properties.containsKey("name"), "the schema has to describe the tool's input")
        val required = schema["required"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
        assertTrue("name" in required, "the schema has to say which input is required")
    }

    @Test
    fun `a write without a permit is refused and writes nothing`() {
        val proposals = FakeProposalRepository()
        val callback =
            bridge(proposals = proposals).callbacks().first {
                it.toolDefinition.name() == "create_tag"
            }

        assertFailsWith<WriteNotApprovedException> {
            callback.call("""{"name":"spike"}""")
        }
        assertTrue(proposals.saved.isEmpty(), "a refused write must not reach the tool")
    }

    @Test
    fun `a read runs without a permit`() {
        val callback = bridge().callbacks().first { it.toolDefinition.name() == "list_adrs" }

        val result = callback.call("{}")

        assertTrue(result.isNotEmpty(), "the reader must answer")
    }

    @Test
    fun `a tool the catalogue does not declare is not exposed`() {
        val bridge = SpringToolBridge(listOf(SpikeOnlyTool()) + SpikeEnvironment.tools(scope))

        assertEquals(listOf("spike_only_tool"), bridge.undeclaredTools)
        assertFalse(bridge.exposedToolNames.contains("spike_only_tool"))
    }

    @Test
    fun `Spring is not told to ask for its own confirmation by default`() {
        val callbacks = bridge().callbacks()

        assertFalse(
            callbacks.first { it.toolDefinition.name() == "create_tag" }.toolMetadata.requiresConfirmation(),
            "the app's permit is the gate; Spring's flag would stop the tool from ever running",
        )
    }

    @Test
    fun `Spring's confirmation flag is the catalogue's write behaviour when it is asked for`() {
        val callbacks = bridge(springConfirmation = true).callbacks()

        assertTrue(
            callbacks.first { it.toolDefinition.name() == "create_tag" }.toolMetadata.requiresConfirmation(),
        )
        assertFalse(
            callbacks.first { it.toolDefinition.name() == "list_adrs" }.toolMetadata.requiresConfirmation(),
        )
    }
}

@Serializable
private data class SpikeOnlyInput(val value: String = "")

/**
 * A tool the application's catalogue does not know.
 *
 * It exists so the tests can ask what happens to a tool nobody declared. The answer
 * has to be "it is not offered", because the catalogue is the application's statement
 * of what it offers.
 */
private class SpikeOnlyTool :
    SimpleTool<SpikeOnlyInput>(
        TypeToken.of(SpikeOnlyInput::class.java),
        NAME,
        "A tool the catalogue does not declare.",
    ) {
    override suspend fun execute(args: SpikeOnlyInput): String = args.value

    companion object {
        const val NAME = "spike_only_tool"
    }
}
