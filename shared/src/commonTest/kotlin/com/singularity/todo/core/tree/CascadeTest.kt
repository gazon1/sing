package com.singularity.todo.core.tree

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A node of the chain the cascade walks: an id, the id of its parent, and a value
 * it may or may not carry.
 */
private data class Node(val id: String, val parentId: String? = null, val value: String? = null)

private fun List<Node>.cascadeValueFrom(start: Node): String? =
    cascadeUp(
        startNode = start,
        keyOf = { it.id },
        parentOf = { it.parentId },
        extract = { it.value },
        // The walk is neutral: it answers the first value that counts, and the
        // caller says which ones count. Here every value does.
        stopOn = { true },
    )

/**
 * The cascade walks a parent chain and answers with the nearest value it finds.
 *
 * Three things have to hold, and each of them is a way the walk can go wrong:
 * it can stop at the wrong node, it can walk off the end of the chain, and it can
 * walk in circles.
 */
@Tag("fast")
class CascadeTest {
    /**
     * The nearest ancestor wins: the first value found on the way up is the answer,
     * and the walk stops there.
     */
    @Test
    fun `the nearest ancestor with a value is the one that answers`() {
        val chain =
            listOf(
                Node(id = "root", value = "root value"),
                Node(id = "middle", parentId = "root", value = "middle value"),
                Node(id = "leaf", parentId = "middle"),
            )

        assertEquals("middle value", chain.cascadeValueFrom(chain.last()))
    }

    /**
     * The node the walk starts at is a candidate too — a task that has its own
     * project is coloured by that project, not by its parent's.
     */
    @Test
    fun `the node the walk starts at is the first candidate`() {
        val chain =
            listOf(
                Node(id = "root", value = "root value"),
                Node(id = "leaf", parentId = "root", value = "leaf value"),
            )

        assertEquals("leaf value", chain.cascadeValueFrom(chain.last()))
    }

    /**
     * A parent that is not in the list ends the walk. The chain is a snapshot, and
     * the parent may simply not be in it — the walk stops there instead of failing
     * on a key it cannot resolve.
     */
    @Test
    fun `a missing parent ends the walk`() {
        val chain =
            listOf(
                Node(id = "leaf", parentId = "absent", value = "leaf value"),
            )

        assertEquals("leaf value", chain.cascadeValueFrom(chain.first()))
    }

    /**
     * A missing parent ends the walk even when nothing was found on the way to it.
     */
    @Test
    fun `a missing parent yields no value`() {
        val chain =
            listOf(
                Node(id = "leaf", parentId = "absent"),
            )

        assertNull(chain.cascadeValueFrom(chain.first()))
    }

    /**
     * A chain that loops is a cycle, and a cycle is a failure rather than an
     * endless walk: two nodes pointing at each other would keep the walk going
     * forever.
     *
     * The contract is the failure itself — the walk ends with an error instead of
     * looping — and not the wording of the message: the wording is the
     * implementation's prose, and a test that pins it breaks when the message is
     * reworded while the behaviour is unchanged.
     */
    @Test
    fun `a cycle is detected`() {
        val chain =
            listOf(
                Node(id = "a", parentId = "b"),
                Node(id = "b", parentId = "a"),
            )

        val failure = assertFailsWith<IllegalStateException> { chain.cascadeValueFrom(chain.first()) }

        assertTrue(
            failure.message?.contains("cycle", ignoreCase = true) == true,
            "the failure must say what went wrong — a walk that ended for another " +
                "reason is not a cycle that was detected: ${failure.message}",
        )
    }
}
