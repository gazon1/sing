package com.singularity.todo.feature.flows

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.ui.text.LinkifiedText
import com.singularity.todo.test.helpers.a11yScan
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A link inside a text is named by the text it lies in.
 *
 * ## The rule
 *
 * Compose draws a link over its range as a **child** node with an `OnClick` of its
 * own. That child carries no text of its own: the words of the link belong to the
 * text node around it, and that is where a screen reader reads them from. The
 * child is therefore not an unnamed button, and the scan does not report it.
 *
 * Without the rule, every screen that shows a link — a task title with an address
 * in it, a proposal card, a chat bubble — fails the accessibility gate, and the
 * finding says nothing that is not already true of the text around the link.
 *
 * ## The guarantee
 *
 * The rule is about links, not about clickables in general: the second test shows
 * that a button nobody named is still reported next to a link. The third shows
 * that the exemption does not stretch to a link that no text of its own names,
 * however well labelled the box around it is.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("fast")
class A11yLinkRuleTest {
    /**
     * A linked text is not reported: the link is named by the text around it.
     */
    @Test
    fun a_link_inside_a_text_is_not_reported() =
        runIsolatedComposeTest {
            setContent {
                Box(Modifier.size(400.dp)) {
                    LinkifiedText(
                        text = "Read https://example.com now",
                        onClick = {},
                    )
                }
            }

            val scan = a11yScan()

            assertTrue(
                scan.violations.isEmpty(),
                "a link inside a text is named by the text around it, so nothing is " +
                    "reported; the scan reported ${scan.violations}",
            )
        }

    /**
     * A button nobody named is still reported, next to a link that is fine.
     *
     * The negative control: the exemption is for links, not for clickables in
     * general, and a scan that stopped reporting unnamed buttons would be worse
     * than no scan at all.
     */
    @Test
    fun an_unlabelled_button_next_to_a_link_is_still_reported() =
        runIsolatedComposeTest {
            setContent {
                Box(Modifier.size(400.dp)) {
                    LinkifiedText(
                        text = "Read https://example.com now",
                        onClick = {},
                    )
                    Box(
                        Modifier
                            .size(60.dp)
                            .background(Color.Blue)
                            .clickable { },
                    )
                }
            }

            val scan = a11yScan()

            assertEquals(
                1,
                scan.violations.size,
                "the link is named by its text and must not be reported, but the " +
                    "unnamed button must be; the scan reported ${scan.violations}",
            )
            assertTrue(
                scan.violations.single().contains("(30.0, 30.0)"),
                "the reported violation must be the button (its centre is at x=30, " +
                    "y=30); the scan reported ${scan.violations.single()}",
            )
        }

    /**
     * A link that no text of its own names is reported, even under a labelled box.
     *
     * The second negative control, and the one that pins the rule down. The
     * exemption is for a link that lies **in** a text — the words of the link
     * belong to the text node around it, and that is where a screen reader reads
     * them from. It is not a general amnesty for anything clickable that happens
     * to sit inside a labelled container.
     *
     * The link here is built the way Compose builds one — a node with an
     * `OnClick` and the link marker, with no text of its own — but with no text
     * around it, while the box above it carries a content description. The label
     * names the box, not the link: nothing announces the link itself, so the
     * scan must report it.
     *
     * The marker is the one Compose itself puts on a link node, and the one the
     * checker recognises; it is marked "for internal use only" upstream, so this
     * test rests on the same public constant the check rests on. If Compose ever
     * stops publishing it, both the check and this test have to change
     * together.
     */
    @Test
    fun a_link_without_its_own_text_is_reported_under_a_labelled_box() =
        runIsolatedComposeTest {
            setContent {
                Box(
                    Modifier
                        .size(400.dp)
                        .semantics { contentDescription = "Card title" },
                ) {
                    Box(Modifier.size(200.dp)) {
                        Box(
                            Modifier
                                .size(40.dp)
                                .semantics { this[SemanticsProperties.LinkTestMarker] = Unit }
                                .clickable { },
                        )
                    }
                }
            }

            val scan = a11yScan()

            assertEquals(
                1,
                scan.violations.size,
                "the link announces nothing of its own, so it must be reported " +
                    "even though the box above it is labelled; the scan reported " +
                    "${scan.violations}",
            )
            assertTrue(
                scan.violations.single().contains("(20.0, 20.0)"),
                "the reported violation must be the link (its centre is at x=20, " +
                    "y=20); the scan reported ${scan.violations.single()}",
            )
        }
}
