package com.singularity.todo.core.seed

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The rules the content keys of a seed link hold against each other.
 *
 * The content of a task is written *after* the task, so a link whose content
 * cannot be written as asked used to fail halfway: the task and the tag were
 * already on the device, and the seed said it had failed. The rules are
 * therefore checked before the first write - and these tests hold that they
 * refuse what cannot be written.
 *
 * Tag: `@Tag("fast")` — no device, no database, no clock.
 */
@Tag("fast")
class SeedContentRulesTest {
    @Test
    fun `a note without a file is refused`() {
        val failure =
            assertFailsWith<IllegalArgumentException> {
                SeedContentRules.validate(
                    mapOf(
                        SeedLinkKeys.TASK to "TestTask",
                        SeedLinkKeys.TAG to "TestTag",
                        SeedLinkKeys.ANNOTATION to "TestNote",
                    ),
                )
            }
        assertEquals(
            true,
            failure.message?.contains(SeedLinkKeys.ATTACHMENT) == true,
            "the reason must name the key that would have carried the file",
        )
    }

    @Test
    fun `a note with a file is allowed`() {
        SeedContentRules.validate(
            mapOf(
                SeedLinkKeys.TASK to "TestTask",
                SeedLinkKeys.ATTACHMENT to "notes.txt",
                SeedLinkKeys.ANNOTATION to "TestNote",
            ),
        )
    }

    @Test
    fun `a file without a note is allowed`() {
        SeedContentRules.validate(
            mapOf(
                SeedLinkKeys.TASK to "TestTask",
                SeedLinkKeys.ATTACHMENT to "notes.txt",
            ),
        )
    }

    @Test
    fun `a link without content keys is allowed`() {
        SeedContentRules.validate(mapOf(SeedLinkKeys.TASK to "TestTask"))
    }

    @Test
    fun `a file name that is a path is refused`() {
        assertFailsWith<IllegalArgumentException> {
            SeedContentRules.validate(
                mapOf(
                    SeedLinkKeys.TASK to "TestTask",
                    SeedLinkKeys.ATTACHMENT to "../elsewhere/notes.txt",
                ),
            )
        }
    }

    @Test
    fun `a file name that is a directory is refused`() {
        assertFailsWith<IllegalArgumentException> {
            SeedContentRules.validate(
                mapOf(
                    SeedLinkKeys.TASK to "TestTask",
                    SeedLinkKeys.ATTACHMENT to "..",
                ),
            )
        }
    }

    /**
     * The seed writes text, so a name the app reads as an image or as a
     * document is refused before the first write.
     */
    @Test
    fun `a file name the app reads as an image or as a document is refused`() {
        listOf("picture.png", "document.pdf").forEach { name ->
            assertFailsWith<IllegalArgumentException>("'$name' is refused") {
                SeedContentRules.validate(
                    mapOf(
                        SeedLinkKeys.TASK to "TestTask",
                        SeedLinkKeys.ATTACHMENT to name,
                    ),
                )
            }
        }
    }
}
