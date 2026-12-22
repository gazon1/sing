package com.singularity.todo.core.ui.rich

import androidx.compose.ui.text.TextRange
import com.fleeksoft.ksoup.Ksoup
import com.singularity.todo.core.richtext.RichTextCodec
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Code blocks in the session.
 *
 * A code block is a block of its own: it holds several lines, it keeps them as
 * they are, and it is written to the document as a `<pre>` with the language in
 * the class of the code inside it. The document is HTML, so the block travels
 * through the document and comes back out of it — what is pinned here is that
 * the block survives the trip and that the text around it is untouched.
 *
 * The inline code of the toolbar is a different thing: it is a span over the
 * text under the caret, and it stays a span.
 */
@Tag("fast")
class EditorSessionCodeBlockTest {
    @Test
    fun `a code block reaches the owner as a block of code`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Before</p>", dispatched)

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "kotlin", code = "val x = 1")

        assertTrue(dispatched.isNotEmpty(), "the block reaches the owner: $dispatched")
        val document = Ksoup.parse(dispatched.last())
        val block = assertNotNull(document.selectFirst("pre"), "the owner has no code block: ${dispatched.last()}")
        assertEquals("val x = 1", block.text(), "the block holds the code that was put in it")
    }

    @Test
    fun `the language of the block is written with it`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Before</p>", dispatched)

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "kotlin", code = "val x = 1")

        assertContains(
            dispatched.last(),
            "language-kotlin",
            message = "the language is in the block: ${dispatched.last()}",
        )
    }

    @Test
    fun `a block with no language of its own is still a block`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Before</p>", dispatched)

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = null, code = "plain")

        val document = Ksoup.parse(dispatched.last())
        assertNotNull(document.selectFirst("pre"), "the owner has no code block: ${dispatched.last()}")
        assertEquals("plain", document.selectFirst("pre")?.text(), "the block holds its code")
    }

    @Test
    fun `the markup in the code is code`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Before</p>", dispatched)

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "html", code = "<b>bold</b> & more")

        val document = Ksoup.parse(dispatched.last())
        val block = assertNotNull(document.selectFirst("pre"), "the owner has no code block: ${dispatched.last()}")
        assertEquals("<b>bold</b> & more", block.text(), "the code is the code that was written")
        assertEquals(0, document.select("pre b").size, "the code is not markup: ${dispatched.last()}")
    }

    @Test
    fun `the text around the block is left alone`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Before</p><p>After</p>", dispatched)

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "kotlin", code = "val x = 1")

        val document = Ksoup.parse(dispatched.last())
        val text = document.body().text()
        assertContains(text, "Before", message = "the text before the block is still there: $text")
        assertContains(text, "After", message = "the text after the block is still there: $text")
    }

    @Test
    fun `an undo takes the block away`() {
        val session = session("<p>Before</p>", mutableListOf())
        val before = session.html

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "kotlin", code = "val x = 1")

        assertTrue(session.canUndo, "the block is something to undo")
        session.undo()
        assertEquals(before, session.html, "the undo takes the document back to what it was")
    }

    @Test
    fun `the caret goes into the block`() {
        val session = session("<p>Before</p>", mutableListOf())

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "kotlin", code = "val x = 1")

        assertEquals(
            "val x = 1 Before",
            session.text,
            "the block is the first thing in the note: ${session.text}",
        )
        assertEquals(
            9,
            session.selection.min,
            "the caret is at the end of the code, inside the block: ${session.text}",
        )
    }

    @Test
    fun `an empty block takes the caret with it`() {
        val session = session("<p>Before</p>", mutableListOf())

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "kotlin")

        assertEquals(
            0,
            session.selection.min,
            "the caret is in the empty block, where the code is typed: ${session.text}",
        )
    }

    @Test
    fun `nothing of the insertion is left in the document`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Before</p>", dispatched)

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "kotlin", code = "val x = 1")

        assertFalse(
            session.text.contains('\u200B'),
            "the mark of the insertion is gone from the text: ${session.text}",
        )
        assertFalse(
            dispatched.last().contains('\u200B'),
            "the mark of the insertion is gone from the document: ${dispatched.last()}",
        )
    }

    @Test
    fun `inline code stays inline`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Hello</p>", dispatched)

        session.select(TextRange(0, 5))
        session.apply(EditorAction.Code)

        val document = Ksoup.parse(dispatched.last())
        assertEquals(0, document.select("pre").size, "inline code is not a block: ${dispatched.last()}")
        assertNotNull(document.selectFirst("code"), "the inline code is there: ${dispatched.last()}")
        assertEquals("Hello", document.body().text(), "the inline code left the text alone")
    }

    @Test
    fun `a block survives the round trip through the document`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Before</p>", dispatched)

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "kotlin", code = "val x = 1")
        val written = session.html

        val reloaded = session("<p>Before</p>", mutableListOf())
        reloaded.replaceContent(written)

        val document = Ksoup.parse(reloaded.html)
        val block = assertNotNull(document.selectFirst("pre"), "the block is gone after a reload: ${reloaded.html}")
        assertEquals("val x = 1", block.text(), "the block holds its code after a reload")
        assertContains(reloaded.html, "language-kotlin", message = "the language survives the reload: ${reloaded.html}")
    }

    @Test
    fun `an empty block at the top of the note is a block`() {
        // The block a person asks for before they type the code into it. The
        // library takes a paragraph away when the last character of it is
        // deleted, so the mark of the insertion must not be in the code: a mark
        // in the code took the block with it, and the block was lost.
        val dispatched = mutableListOf<String>()
        val session = session("<p>Before</p>", dispatched)

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "kotlin")

        val document = Ksoup.parse(dispatched.last())
        assertNotNull(document.selectFirst("pre"), "the empty block is gone: ${dispatched.last()}")
        assertEquals(
            "",
            document.selectFirst("pre")?.text(),
            "the empty block holds no code: ${dispatched.last()}",
        )
        assertContains(
            dispatched.last(),
            "language-kotlin",
            message = "the language is in the block: ${dispatched.last()}",
        )
    }

    @Test
    fun `an empty block at the end of the note is a block`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Before</p>", dispatched)

        session.select(TextRange(6, 6))
        session.insertCodeBlock(language = "kotlin")

        assertNotNull(
            Ksoup.parse(dispatched.last()).selectFirst("pre"),
            "the empty block is gone: ${dispatched.last()}",
        )
    }

    @Test
    fun `a block of several lines keeps its lines`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Before</p>", dispatched)

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "kotlin", code = "val x = 1\nval y = 2")

        val document = Ksoup.parse(dispatched.last())
        val block = assertNotNull(document.selectFirst("pre"), "the owner has no code block: ${dispatched.last()}")
        assertEquals("val x = 1\nval y = 2", block.text(), "the block holds both of its lines: ${dispatched.last()}")
    }

    @Test
    fun `a block keeps its empty lines and its indentation`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Before</p>", dispatched)

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "kotlin", code = "fun main() {\n\n    println(\"hi\")\n}")

        val document = Ksoup.parse(dispatched.last())
        val block = assertNotNull(document.selectFirst("pre"), "the owner has no code block: ${dispatched.last()}")
        assertEquals(
            "fun main() {\n\n    println(\"hi\")\n}",
            block.text(),
            "the block holds its empty line and its indentation: ${dispatched.last()}",
        )
    }

    @Test
    fun `a block keeps its tabs`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Before</p>", dispatched)

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "kotlin", code = "fun main() {\n\tprintln(\"hi\")\n}")

        val document = Ksoup.parse(dispatched.last())
        val block = assertNotNull(document.selectFirst("pre"), "the owner has no code block: ${dispatched.last()}")
        assertEquals(
            "fun main() {\n\tprintln(\"hi\")\n}",
            block.text(),
            "the block holds its tab: ${dispatched.last()}",
        )
    }

    @Test
    fun `the text of the editor holds the code of the block`() {
        // The text of the editor is what the find bar reads and what the
        // offsets of a search are offsets of. The code of a block is part of
        // the note, so it has to be part of that text — a find bar that could
        // not find a word inside a block would be a find bar that does not find
        // the words of the note.
        val session = session("<p>Before</p>", mutableListOf())

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "kotlin", code = "val x = 1\nval y = 2")

        assertContains(session.text, "val x = 1", message = "the text of the note holds the code: ${session.text}")
        assertContains(session.text, "val y = 2", message = "the text of the note holds the code: ${session.text}")
        assertContains(
            session.text,
            "Before",
            message = "the text of the note holds the text around it: ${session.text}",
        )
    }

    @Test
    fun `a block of windows line endings keeps its lines`() {
        // The library reads the lines of a block as they are and writes them
        // back with the line ending of a unix document: a note that was written
        // on windows keeps its lines, and the ending of a line is not a thing a
        // reader of the note ever sees.
        val dispatched = mutableListOf<String>()
        val session = session("<p>Before</p>", dispatched)

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "kotlin", code = "val x = 1\r\nval y = 2")

        val document = Ksoup.parse(dispatched.last())
        val block = assertNotNull(document.selectFirst("pre"), "the owner has no code block: ${dispatched.last()}")
        assertEquals("val x = 1\nval y = 2", block.text(), "the block holds both of its lines: ${dispatched.last()}")
    }

    @Test
    fun `the markup and the quotes in a block are code`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Before</p>", dispatched)

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "html", code = "<b class=\"x\">&amp;</b>")

        val document = Ksoup.parse(dispatched.last())
        val block = assertNotNull(document.selectFirst("pre"), "the owner has no code block: ${dispatched.last()}")
        assertEquals(
            "<b class=\"x\">&amp;</b>",
            block.text(),
            "the code is the code that was written: ${dispatched.last()}",
        )
        assertEquals(0, document.select("pre b").size, "the code is not markup: ${dispatched.last()}")
    }

    @Test
    fun `the markdown punctuation in a block is code`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Before</p>", dispatched)

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "markdown", code = "# not a heading\n- not a list\n**not bold**")

        val document = Ksoup.parse(dispatched.last())
        val block = assertNotNull(document.selectFirst("pre"), "the owner has no code block: ${dispatched.last()}")
        assertEquals(
            "# not a heading\n- not a list\n**not bold**",
            block.text(),
            "the punctuation is code and not formatting: ${dispatched.last()}",
        )
        assertEquals(0, document.select("h1, ul, strong").size, "the code is not formatting: ${dispatched.last()}")
    }

    @Test
    fun `the backticks in a block are code`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Before</p>", dispatched)

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "kotlin", code = "val s = \"a `b` c\"")

        val document = Ksoup.parse(dispatched.last())
        val block = assertNotNull(document.selectFirst("pre"), "the owner has no code block: ${dispatched.last()}")
        assertEquals("val s = \"a `b` c\"", block.text(), "the backticks are code: ${dispatched.last()}")
    }

    @Test
    fun `a block keeps the text around it`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Before</p><p>After</p>", dispatched)

        session.select(TextRange(6, 6))
        session.insertCodeBlock(language = "kotlin", code = "val x = 1")

        val document = Ksoup.parse(dispatched.last())
        assertEquals(1, document.select("pre").size, "the note has one block: ${dispatched.last()}")
        val paragraphs = document.select("p").map { it.text() }
        assertEquals(
            "Before",
            paragraphs.firstOrNull(),
            "the text before the block is still there: ${dispatched.last()}",
        )
        assertEquals("After", paragraphs.lastOrNull(), "the text after the block is still there: ${dispatched.last()}")
    }

    @Test
    fun `a block is written after the selection it was made at`() {
        // The library writes an insertion after the selection, and the text
        // that was selected is text of the note: a block that took it away
        // would take the words of the note with it.
        val dispatched = mutableListOf<String>()
        val session = session("<p>Before and after</p>", dispatched)

        session.select(TextRange(7, 10))
        session.insertCodeBlock(language = "kotlin", code = "val x = 1")

        val document = Ksoup.parse(dispatched.last())
        assertEquals(1, document.select("pre").size, "the note has one block: ${dispatched.last()}")
        assertContains(
            document.body().text(),
            "Before and",
            message = "the text that was selected is still there: ${dispatched.last()}",
        )
        assertContains(
            document.body().text(),
            "after",
            message = "the text after the block is still there: ${dispatched.last()}",
        )
    }

    @Test
    fun `a block of several lines is one step of the history`() {
        val session = session("<p>Before</p>", mutableListOf())

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "kotlin", code = "val x = 1\nval y = 2")
        val written = session.html

        session.undo()
        assertEquals("<p>Before</p>", session.html, "the undo takes the block away: ${session.html}")

        session.redo()
        assertEquals(written, session.html, "the redo puts the block back: ${session.html}")
    }

    @Test
    fun `an empty block is one step of the history`() {
        val session = session("<p>Before</p>", mutableListOf())

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "kotlin")
        val written = session.html

        session.undo()
        assertEquals("<p>Before</p>", session.html, "the undo takes the block away: ${session.html}")

        session.redo()
        assertEquals(written, session.html, "the redo puts the block back: ${session.html}")
        assertNotNull(Ksoup.parse(session.html).selectFirst("pre"), "the redo brings the block back: ${session.html}")
    }

    @Test
    fun `a block survives the trip through markdown`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Before</p>", dispatched)

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "kotlin", code = "val x = 1\n    val y = 2")
        val written = session.html

        val reloaded = session("<p>Before</p>", mutableListOf())
        reloaded.replaceContent(RichTextCodec.markdownToHtml(RichTextCodec.htmlToMarkdown(written)))

        val document = Ksoup.parse(reloaded.html)
        val block =
            assertNotNull(document.selectFirst("pre code"), "the block is gone after a reload: ${reloaded.html}")
        assertEquals("language-kotlin", block.className())
        assertEquals("Before", document.select("p").last()?.text())
        assertEquals(
            "val x = 1\n    val y = 2",
            block.text(),
            "the block holds its code after a reload: ${reloaded.html}",
        )
    }

    @Test
    fun `code that holds the mark of the insertion keeps every character`() {
        // The code of a block is taken literally. The mark of the insertion is a
        // character of its own, and the code may hold it: a mark found in the code
        // is a mark taken out of the code, and the person loses characters of their
        // own code because of the way the block was inserted.
        val dispatched = mutableListOf<String>()
        val session = session("<p>Before</p>", dispatched)

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "kotlin", code = "before\u200B\u200Bafter")

        val document = Ksoup.parse(dispatched.last())
        val block = assertNotNull(document.selectFirst("pre"), "the owner has no code block: ${dispatched.last()}")
        assertEquals(
            "before\u200B\u200Bafter",
            block.text(),
            "the block holds every character of the code that was written: ${dispatched.last()}",
        )
    }

    @Test
    fun `code that starts with the mark of the insertion keeps every character`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Before</p>", dispatched)

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "kotlin", code = "\u200B\u200Bval x = 1")

        val document = Ksoup.parse(dispatched.last())
        val block = assertNotNull(document.selectFirst("pre"), "the owner has no code block: ${dispatched.last()}")
        assertEquals(
            "\u200B\u200Bval x = 1",
            block.text(),
            "the block holds every character of the code that was written: ${dispatched.last()}",
        )
    }

    @Test
    fun `code that holds several marks keeps every character`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Before</p>", dispatched)

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "kotlin", code = "a\u200B\u200Bb\u200B\u200Bc\u200B\u200Bd")

        val document = Ksoup.parse(dispatched.last())
        val block = assertNotNull(document.selectFirst("pre"), "the owner has no code block: ${dispatched.last()}")
        assertEquals(
            "a\u200B\u200Bb\u200B\u200Bc\u200B\u200Bd",
            block.text(),
            "the block holds every character of the code that was written: ${dispatched.last()}",
        )
    }

    @Test
    fun `code that holds the mark between other characters keeps every character`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Before</p>", dispatched)

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "kotlin", code = "\u200Bbefore\u200B\u200Bafter\u200B")

        val document = Ksoup.parse(dispatched.last())
        val block = assertNotNull(document.selectFirst("pre"), "the owner has no code block: ${dispatched.last()}")
        assertEquals(
            "\u200Bbefore\u200B\u200Bafter\u200B",
            block.text(),
            "the block holds every character of the code that was written: ${dispatched.last()}",
        )
    }

    @Test
    fun `a block with the mark of the insertion in its code keeps the text around it`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Before</p><p>After</p>", dispatched)

        session.select(TextRange(6, 6))
        session.insertCodeBlock(language = "kotlin", code = "a\u200B\u200Bb")

        val document = Ksoup.parse(dispatched.last())
        assertEquals(1, document.select("pre").size, "the note has one block: ${dispatched.last()}")
        val paragraphs = document.select("p").map { it.text() }
        assertEquals(
            "Before",
            paragraphs.firstOrNull(),
            "the text before the block is still there: ${dispatched.last()}",
        )
        assertEquals("After", paragraphs.lastOrNull(), "the text after the block is still there: ${dispatched.last()}")
    }

    @Test
    fun `the caret goes to the end of the code that holds the mark of the insertion`() {
        val session = session("<p>Before</p>", mutableListOf())

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "kotlin", code = "val x = 1\u200B\u200B")

        assertEquals(
            "val x = 1\u200B\u200B Before",
            session.text,
            "the block is the first thing in the note: ${session.text}",
        )
        assertEquals(
            11,
            session.selection.min,
            "the caret is at the end of the code, inside the block: ${session.text}",
        )
    }

    @Test
    fun `nothing of the insertion is left in the document when the code holds the mark`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Before</p>", dispatched)

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "kotlin", code = "a\u200B\u200Bb")

        // The mark of the code is the only mark in the text: the mark of the
        // insertion is taken out of the document, and the mark of the code is
        // left where the code was.
        assertEquals(
            "a\u200B\u200Bb Before",
            session.text,
            "only the mark of the code is left in the text: ${session.text}",
        )
        assertEquals(
            2,
            dispatched.last().count { it == '\u200B' },
            "only the mark of the code is left in the document: ${dispatched.last()}",
        )
    }

    @Test
    fun `the undo and the redo keep the code that holds the mark of the insertion`() {
        val session = session("<p>Before</p>", mutableListOf())
        val before = session.html

        session.select(TextRange(0, 0))
        session.insertCodeBlock(language = "kotlin", code = "a\u200B\u200Bb")
        val written = session.html

        session.undo()
        assertEquals(before, session.html, "the undo takes the document back to what it was: ${session.html}")

        session.redo()
        assertEquals(written, session.html, "the redo puts the block back as it was: ${session.html}")
        assertEquals(
            "a\u200B\u200Bb",
            Ksoup.parse(session.html).selectFirst("pre")?.text(),
            "the code is the code that was written: ${session.html}",
        )
    }

    @Test
    fun `insertion preserves adjacent markers and selected text at every position`() {
        val original = "left\u200B\u200Bmiddle\u200Bright"
        val code = "\u200B\u200Bcode\u200B\u200B"
        val ranges =
            listOf(
                TextRange(0),
                TextRange(4),
                TextRange(6),
                TextRange(4, 6),
                TextRange(6, 4),
                TextRange(12),
                TextRange(original.length),
            )

        for (range in ranges) {
            val session = session("<p>$original</p>", mutableListOf())
            val before = session.html
            assertEquals(original, session.text)
            session.select(range)
            session.insertCodeBlock("kotlin", code)

            val body = Ksoup.parse(session.html).body()
            assertEquals(code, body.selectFirst("pre")?.text(), "selection $range")
            // The insertion leaves a paragraph after the block for continued typing.
            val paragraphs = body.select("p").map { it.wholeText() }.filterNot { it == "\n" }
            assertEquals(original, paragraphs.joinToString(""), "selection $range")
            assertEquals((original + code).count { it == '\u200B' }, session.text.count { it == '\u200B' })
            assertEquals(code, session.text.substring(session.selection.min - code.length, session.selection.min))
            session.undo()
            assertEquals(before, session.html)
            assertEquals(range, session.selection)
        }
    }

    @Test
    fun `insertion preserves markers in existing code blocks before and after the caret`() {
        val existing = "\u200B\u200Bexisting\u200B\u200B"
        val code = "\u200B\u200B\u200Bnew\u200B"
        val session =
            session("<pre><code>$existing</code></pre><p>middle</p><pre><code>$existing</code></pre>", mutableListOf())
        val caret = session.text.indexOf("middle") + 3
        session.select(TextRange(caret))
        session.insertCodeBlock("kotlin", code)

        val body = Ksoup.parse(session.html).body()
        assertEquals(listOf(existing, code, existing), body.select("pre").map { it.text() })
        assertEquals("middle", body.select("p").joinToString("") { it.text() })
        assertEquals(code, session.text.substring(session.selection.min - code.length, session.selection.min))
    }

    @Test
    fun `inserting another block at the end of code preserves both languages and undo selection`() {
        val session = session("<p><b>roadmap</b></p>", mutableListOf())
        session.select(TextRange(session.text.length))
        session.insertCodeBlock("kotlin", "roadmapOne")
        val before = session.html
        val selection = session.selection

        session.insertCodeBlock("java", "roadmapTwo")

        val blocks = Ksoup.parse(session.html).select("pre code")
        assertEquals(listOf("language-kotlin", "language-java"), blocks.map { it.className() })
        assertEquals(listOf("roadmapOne", "roadmapTwo"), blocks.map { it.text() })
        assertEquals("roadmap", Ksoup.parse(session.html).selectFirst("b")?.text())
        session.undo()
        assertEquals(before, session.html)
        assertEquals(selection, session.selection)
    }

    @Test
    fun `another block can be inserted after imported code with or without following text`() {
        for (suffix in listOf("", "<p>After</p>")) {
            val html = "<p>Before</p><pre><code class=\"language-kotlin\">first</code></pre>$suffix"
            val dispatched = mutableListOf<String>()
            val session = session(html, dispatched)
            session.replaceContent(html)
            assertTrue(dispatched.isEmpty())
            val before = session.html
            session.select(TextRange(session.text.indexOf("first") + "first".length))
            session.insertCodeBlock("java", "second")

            val body = Ksoup.parse(session.html).body()
            assertEquals(listOf("language-kotlin", "language-java"), body.select("pre code").map { it.className() })
            assertEquals(listOf("first", "second"), body.select("pre").map { it.text() })
            assertEquals(
                if (suffix.isEmpty()) listOf("Before") else listOf("Before", "After"),
                body.select("p").map { it.text() }.filter { it.isNotEmpty() },
            )
            session.undo()
            assertEquals(before, session.html)
        }
    }

    @Test
    fun `an empty document can hold and reopen an empty code block`() {
        val session = session("", mutableListOf())
        session.insertCodeBlock("kotlin")

        assertEquals(TextRange(0), session.selection)
        val reopened = session(session.html, mutableListOf())
        val code = assertNotNull(Ksoup.parse(reopened.html).selectFirst("pre code"))
        assertEquals("", code.text())
        assertEquals("language-kotlin", code.className())
        assertFalse(reopened.text.contains('\u200B'))
    }

    @Test
    fun `each offered language survives insertion into an empty document and reopening`() {
        for (language in CodeBlockLanguages.names) {
            val session = session("", mutableListOf())
            session.insertCodeBlock(language, "example")
            val reopened = session(session.html, mutableListOf())
            val code = assertNotNull(Ksoup.parse(reopened.html).selectFirst("pre code"))
            assertEquals("example", code.text())
            assertEquals(if (language.isEmpty()) "" else "language-$language", code.className())
        }
    }

    /** A session over a document with [html], dispatching every change to [dispatched]. */
    private fun session(
        html: String,
        dispatched: MutableList<String>,
    ): EditorSession = EditorSession.over(html) { dispatched += it }
}
