package com.singularity.todo.core.ui.rich

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The overflow menu's families.
 *
 * The menu was one flat list of thirteen rows, and nothing said which family a row
 * belonged to: the strike sat next to heading 3, and the link actions — the only
 * way to insert a link — were the last rows of a list that scrolls on a phone.
 *
 * The families are declared once, next to the split between the bar's row and the
 * menu, and the menu draws a divider between them. The declaration is what these
 * tests pin:
 *
 * - every action the vocabulary has is in a family or on the bar's row, so an
 *   action cannot be declared and then reach neither;
 * - the families are the ones the menu is drawn as, in the order it draws them;
 * - the flat list is the families, flattened, so the order inside the menu is the
 *   order the declaration says.
 *
 * The visible menu is produced by [visibleOverflowGroups] — the same function the
 * toolbar uses — so the tests exercise the real filtering path, not a copy.
 */
@Tag("fast")
class EditorActionGroupsTest {
    @Test
    fun `every action of the vocabulary is offered somewhere`() {
        val declared = declaredActionNames()
        val offered = (EditorAction.primary + EditorAction.overflow).map { it.javaClass.simpleName }.toSet()

        assertEquals(
            emptySet<String>(),
            declared - offered,
            "these actions are declared but never offered: ${declared - offered}",
        )
    }

    @Test
    fun `the families are the ones the menu is drawn as`() {
        val expected =
            listOf(
                listOf(EditorAction.H1, EditorAction.H2, EditorAction.H3),
                listOf(EditorAction.Strike, EditorAction.Code),
                listOf(EditorAction.Bullet, EditorAction.Ordered),
                listOf(EditorAction.CodeBlock),
                listOf(EditorAction.AlignLeft, EditorAction.AlignCenter, EditorAction.AlignRight),
                listOf(EditorAction.ExternalLink, EditorAction.InternalLink, EditorAction.RemoveLink),
            )

        assertEquals(expected, EditorAction.overflowGroups)
    }

    @Test
    fun `visible groups keep order and drop hidden families without empty dividers`() {
        assertEquals(
            listOf(
                listOf(EditorAction.H1, EditorAction.H2, EditorAction.H3),
                listOf(EditorAction.Strike, EditorAction.Code),
                listOf(EditorAction.Bullet, EditorAction.Ordered),
                listOf(EditorAction.AlignLeft, EditorAction.AlignCenter, EditorAction.AlignRight),
                listOf(EditorAction.ExternalLink, EditorAction.InternalLink),
            ),
            visibleOverflowGroups(hasExternalLink = true, hasInternalLink = true, isLink = false),
        )

        assertEquals(
            listOf(
                listOf(EditorAction.H1, EditorAction.H2, EditorAction.H3),
                listOf(EditorAction.Strike, EditorAction.Code),
                listOf(EditorAction.Bullet, EditorAction.Ordered),
                listOf(EditorAction.AlignLeft, EditorAction.AlignCenter, EditorAction.AlignRight),
            ),
            visibleOverflowGroups(hasExternalLink = false, hasInternalLink = false, isLink = false),
        )

        assertEquals(
            listOf(
                listOf(EditorAction.H1, EditorAction.H2, EditorAction.H3),
                listOf(EditorAction.Strike, EditorAction.Code),
                listOf(EditorAction.Bullet, EditorAction.Ordered),
                listOf(EditorAction.AlignLeft, EditorAction.AlignCenter, EditorAction.AlignRight),
                listOf(EditorAction.InternalLink, EditorAction.RemoveLink),
            ),
            visibleOverflowGroups(hasExternalLink = false, hasInternalLink = true, isLink = true),
        )
    }

    @Test
    fun `external and internal link actions are hidden without callbacks and remove link only on a link`() {
        val visible = visibleOverflowGroups(hasExternalLink = false, hasInternalLink = true, isLink = false)

        assertTrue(EditorAction.ExternalLink !in visible.flatten(), "external link needs a callback")
        assertTrue(EditorAction.InternalLink in visible.flatten(), "internal link callback is available")
        assertTrue(EditorAction.RemoveLink !in visible.flatten(), "remove link is offered only on a link")

        val onLink = visibleOverflowGroups(hasExternalLink = true, hasInternalLink = false, isLink = true).flatten()
        assertTrue(EditorAction.ExternalLink in onLink, "external link callback is available")
        assertTrue(EditorAction.InternalLink !in onLink, "internal link needs a callback")
        assertTrue(EditorAction.RemoveLink in onLink, "remove link is offered on a link")
    }

    @Test
    fun `the code block action is hidden without a callback`() {
        // The language of a code block is the caller's business, the way the
        // address of a link is: a surface that cannot ask does not get the action,
        // and the menu does not offer a row that does nothing.
        val withoutCallback = visibleOverflowGroups(hasExternalLink = true, hasInternalLink = true, isLink = false)
        assertTrue(
            EditorAction.CodeBlock !in withoutCallback.flatten(),
            "the code block action needs a callback",
        )

        val withCallback =
            visibleOverflowGroups(
                hasExternalLink = true,
                hasInternalLink = true,
                isLink = false,
                hasCodeBlock = true,
            )
        assertTrue(
            EditorAction.CodeBlock in withCallback.flatten(),
            "the code block action is offered when the caller can ask",
        )
    }

    @Test
    fun `visible groups preserve non-link actions when link actions are unavailable`() {
        val flattened =
            visibleOverflowGroups(
                hasExternalLink = false,
                hasInternalLink = false,
                isLink = false,
            ).flatten()

        val expectedNonLinkActions =
            listOf(
                EditorAction.H1,
                EditorAction.H2,
                EditorAction.H3,
                EditorAction.Strike,
                EditorAction.Code,
                EditorAction.Bullet,
                EditorAction.Ordered,
                EditorAction.AlignLeft,
                EditorAction.AlignCenter,
                EditorAction.AlignRight,
            )
        assertEquals(expectedNonLinkActions, flattened)
    }

    @Test
    fun `the flat list is the families, flattened`() {
        assertEquals(EditorAction.overflowGroups.flatten(), EditorAction.overflow)
    }

    @Test
    fun `no action is in two families`() {
        val flat = EditorAction.overflowGroups.flatten()

        assertEquals(flat.size, flat.toSet().size, "an action is offered twice: $flat")
    }

    @Test
    fun `no action is on the bar and in the menu`() {
        assertTrue(
            EditorAction.primary.intersect(EditorAction.overflow.toSet()).isEmpty(),
            "an action is offered both on the bar and in the menu",
        )
    }

    /**
     * The names of the actions the vocabulary declares.
     *
     * The actions are the nested objects of the sealed interface, so they are read
     * from the class itself: a new action is declared there, and a test that reads
     * it fails until the action is offered somewhere.
     */
    private fun declaredActionNames(): Set<String> {
        val names =
            EditorAction::class.java.declaredClasses
                // The nested objects are the actions; the nested enum and the
                // companion are not.
                .filter { !it.isEnum && !it.isInterface && EditorAction::class.java.isAssignableFrom(it) }
                .map { it.simpleName }
                .toSet()
        assertTrue(names.isNotEmpty(), "reflection must discover sealed EditorAction members")
        return names
    }
}
