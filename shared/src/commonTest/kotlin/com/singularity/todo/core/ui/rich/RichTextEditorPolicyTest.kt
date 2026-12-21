package com.singularity.todo.core.ui.rich

import androidx.compose.ui.graphics.Color
import com.mohamedrejeb.richeditor.annotation.ExperimentalRichTextApi
import com.mohamedrejeb.richeditor.model.RichTextFeature
import com.mohamedrejeb.richeditor.model.RichTextState
import com.mohamedrejeb.richeditor.paragraph.type.ListMarkerStyleBehavior
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The app's configuration of the editor library.
 *
 * The library grew a configuration surface in 1.3, and every part of it is a
 * decision about how the app behaves. The decisions live in one place — the
 * adapter — and these tests pin them, because a decision that is not pinned is a
 * decision that drifts: two notes would then disagree about what a typed `- `
 * means, and nobody would know which of them is right.
 */
@OptIn(ExperimentalRichTextApi::class)
@Tag("fast")
class RichTextEditorPolicyTest {
    @Test
    fun `the selection survives the focus leaving the editor`() {
        // The formatting bar is a row of buttons, and a button that takes the
        // focus makes the text field collapse the selection. A toolbar that
        // cannot see the selection cannot say whether the text under the caret
        // is bold.
        assertTrue(policy().preserveSelectionOnFocusLoss, "the selection is kept while the editor is unfocused")
    }

    @Test
    fun `a typed address becomes a link`() {
        assertTrue(policy().autoLinkEnabled, "an address the user typed is a link the user meant")
    }

    @Test
    fun `the typing shortcuts are off`() {
        val config = policy()

        assertFalse(config.listTypingShortcutsEnabled, "a typed `- ` stays text")
        assertFalse(config.headingTypingShortcutsEnabled, "a typed `# ` stays text")
        assertFalse(config.inlineTypingShortcutsEnabled, "a typed `**bold**` stays text")
    }

    @Test
    fun `the supported features are the library's own`() {
        // The set decides what may enter the editor — from a load, an import or
        // a paste — and a narrower set would strip formatting that is already in
        // a stored note. There is no inventory that proves such a set is safe, so
        // the set stays open.
        assertEquals(RichTextFeature.All, policy().features, "nothing is kept out of the editor")
    }

    @Test
    fun `the policy does not change the document`() {
        val state = RichTextState().also { it.setHtml("<p>Hello</p>") }
        val before = state.toHtml()

        RichTextEditorPolicy.apply(state)

        assertEquals(before, state.toHtml(), "the policy is a configuration, not an edit")
    }

    @Test
    fun `the headings and the list markers take the theme's colours`() {
        // The library draws a heading in a size of its own and in no colour at
        // all, so a heading takes the colour of the theme it is drawn in; a
        // list marker takes the colour of the text it marks. The app sets
        // neither, and these tests say so — a heading style or a marker colour
        // added later would take the note's colours away from the theme.
        val config = policy()

        assertTrue(config.headingTextStyles.isEmpty(), "the app sets no heading style of its own")
        assertEquals(
            ListMarkerStyleBehavior.InheritFromText,
            config.listMarkerStyleBehavior,
            "the marker takes the colour of the text it marks",
        )
        assertEquals(Color.Unspecified, config.listMarkerStyle.color, "the marker has no colour of its own")
    }

    @Test
    fun `a heading and a list keep their meaning`() {
        // The appearance of a heading or a list is a matter of how the note is
        // drawn; what the note says about it is a matter of the document. A
        // policy that changed the second would rewrite a stored note every
        // time it was opened.
        val state = RichTextState().also { it.setHtml("<h1>Title</h1><ul><li>one</li></ul>") }
        val before = state.toHtml()

        RichTextEditorPolicy.apply(state)

        assertEquals(before, state.toHtml(), "the heading and the list kept their meaning")
        assertTrue(state.toHtml().contains("<h1"), "the heading is still a heading")
        assertTrue(state.toHtml().contains("<li"), "the item is still an item")
    }

    /** The configuration the policy produces. */
    private fun policy(): com.mohamedrejeb.richeditor.model.RichTextConfig {
        val state = RichTextState()
        RichTextEditorPolicy.apply(state)
        return state.config
    }
}
