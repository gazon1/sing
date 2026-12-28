package com.singularity.todo.core.commands

import kotlinx.collections.immutable.toImmutableList
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The commands as a list of commands sees them.
 *
 * The palette draws rows and searches words: it needs the identity of a
 * command, the words a person reads and the words a person would search for.
 * It needs no payload and no handler — and the entry is what keeps it from
 * getting them.
 */
@Tag("fast")
class CommandEntryTest {
    @Test
    fun the_entry_carries_the_words_a_person_reads_and_searches_for() {
        val scope = CommandScopeHolder()
        scope.publishGlobal(
            listOf(
                commandAction(
                    key = CommandKey(CommandId("task.create")),
                    title = "New Task",
                    keywords = listOf("add", "создать").toImmutableList(),
                    handler = {},
                ),
            ),
        )

        val entry = scope.entries.single()

        assertEquals(CommandId("task.create"), entry.key.id)
        assertEquals("New Task", entry.title)
        assertEquals(listOf("add", "создать"), entry.keywords)
    }

    @Test
    fun the_availability_of_an_entry_is_asked_again_and_not_remembered() {
        var available = true
        val scope = CommandScopeHolder()
        scope.publishGlobal(
            listOf(
                commandAction(
                    key = CommandKey(CommandId("task.delete")),
                    title = "Delete task",
                    availability = { available },
                    handler = {},
                ),
            ),
        )

        val entry = scope.entries.single()
        assertTrue(entry.isAvailable)

        // The task the command acts on is gone: the entry says so without
        // waiting for anybody to publish the command again.
        available = false

        assertFalse(entry.isAvailable)
    }

    @Test
    fun the_entries_are_the_commands_of_the_app_and_of_the_screen_on_top() {
        val scope = CommandScopeHolder()
        scope.publishGlobal(
            listOf(
                commandAction(
                    key = CommandKey(CommandId("palette.open")),
                    title = "Commands",
                    handler = {},
                ),
            ),
        )
        scope.publish(
            Any(),
            listOf(
                commandAction(
                    key = CommandKey(CommandId("task.toggleComplete")),
                    title = "Complete task",
                    handler = {},
                ),
            ),
            ScreenOrder(listOf(0)),
        )

        assertEquals(
            listOf("palette.open", "task.toggleComplete"),
            scope.entries.map { it.key.id.value },
            "the palette lists the commands of the app and the commands of the screen on top",
        )
    }

    @Test
    fun the_commands_of_the_screen_underneath_are_not_on_offer() {
        val scope = CommandScopeHolder()
        scope.publish(
            Any(),
            listOf(commandAction(key = CommandKey(CommandId("under")), title = "Under", handler = {})),
            ScreenOrder(listOf(0)),
        )
        scope.publish(
            Any(),
            listOf(commandAction(key = CommandKey(CommandId("top")), title = "Top", handler = {})),
            ScreenOrder(listOf(1)),
        )

        assertEquals(
            listOf("top"),
            scope.entries.map { it.key.id.value },
            "the palette lists the commands of the screen on top",
        )
    }

    @Test
    fun the_entry_carries_the_key_of_the_command_and_not_only_its_name() {
        val key = CommandKey<LocalDate>(CommandId("task.schedule"))
        val scope = CommandScopeHolder()
        scope.publishGlobal(
            listOf(
                commandAction(
                    key = key,
                    title = "Schedule",
                    payload = LocalDate(2026, 3, 14),
                    handler = {},
                ),
            ),
        )

        val entry = scope.entries.single()

        assertSame(key, entry.key, "the entry names the command by its key")
        assertEquals(CommandId("task.schedule"), entry.key.id, "the name is still what a person reads")
    }

    @Test
    fun two_commands_with_the_same_name_are_two_entries_with_two_keys() {
        val firstKey = CommandKey<LocalDate>(CommandId("task.schedule"))
        val secondKey = CommandKey<LocalDate>(CommandId("task.schedule"))
        val scope = CommandScopeHolder()
        scope.publishGlobal(
            listOf(
                commandAction(
                    key = firstKey,
                    title = "Schedule",
                    payload = LocalDate(2026, 3, 14),
                    handler = {},
                ),
                commandAction(
                    key = secondKey,
                    title = "Schedule",
                    payload = LocalDate(2026, 3, 15),
                    handler = {},
                ),
            ),
        )

        val entries = scope.entries

        assertEquals(2, entries.size)
        assertSame(firstKey, entries[0].key)
        assertSame(secondKey, entries[1].key)
        assertNotSame(entries[0].key, entries[1].key, "the two commands keep their own identity")
    }
}
