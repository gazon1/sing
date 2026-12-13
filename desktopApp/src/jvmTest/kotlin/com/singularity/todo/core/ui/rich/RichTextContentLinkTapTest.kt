package com.singularity.todo.core.ui.rich

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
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
 * A tap is a coordinate, and a guessed coordinate is a flaky test: a different
 * font, a different width or a wrapped line moves the text under the finger. So
 * the test does not guess. Each surface carries exactly one word, and the same
 * word is measured with the same style right next to it; the tap goes to the
 * middle of the measured word, which is the middle of the word the surface
 * drew. The second surface holds ordinary text, so its tap lands on ordinary
 * text and not on empty space beside it.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("fast")
class RichTextContentLinkTapTest {
    @Test
    fun `a link tap opens the link and a text tap reaches the parent`() =
        runIsolatedComposeTest {
            var opened: String? = null
            var parentClicks = 0
            var linkWidth = 0
            var textWidth = 0
            val style = TextStyle(fontSize = TEXT_SIZE)
            val handler =
                object : UriHandler {
                    override fun openUri(uri: String) {
                        opened = uri
                    }
                }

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
                            )
                            RichTextContent(
                                html = "<p>$PLAIN_TEXT</p>",
                                style = style,
                                modifier =
                                    Modifier
                                        .testTag(TEXT_TAG)
                                        .clickable { parentClicks++ },
                            )
                            // The same words, measured: the tap goes to the middle
                            // of the word the surface drew, not to a coordinate
                            // that a different font or width would turn into empty
                            // space.
                            Text(
                                text = LINK_TEXT,
                                style = style,
                                color = Color.Transparent,
                                modifier = Modifier.onSizeChanged { linkWidth = it.width },
                            )
                            Text(
                                text = PLAIN_TEXT,
                                style = style,
                                color = Color.Transparent,
                                modifier = Modifier.onSizeChanged { textWidth = it.width },
                            )
                        }
                    }
                }
            }

            awaitTag(LINK_TAG)
            awaitTag(TEXT_TAG)

            assertTrue(linkWidth > 0, "the link was not measured")
            assertTrue(textWidth > 0, "the text was not measured")

            awaitTag(LINK_TAG).performTouchInput { click(Offset(linkWidth / 2f, center.y)) }
            runOnIdle {
                assertEquals(LINK_URL, opened, "the link tap did not open the link")
                assertEquals(0, parentClicks, "the link tap also entered editing")
            }

            awaitTag(TEXT_TAG).performTouchInput { click(Offset(textWidth / 2f, center.y)) }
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

        /** The size both the surface and the measurement are drawn in. */
        val TEXT_SIZE = 16.sp
    }
}
