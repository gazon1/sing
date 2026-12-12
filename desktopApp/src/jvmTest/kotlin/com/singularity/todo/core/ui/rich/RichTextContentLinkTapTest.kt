package com.singularity.todo.core.ui.rich

import androidx.compose.foundation.clickable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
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
 */
@OptIn(ExperimentalTestApi::class)
@Tag("fast")
class RichTextContentLinkTapTest {
    @Test
    fun `a link tap opens the link and a text tap reaches the parent`() =
        runIsolatedComposeTest {
            var opened: String? = null
            var parentClicks = 0
            val handler =
                object : UriHandler {
                    override fun openUri(uri: String) {
                        opened = uri
                    }
                }

            setContent {
                SingularityTheme {
                    CompositionLocalProvider(LocalUriHandler provides handler) {
                        RichTextContent(
                            html = """<p><a href="https://example.com">link</a> and text</p>""",
                            modifier =
                                Modifier
                                    .testTag(TAG)
                                    .clickable { parentClicks++ },
                        )
                    }
                }
            }

            // The link is at the start of the line, the ordinary text after it.
            awaitTag(TAG).performTouchInput { click(Offset(4f, center.y)) }
            runOnIdle {
                assertEquals("https://example.com", opened, "the link tap did not open the link")
                assertEquals(0, parentClicks, "the link tap also entered editing")
            }

            awaitTag(TAG).performTouchInput { click(Offset(width - 4f, center.y)) }
            runOnIdle {
                assertEquals(1, parentClicks, "a tap on ordinary text did not reach the parent")
            }
        }

    private companion object {
        /** The surface's tag, so that a test can tap it. */
        const val TAG = "rich_content"
    }
}
