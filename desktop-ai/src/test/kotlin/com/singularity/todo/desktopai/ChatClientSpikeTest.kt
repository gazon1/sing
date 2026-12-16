package com.singularity.todo.desktopai

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.ai.agent.test.ScriptedChatModel
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The stable half of the comparison.
 *
 * The same canonical tools, behind the same bridge, on Spring AI's stable
 * [org.springframework.ai.chat.client.ChatClient] instead of the experimental graph.
 */
@Tag("fast")
class ChatClientSpikeTest {
    private val spikeScope = SpikeScope()
    private val scope = spikeScope.scope
    private val proposals = FakeProposalRepository()

    @AfterEach
    fun tearDown() {
        spikeScope.close()
    }

    private fun bridge() = SpringToolBridge(SpikeEnvironment.tools(scope, proposals))

    @Test
    fun `a read-only question is answered after the tool ran`() {
        val model =
            ScriptedChatModel()
                .replyWithToolCall("list_adrs", "{}")
                .reply("The decisions are listed.")

        val answer = ChatClientSpike(bridge()).answer("Which decisions exist?", model)

        assertEquals("The decisions are listed.", answer)
    }

    @Test
    fun `a write without a permit is refused and writes nothing`() {
        val model =
            ScriptedChatModel()
                .replyWithToolCall("create_tag", """{"name":"spike"}""")
                .reply("The proposal is ready.")

        assertFailsWith<WriteNotApprovedException> {
            ChatClientSpike(bridge()).answer("Create a tag named spike", model)
        }

        assertTrue(proposals.saved.isEmpty(), "the stable path must refuse an unapproved write too")
    }

    @Test
    fun `a write with a permit reaches the tool`() {
        val model =
            ScriptedChatModel()
                .replyWithToolCall("create_tag", """{"name":"spike"}""")
                .reply("The proposal is ready.")

        val answer =
            ChatClientSpike(bridge()).answer(
                request = "Create a tag named spike",
                model = model,
                permit = "create_tag",
            )

        assertEquals("The proposal is ready.", answer)
        assertEquals(1, proposals.saved.size)
    }

    /**
     * What the platform does with Spring's own confirmation flag.
     *
     * A tool whose metadata says it needs a confirmation is not executed by
     * `ChatClient`: the call comes back with no text, no error and no write. The
     * spike records this because it is the reason the bridge enforces the app's
     * permit inside the callback instead of leaning on Spring's flag.
     */
    @Test
    fun `a tool Spring is told needs confirmation does not run`() {
        val proposals = FakeProposalRepository()
        val bridge =
            SpringToolBridge(
                SpikeEnvironment.tools(scope, proposals),
                springConfirmation = true,
            )
        val model =
            ScriptedChatModel()
                .replyWithToolCall("create_tag", """{"name":"spike"}""")
                .reply("The proposal is ready.")

        val answer =
            ChatClientSpike(bridge).answer(
                request = "Create a tag named spike",
                model = model,
                permit = "create_tag",
            )

        assertTrue(proposals.saved.isEmpty(), "a tool awaiting Spring's confirmation must not run")
        assertEquals("", answer, "the platform answers with nothing when it will not run the tool")
    }
}
