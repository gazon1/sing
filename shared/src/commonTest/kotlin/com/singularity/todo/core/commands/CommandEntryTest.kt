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

    @Test
    fun the_screen_action_replaces_the_global_entry_for_the_same_key() {
        var appWide = false
        var onScreen = false
        var screenAvailable = true
        // The same key offered by the app and by the screen on top: the key
        // is the identity of the command, so the two offers are one command
        // — and the command is the one of the screen on top, because that is
        // the one that carries what the command acts on.
        val key = CommandKey<NoPayload>(CommandId("task.toggleComplete"))
        val scope = CommandScopeHolder()
        scope.publishGlobal(
            listOf(
                commandAction(
                    key = key,
                    title = "Complete task",
                    availability = { false },
                    handler = { appWide = true },
                ),
            ),
        )
        scope.publish(
            Any(),
            listOf(
                commandAction(
                    key = key,
                    title = "Complete this task",
                    availability = { screenAvailable },
                    handler = { onScreen = true },
                ),
            ),
            ScreenOrder(listOf(0)),
        )

        val entries = scope.entries

        assertEquals(1, entries.size, "one key is one command, and one command is one row")
        assertEquals("Complete this task", entries.single().title, "the row shows the command of the screen on top")
        assertTrue(
            entries.single().isAvailable,
            "the row asks the action of the screen on top, and not the one of the app",
        )

        val dispatcher = CommandDispatcher(scope)
        assertTrue(dispatcher.execute(key))
        assertTrue(onScreen, "the handler of the screen on top runs")
        assertFalse(appWide, "the app-wide handler of the same key does not run")

        // The availability is still a question, and it is the question of the
        // action that is on offer: the task the command acts on is gone.
        screenAvailable = false
        assertFalse(scope.entries.single().isAvailable)
    }

    @Test
    fun the_global_entry_returns_when_the_screen_releases_the_same_key() {
        val publisher = Any()
        val key = CommandKey<NoPayload>(CommandId("task.toggleComplete"))
        val scope = CommandScopeHolder()
        scope.publishGlobal(
            listOf(
                commandAction(
                    key = key,
                    title = "Complete task",
                    handler = {},
                ),
            ),
        )
        scope.publish(
            publisher,
            listOf(
                commandAction(
                    key = key,
                    title = "Complete this task",
                    handler = {},
                ),
            ),
            ScreenOrder(listOf(0)),
        )
        assertEquals("Complete this task", scope.entries.single().title)

        scope.release(publisher)

        val entries = scope.entries
        assertEquals(1, entries.size)
        assertEquals("Complete task", entries.single().title, "the command of the app is on offer again")
    }

    @Test
    fun different_keys_with_the_same_command_id_remain_separate_entries() {
        val firstKey = CommandKey<NoPayload>(CommandId("task.toggleComplete"))
        val secondKey = CommandKey<NoPayload>(CommandId("task.toggleComplete"))
        val scope = CommandScopeHolder()
        scope.publishGlobal(
            listOf(
                commandAction(
                    key = firstKey,
                    title = "Complete task",
                    handler = {},
                ),
            ),
        )
        scope.publish(
            Any(),
            listOf(
                commandAction(
                    key = secondKey,
                    title = "Complete this task",
                    handler = {},
                ),
            ),
            ScreenOrder(listOf(0)),
        )

        val entries = scope.entries

        assertEquals(2, entries.size, "two keys are two commands, even when they go by the same name")
        assertSame(firstKey, entries[0].key)
        assertSame(secondKey, entries[1].key)
    }

    @Test
    fun duplicate_keys_from_screen_publishers_produce_one_effective_entry() {
        val key = CommandKey<NoPayload>(CommandId("task.toggleComplete"))
        val scope = CommandScopeHolder()
        // Two publishers at the same place of the navigation: they are one
        // screen publishing in two places, and they offer the same key.
        scope.publish(
            Any(),
            listOf(
                commandAction(
                    key = key,
                    title = "Complete this task",
                    handler = {},
                ),
            ),
            ScreenOrder(listOf(0)),
        )
        scope.publish(
            Any(),
            listOf(
                commandAction(
                    key = key,
                    title = "Complete this task",
                    handler = {},
                ),
            ),
            ScreenOrder(listOf(0)),
        )

        assertEquals(1, scope.entries.size, "one key is one row, however many publishers offer it")
    }
}
