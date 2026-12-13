package com.singularity.todo.core.ui.rich

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import com.singularity.todo.core.ui.theme.SingularityTheme
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The read-only surface, as the reader meets it.
 *
 * The detail renders the description with the shared surface and puts a
 * `clickable` on the same node to enter editing. The library's link handler
 * consumes the tap on a link, and everything else must fall through to the
 * parent — otherwise either every link opens the editor or the whole
 * description stops being editable.
 *
 * The test drives the **shared** surface, not the library's widget: the surface is
 * what a feature uses, and a test that drove the widget would keep passing if the
 * surface stopped forwarding the tap.
 *
 * ## Where the taps land
 *
 * A tap is a coordinate, and a coordinate that is guessed is a coordinate that
 * moves: a different font, a different width or a wrapped line puts the text
 * somewhere else, and the test then presses on nothing.
 *
 * So the test does not guess. The surface reports the layout it drew the text in
 * (`onTextLayout`), and the tap goes to the middle of the glyphs that layout
 * says the word occupies — the link's own word for the first surface, ordinary
 * text for the second. The layout is the tested surface's own layout, so the
 * coordinate is where that surface really drew the word.
 *
 * The layout's coordinates are the text's own, and the tap is given to the
 * surface's node, so the test checks that the node is the text's box before it
 * presses anything: if the surface ever draws its text somewhere else inside
 * itself, the test says so instead of pressing on the wrong pixels.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("fast")
class RichTextContentLinkTapTest {
    @Test
    fun `a link tap opens the link and a text tap reaches the parent`() =
        runIsolatedComposeTest {
            var opened: String? = null
            var parentClicks = 0
            val style = TextStyle(fontSize = TEXT_SIZE)
            val handler =
                object : UriHandler {
                    override fun openUri(uri: String) {
                        opened = uri
                    }
                }

            var linkLayout: TextLayoutResult? = null
            var textLayout: TextLayoutResult? = null

            setContent {
                SingularityTheme {
                    CompositionLocalProvider(LocalUriHandler provides handler) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            RichTextContent(
                                html = """<p><a href="$LINK_URL">$LINK_TEXT</a></p>""",
                                style = style,
                                modifier =
                                    Modifier
                                        .testTag(LINK_TAG)
                                        .clickable { parentClicks++ },
                                onTextLayout = { linkLayout = it },
                            )
                            RichTextContent(
                                html = "<p>$PLAIN_TEXT</p>",
                                style = style,
                                modifier =
                                    Modifier
                                        .testTag(TEXT_TAG)
                                        .clickable { parentClicks++ },
                                onTextLayout = { textLayout = it },
                            )
                        }
                    }
                }
            }

            awaitTag(LINK_TAG)
            awaitTag(TEXT_TAG)

            val linkNode = awaitTag(LINK_TAG)
            linkNode.performTouchInput {
                click(linkNode.centerOf(checkNotNull(linkLayout), LINK_TEXT))
            }
            runOnIdle {
                assertEquals(LINK_URL, opened, "the link tap did not open the link")
                assertEquals(0, parentClicks, "the link tap also entered editing")
            }

            val textNode = awaitTag(TEXT_TAG)
            textNode.performTouchInput {
                click(textNode.centerOf(checkNotNull(textLayout), PLAIN_TEXT))
            }
            runOnIdle {
                assertEquals(1, parentClicks, "a tap on ordinary text did not reach the parent")
            }
        }

    private companion object {
        /** The surface with the link, so that a test can tap it. */
        const val LINK_TAG = "rich_content_link"

        /** The surface with ordinary text, so that a test can tap it. */
        const val TEXT_TAG = "rich_content_text"

        /** The address the link points at. */
        const val LINK_URL = "https://example.com"

        /** The word the link shows. */
        const val LINK_TEXT = "link"

        /** The ordinary text next to it. One word, so that its middle is a letter. */
        const val PLAIN_TEXT = "plain"

        /** The size the surface is drawn in. */
        val TEXT_SIZE = 16.sp
    }
}

/**
 * The middle of the word, in the surface's own pixels.
 *
 * The word's box comes out of the layout the surface drew, so it is the box the
 * word is really in. The layout's coordinates are the text's own, and the tap is
 * given to the surface's node — so the node has to be the text's box, and the
 * test checks that rather than assuming it.
 */
private fun SemanticsNodeInteraction.centerOf(
    layout: TextLayoutResult,
    word: String,
): Offset {
    val node = fetchSemanticsNode()
    assertEquals(
        layout.size,
        node.size,
        "the surface is not the box of the text it drew, so the text's own coordinates " +
            "are not the surface's: '$word' in ${layout.layoutInput.text.text}",
    )

    val text = layout.layoutInput.text.text
    val start = text.indexOf(word)
    assertTrue(start >= 0, "the word '$word' is not in the drawn text: '$text'")

    // The box of the word's first character, not the box of the whole word: a word
    // that wrapped across two lines has a union box whose middle falls in the
    // gap between them, and a tap there is a tap on nothing.
    return layout.getBoundingBox(start).center
}
