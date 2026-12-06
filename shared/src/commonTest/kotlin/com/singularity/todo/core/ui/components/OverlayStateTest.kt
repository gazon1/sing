package com.singularity.todo.core.ui.components

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * Tests for [OverlayState] — the single sheet/dialog holder.
 */
@Tag("fast")
class OverlayStateTest {
    private sealed interface Sheet {
        data object PickColor : Sheet

        data class PickIcon(val value: String) : Sheet
    }

    private fun fresh() = OverlayState<Sheet>()

    @Test
    fun `initial state is no sheet`() {
        assertNull(fresh().sheet)
    }

    @Test
    fun `show sheet sets the active sheet`() {
        val s = fresh()
        s.show(Sheet.PickColor)

        assertEquals(Sheet.PickColor, s.sheet)
    }

    @Test
    fun `dismissSheet clears the active sheet`() {
        val s = fresh()
        s.show(Sheet.PickColor)
        s.dismissSheet()

        assertNull(s.sheet)
    }

    @Test
    fun `show replaces the previous sheet`() {
        val s = fresh()
        s.show(Sheet.PickColor)
        s.show(Sheet.PickIcon("x"))

        val sheet = s.sheet
        assertIs<Sheet.PickIcon>(sheet)
        assertEquals("x", sheet.value)
    }

    @Test
    fun `payload is retained through show`() {
        val s = fresh()
        s.show(Sheet.PickIcon("world"))

        val sheet = s.sheet
        assertIs<Sheet.PickIcon>(sheet)
        assertEquals("world", sheet.value)
    }
}
