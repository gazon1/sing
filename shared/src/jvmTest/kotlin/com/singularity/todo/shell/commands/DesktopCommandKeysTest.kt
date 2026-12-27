package com.singularity.todo.shell.commands

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The mapping a key event goes through on its way to being a shortcut.
 *
 * The window reads every key and asks the shell whether the key is a
 * shortcut. That mapping is the only place where a key becomes a shortcut,
 * and it is the place the test harness reads it from too — a harness that
 * spelled the mapping out again was a second mapping, and a green test said
 * nothing about the window.
 *
 * So the mapping is here, on its own, and it is tested on its own: what a
 * key with a modifier makes, what a key without one makes (nothing — it is a
 * character), and what a key that is not going down makes (nothing — it is not
 * a key press).
 */
@Tag("fast")
class DesktopCommandKeysTest {
    @Test
    @DisplayName("a key with a modifier makes a shortcut")
    fun a_key_with_a_modifier_makes_a_shortcut() {
        assertEquals("E", shortcutOf(Key.E, KeyEventType.KeyDown, ctrl = true)?.key)
        assertEquals(true, shortcutOf(Key.E, KeyEventType.KeyDown, ctrl = true)?.ctrl)
        assertEquals(
            true,
            shortcutOf(Key.P, KeyEventType.KeyDown, ctrl = true, shift = true)?.shift,
        )
        assertEquals(true, shortcutOf(Key.E, KeyEventType.KeyDown, alt = true)?.alt)
    }

    @Test
    @DisplayName("a key without a modifier is a character, not a shortcut")
    fun a_key_without_a_modifier_is_a_character() {
        assertNull(shortcutOf(Key.E, KeyEventType.KeyDown))
    }

    @Test
    @DisplayName("a key that is not going down is not a key press")
    fun a_key_that_is_not_going_down_is_not_a_key_press() {
        assertNull(shortcutOf(Key.E, KeyEventType.KeyUp, ctrl = true))
    }

    @Test
    @DisplayName("a key the app binds nothing on is not a shortcut")
    fun a_key_the_app_binds_nothing_on_is_not_a_shortcut() {
        // The app binds letters, digits and a few named keys. Anything else is
        // the key's own business.
        assertNull(shortcutOf(Key.CapsLock, KeyEventType.KeyDown, ctrl = true))
    }

    @Test
    @DisplayName("the meta key is a modifier of its own")
    fun the_meta_key_is_a_modifier_of_its_own() {
        val shortcut = shortcutOf(Key.E, KeyEventType.KeyDown, meta = true)
        assertEquals(true, shortcut?.meta)
        assertEquals(false, shortcut?.ctrl)
    }
}
