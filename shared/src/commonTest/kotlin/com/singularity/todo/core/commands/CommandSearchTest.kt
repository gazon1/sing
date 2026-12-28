package com.singularity.todo.core.commands

import kotlinx.collections.immutable.toImmutableList
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * How the palette finds a command.
 *
 * The rules the matcher obeys are the rules the palette promises: the title
 * first, the keywords as a way in, and the same query always giving the same
 * list in the same order.
 */
@Tag("fast")
class CommandSearchTest {
    private fun command(
        id: String,
        title: String,
        keywords: List<String> = emptyList(),
    ): CommandEntry =
        CommandEntry(
            key = CommandKey<NoPayload>(CommandId(id)),
            title = title,
            keywords = keywords.toImmutableList(),
            availability = { true },
        )

    @Test
    fun an_empty_query_keeps_the_order_the_screen_gave() {
        val actions =
            listOf(
                command("b", "Search Tasks"),
                command("a", "New Task"),
            )

        val ranked = CommandSearch.rank(actions, "")

        assertEquals(listOf("b", "a"), ranked.map { it.key.id.value })
    }

    @Test
    fun the_command_whose_title_starts_with_the_query_comes_first() {
        val actions =
            listOf(
                command("complete", "Complete task"),
                command("new", "New Task"),
            )

        val ranked = CommandSearch.rank(actions, "com")

        val top = ranked.first()

        assertEquals("complete", top.key.id.value)
    }

    @Test
    fun a_keyword_finds_a_command_whose_title_does_not_carry_the_word() {
        val actions =
            listOf(
                command("complete", "Complete task", keywords = listOf("done")),
                command("new", "New Task"),
            )

        val ranked = CommandSearch.rank(actions, "done")

        val top = ranked.first()

        assertEquals("complete", top.key.id.value)
    }

    @Test
    fun a_command_that_does_not_match_is_not_in_the_results() {
        val actions =
            listOf(
                command("complete", "Complete task"),
                command("new", "New Task"),
            )

        val ranked = CommandSearch.rank(actions, "complete")

        assertEquals(listOf("complete"), ranked.map { it.key.id.value })
    }

    @Test
    fun the_same_query_always_gives_the_same_order() {
        val actions =
            listOf(
                command("a", "Schedule for today"),
                command("b", "Schedule for tomorrow"),
                command("c", "Schedule a task"),
            )

        val first = CommandSearch.rank(actions, "schedule").map { it.key.id.value }
        val second = CommandSearch.rank(actions, "schedule").map { it.key.id.value }

        assertEquals(first, second)
    }

    @Test
    fun a_query_that_matches_nothing_gives_an_empty_list() {
        val actions = listOf(command("complete", "Complete task"))

        assertTrue(CommandSearch.rank(actions, "zzzzz").isEmpty())
    }

    @Test
    fun the_letters_of_the_query_are_found_in_order() {
        val actions = listOf(command("complete", "Complete task"))

        val ranked = CommandSearch.rank(actions, "cplt")

        val only = ranked.single()

        assertEquals("complete", only.key.id.value)
    }
}
