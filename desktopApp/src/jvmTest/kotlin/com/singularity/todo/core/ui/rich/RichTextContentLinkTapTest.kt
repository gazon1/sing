package com.singularity.todo.core.ui.rich

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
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
 * font, a different width or a wrapped line moves the text under the finger.
 *
 * So the test does not guess and does not measure the text somewhere else. The
 * surface takes the width of the text it draws, so the middle of the surface is
 * the middle of the word it drew — the link's own characters for the first
 * surface, ordinary text for the second. The tap goes there, and the surface's
 * own layout is what puts it there.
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
                        }
                    }
                }
            }

            awaitTag(LINK_TAG)
            awaitTag(TEXT_TAG)

            awaitTag(LINK_TAG).performTouchInput { click(center) }
            runOnIdle {
                assertEquals(LINK_URL, opened, "the link tap did not open the link")
                assertEquals(0, parentClicks, "the link tap also entered editing")
            }

            awaitTag(TEXT_TAG).performTouchInput { click(center) }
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
