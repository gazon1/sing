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
 */
@Tag("fast")
class EditorActionGroupsTest {
    @Test
    fun `every action of the vocabulary is offered somewhere`() {
        val declared = declaredActionNames()
        val offered = (EditorAction.primary + EditorAction.overflow).map { it.toString() }.toSet()

        assertEquals(
            emptySet<String>(),
            declared - offered,
            "these actions are declared but never offered: ${declared - offered}",
        )
    }

    @Test
    fun `the families are the ones the menu is drawn as`() {
        assertEquals(
            listOf(
                listOf("H1", "H2", "H3"),
                listOf("Strike", "Code"),
                listOf("Bullet", "Ordered"),
                listOf("AlignLeft", "AlignCenter", "AlignRight"),
                listOf("ExternalLink", "InternalLink", "RemoveLink"),
            ),
            EditorAction.overflowGroups.map { group -> group.map { it.toString() } },
        )
    }

    @Test
    fun `visible groups keep order and drop hidden families without empty dividers`() {
        assertEquals(
            listOf(
                listOf("H1", "H2", "H3"),
                listOf("Strike", "Code"),
                listOf("Bullet", "Ordered"),
                listOf("AlignLeft", "AlignCenter", "AlignRight"),
                listOf("ExternalLink", "InternalLink"),
            ),
            visibleOverflowGroups(hasExternalLink = true, hasInternalLink = true, isLink = false).names(),
        )

        assertEquals(
            listOf(
                listOf("H1", "H2", "H3"),
                listOf("Strike", "Code"),
                listOf("Bullet", "Ordered"),
                listOf("AlignLeft", "AlignCenter", "AlignRight"),
            ),
            visibleOverflowGroups(hasExternalLink = false, hasInternalLink = false, isLink = false).names(),
        )

        assertEquals(
            listOf(
                listOf("H1", "H2", "H3"),
                listOf("Strike", "Code"),
                listOf("Bullet", "Ordered"),
                listOf("AlignLeft", "AlignCenter", "AlignRight"),
                listOf("InternalLink", "RemoveLink"),
            ),
            visibleOverflowGroups(hasExternalLink = false, hasInternalLink = true, isLink = true).names(),
        )
    }

    private fun List<List<EditorAction>>.names(): List<List<String>> = map { group -> group.map { it.toString() } }

    @Test
    fun `the flat list is the families, flattened`() {
        assertEquals(
            EditorAction.overflowGroups.flatten().map { it.toString() },
            EditorAction.overflow.map { it.toString() },
        )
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
