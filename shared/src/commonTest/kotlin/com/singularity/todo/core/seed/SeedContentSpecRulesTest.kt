package com.singularity.todo.core.seed

import com.singularity.todo.core.attachments.annotation.MAX_ANNOTATION_QUOTE_CHARS
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The rules the content a caller asks to be written holds against itself.
 *
 * The rules of the link are the rules of the vocabulary; the rules of the
 * content are the rules of the thing the vocabulary describes. Both are
 * checked before the first write, and both are checked in the same place.
 */
@Tag("fast")
class SeedContentSpecRulesTest {
    /** The content a link names: a file, and a note against it. */
    private fun spec(
        fileName: String = "notes.txt",
        content: String = "$fileName\nSeeded attachment content.\n",
        quote: String = fileName,
        note: String = "a note about it",
    ): SeedContentSpec =
        SeedContentSpec(
            attachment = SeedAttachmentSpec(fileName = fileName, content = content),
            annotation = SeedAnnotationSpec(quote = quote, note = note),
        )

    @Test
    fun `a note with a file is allowed`() {
        SeedContentRules.validate(spec())
    }

    @Test
    fun `a file without a note is allowed`() {
        SeedContentRules.validate(SeedContentSpec(attachment = SeedAttachmentSpec("notes.txt", "notes.txt\n")))
    }

    @Test
    fun `a note without a file is refused`() {
        assertFailsWith<IllegalArgumentException> {
            SeedContentRules.validate(
                SeedContentSpec(annotation = SeedAnnotationSpec(quote = "notes.txt", note = "a note")),
            )
        }
    }

    @Test
    fun `a quote that is not the text of the file is refused`() {
        assertFailsWith<IllegalArgumentException> {
            SeedContentRules.validate(spec(quote = "a line the file does not hold"))
        }
    }

    @Test
    fun `an empty quote is refused`() {
        assertFailsWith<IllegalArgumentException> {
            SeedContentRules.validate(spec(quote = ""))
        }
    }

    @Test
    fun `a quote that is longer than a quote may be is refused`() {
        val long = "x".repeat(MAX_ANNOTATION_QUOTE_CHARS + 1)
        assertFailsWith<IllegalArgumentException> {
            SeedContentRules.validate(spec(content = long + "\n", quote = long))
        }
    }

    @Test
    fun `a file name that is a path is refused`() {
        assertFailsWith<IllegalArgumentException> {
            SeedContentRules.validate(
                SeedContentSpec(attachment = SeedAttachmentSpec(fileName = "../elsewhere/notes.txt", content = "x\n")),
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
                SeedContentRules.validate(spec(fileName = name))
            }
        }
    }
}
