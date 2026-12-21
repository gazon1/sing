package com.singularity.todo.feature.notes.presentation.components

import androidx.compose.ui.text.TextRange
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The matches of a search in a note.
 *
 * The search is a way of reading the note: it finds the words and says where
 * they are, and it never changes anything. What is pinned here is that the
 * ranges it finds are the ranges of the text the editor draws — the offsets of
 * the text, not the offsets of some other copy of it — so that the words the
 * bar draws over are the words the person is looking at.
 */
@Tag("fast")
class NoteFindMatchesTest {
    @Test
    fun `every occurrence of the query is found`() {
        val matches = findMatches("the road to the road", "road")

        assertEquals(
            listOf(TextRange(4, 8), TextRange(16, 20)),
            matches,
            "the matches are the ranges of the text",
        )
    }

    @Test
    fun `the search does not care about the case`() {
        val matches = findMatches("Road and ROAD and road", "road")

        assertEquals(3, matches.size, "every occurrence is found: $matches")
        assertEquals(TextRange(0, 4), matches.first(), "the range is the range of the text: $matches")
    }

    @Test
    fun `an empty query finds nothing`() {
        assertTrue(findMatches("the road", "").isEmpty(), "an empty query finds nothing")
    }

    @Test
    fun `a query that is not in the text finds nothing`() {
        assertTrue(findMatches("the road", "river").isEmpty(), "a query that is not there finds nothing")
    }

    @Test
    fun `a query longer than the text finds nothing`() {
        assertTrue(findMatches("road", "the road").isEmpty(), "a query that does not fit finds nothing")
    }

    @Test
    fun `the matches do not overlap`() {
        // A word that is inside another word is part of it: the search finds
        // the word, not the piece of it.
        val matches = findMatches("aaaa", "aa")

        assertEquals(listOf(TextRange(0, 2), TextRange(2, 4)), matches, "the matches do not overlap: $matches")
    }

    @Test
    fun `the offsets of a match are the offsets of the text`() {
        // The offsets are the offsets of the text the editor draws, and the
        // text of the editor is a string of UTF-16 units: a letter outside the
        // basic plane is two of them, and a range that counts it as one draws
        // over half a letter.
        val text = "a 😀 b"
        val matches = findMatches(text, "😀")

        assertEquals(listOf(TextRange(2, 4)), matches, "the range covers the whole letter: $matches")
        assertEquals("😀", text.substring(matches.first().min, matches.first().max), "the range is the letter")
    }

    @Test
    fun `a letter outside the basic plane does not shift the ranges`() {
        val text = "😀 road"
        val matches = findMatches(text, "road")

        assertEquals(listOf(TextRange(3, 7)), matches, "the range is the range of the text: $matches")
        assertEquals("road", text.substring(matches.first().min, matches.first().max), "the range is the word")
    }

    @Test
    fun `the same word twice is found twice`() {
        val matches = findMatches("road road road", "road")

        assertEquals(3, matches.size, "every occurrence is found: $matches")
        assertEquals(matches[0].start + 5, matches[1].start, "the matches are in the order they appear: $matches")
    }

    @Test
    fun `a query that is a part of a word is found`() {
        val matches = findMatches("roadmap", "road")

        assertEquals(listOf(TextRange(0, 4)), matches, "the query is found where it is: $matches")
    }
}
