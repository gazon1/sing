package com.singularity.todo.core.ui.rich

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import com.mohamedrejeb.richeditor.annotation.ExperimentalRichTextApi
import com.mohamedrejeb.richeditor.document.RichTextBlockType
import com.mohamedrejeb.richeditor.highlight.CodeLanguage
import com.mohamedrejeb.richeditor.model.HeadingStyle
import com.mohamedrejeb.richeditor.model.RichTextHighlight
import com.mohamedrejeb.richeditor.model.RichTextState
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * One editing session over one rich-text document.
 *
 * The session is the only thing a feature holds: the library's mutable state stays
 * inside this class, so a feature cannot inspect it, hand it to another surface or
 * read the document's HTML in the library's own terms. What the feature owns — the
 * document, the save, the draft, the navigation — stays outside.
 *
 * ## How the state is kept out of reach
 *
 * The library's state is a **private** property of this class. It is handed to the
 * editor widget and to nothing else: there is no accessor, no getter and no
 * property that returns it, so no caller — in this module or in any other — can
 * read the document as a library object or write to it as one.
 *
 * The constructor is private, and the one way in is named: it takes the HTML a
 * document starts from. A caller never names the library's type — not a feature,
 * not a test — so the document's state cannot be obtained, inspected or replaced
 * from outside this class. The architecture gate (`RichTextVendorBoundaryTest`)
 * says the same thing about the package: the library's name does not appear
 * outside the adapter.
 *
 * @param richTextState the library's state. Private: only this class and the
 *   surfaces it draws with ever see it.
 * @param onHtmlChange called with the document's HTML whenever the user changes it.
 */
@Stable
class EditorSession private constructor(
    private val richTextState: RichTextState,
    private val onHtmlChange: (String) -> Unit,
) {
    /**
     * The HTML the document holds, as the editor renders it.
     *
     * The library normalises what it is given, so this is not always the string that
     * was loaded — it is the string the editor shows.
     */
    val html: String get() = richTextState.toHtml()

    /** True when the document holds no text at all. */
    val isEmpty: Boolean get() = richTextState.annotatedString.text.isEmpty()

    /**
     * The document's text, as the editor renders it.
     *
     * A feature that has to find words in the document — a find-in-note bar —
     * needs the text and the offsets in it, and the offsets of the rendered text
     * are the offsets the editor draws. The HTML is the document's shape; this is
     * its words.
     */
    val text: String get() = richTextState.annotatedString.text

    /** True when the editor has something to undo. */
    val canUndo: Boolean get() = richTextState.history.canUndo

    /** True when the editor has something to redo. */
    val canRedo: Boolean get() = richTextState.history.canRedo

    /**
     * The HTML the session was last at.
     *
     * Every dispatch is compared against it, so the load itself is never echoed back
     * as an edit, and an external replacement moves it with the content.
     */
    private var baseline: String = richTextState.toHtml()

    /**
     * Replaces the content with content that came from outside.
     *
     * The editor owns its content, so a rewrite from another screen, another device
     * or a proposal reaches the editor only as a request to take the new content. The
     * baseline moves with it: the new content is what the upstream already holds, so
     * dispatching it back would be an echo, not an edit.
     *
     * The history goes with it. The text that was there before the rewrite is not
     * the user's edit, and undoing their way back to it would put a document that
     * the upstream has already replaced back in front of them — a document nobody
     * asked for, and one the next keystroke would then dispatch. The replacement is
     * a new document as far as the history is concerned, and it starts one.
     */
    fun replaceContent(html: String) {
        RichTextEditorPolicy.loadHtml(richTextState, html)
        richTextState.history.clear()
        baseline = richTextState.toHtml()
        // The highlights were ranges in the text that was there before. The text
        // is a different one now, and a range that meant one thing means another
        // thing — so they leave with it. The feature that drew them draws them
        // again over the new text, if it wants them there.
        clearHighlights()
    }

    /**
     * Dispatches the current HTML now, if it differs from the baseline.
     *
     * The dispatch of an edit is observed, so it lands a beat after the edit. A save
     * or a close issued in the same frame as the last keystroke would write the text
     * from before it — this is the call that closes that gap. It is a no-op when the
     * dispatch has already happened.
     */
    fun flush() {
        val html = richTextState.toHtml()
        if (html != baseline) {
            baseline = html
            onHtmlChange(html)
        }
    }

    /** Moves the caret, or selects a range. */
    fun select(range: TextRange) {
        richTextState.selection = range
    }

    /**
     * Where the caret is, or what is selected.
     *
     * The range is the person's: the formatting bar reads it to say what the
     * text under the caret is, and a caller reads it to know that nothing but
     * the person moved it.
     */
    val selection: TextRange get() = richTextState.selection

    /** Applies a formatting action and dispatches the result. */
    fun apply(action: EditorAction) {
        richTextState.apply(action)
        flush()
    }

    /**
     * Takes the document back one step.
     *
     * The owner is told about the step here and not only through the observation.
     * A history step rewrites the document from a snapshot the library kept, not
     * through the input the person typed — and the observation of the document is
     * woken by the input pipeline, so a step that nobody can see is a step the
     * owner never hears about. The flush is a no-op when there was nothing to take
     * back, and a no-op when the document is already where it was.
     */
    fun undo() {
        richTextState.history.undo()
        flush()
    }

    /** Takes the document forward one step, and tells the owner about it. */
    fun redo() {
        richTextState.history.redo()
        flush()
    }

    /**
     * Puts a link into the document.
     *
     * The library's own link insertion refuses a collapsed selection, so the link
     * text is written at the caret first and the link is applied to the range that
     * text occupies. A selection keeps the library's behaviour: when it is already a
     * link the library's [RichTextState.updateLink] replaces the address and keeps
     * the visible text; otherwise the selected text becomes the link.
     *
     * @param url the address the link points at.
     * @param text the text the link shows.
     */
    fun insertLink(
        url: String,
        text: String,
    ) {
        if (!richTextState.selection.collapsed) {
            if (richTextState.isLink) {
                richTextState.updateLink(url = url)
            } else {
                richTextState.addLinkToSelection(url = url)
            }
        } else {
            val caret = richTextState.selection.min
            richTextState.addTextAfterSelection(text)
            richTextState.addLinkToTextRange(url, TextRange(caret, caret + text.length))
        }
        flush()
    }

    /**
     * Inserts a block of code at the caret.
     *
     * A code block is a block of its own, not a span over the text: it holds
     * several lines, keeps them as they are, and is written to the document as a
     * `<pre>` with the language in the class of the code inside it. The HTML is
     * the document's own shape, so the code travels through the same path as any
     * other content and comes back out of the document unchanged.
     *
     * @param language the language the block is written in, or null for a block
     *   with no language of its own.
     * @param code the text of the block. It is taken literally: the markup
     *   characters in it are code, not markup.
     */
    @OptIn(ExperimentalRichTextApi::class)
    fun insertCodeBlock(
        language: String? = null,
        code: String = "",
    ) {
        // The name the app offers is the name the library reads: a name the
        // library does not know would be a block whose code is never coloured,
        // and the block would still claim a language it does not have.
        val known = language?.let { CodeLanguage.fromName(it)?.name }
        val caret = codeBlockInsertionCaret()
        // The mark of the insertion is computed for this insertion: it is a run of
        // characters that is in neither the document nor the code, so it is found
        // once and only once — and the code of the block keeps every character of
        // its own, a mark of the user's code included.
        val marker = codeBlockMarker(text = richTextState.annotatedString.text, caret = caret, code = code)

        richTextState.history.group {
            if (caret != richTextState.selection.max) {
                select(TextRange(caret))
            }
            // The block goes in with a mark of its own, in the paragraph that
            // follows it. The mark is taken out again, and that taking out is
            // the one edit of this change that the library's history records —
            // which is what makes the whole block one step of undo.
            //
            // The mark is not in the code. The library takes a block away when
            // its last character is deleted, and a block emptied at the very top
            // of the document is turned into an ordinary paragraph besides: a
            // mark inside the code would take the block with it when the code
            // was empty, and an empty block is the block a person asks for
            // before they type the code into it.
            //
            // The paragraph that holds the mark is the paragraph that follows
            // the block — the one the library needs for the insertion to be a
            // pair and not a merge into the text around it. It carries the text
            // that was after the caret, so the mark sits at the start of it and
            // the text around the block stays where it was.
            richTextState.insertHtmlAfterSelection(
                codeBlockHtml(language = known, code = code) + markerParagraph(marker),
            )

            // The mark of the insertion is the first characters of the paragraph
            // that follows the block: the paragraphs of a document are separated
            // by a single space, so the character before the mark is the end of
            // the code, and that is where the caret belongs — at the end of the
            // code, inside the block.
            val markerAt = richTextState.annotatedString.text.indexOf(marker, caret)
            if (markerAt >= 0) {
                val codeEnd = (markerAt - 1).coerceAtLeast(0)
                richTextState.removeTextRange(TextRange(markerAt, markerAt + marker.length))
                select(TextRange(codeEnd))
            }
        }

        flush()
    }

    /**
     * At the end of a code block followed by an ordinary paragraph, insert into
     * that paragraph. The library otherwise absorbs the new HTML into the
     * preceding code block and discards the new block's language.
     */
    @OptIn(ExperimentalRichTextApi::class)
    private fun codeBlockInsertionCaret(): Int {
        val caret = selection.max
        if (caret !in text.indices || text[caret] != ' ') return caret

        if (caret == text.lastIndex) {
            val blocks = richTextState.toRichTextDocument().blocks
            val trailing = blocks.lastOrNull()
            val previous = blocks.getOrNull(blocks.lastIndex - 1)
            return if (trailing?.type == RichTextBlockType.Paragraph &&
                trailing.text.isEmpty() &&
                previous?.type is RichTextBlockType.CodeBlock
            ) {
                caret + 1
            } else {
                caret
            }
        }

        val before =
            if (caret > 0) {
                richTextState.toRichTextDocument(TextRange(caret - 1, caret)).blocks.lastOrNull()
            } else {
                null
            }
        if (before?.type !is RichTextBlockType.CodeBlock) return caret

        // The rendered text uses a space for each paragraph separator. A
        // literal space inside the code has text in the projection too.
        val separator = richTextState.toRichTextDocument(TextRange(caret, caret + 1)).blocks.singleOrNull()
        val after = richTextState.toRichTextDocument(TextRange(caret + 1, caret + 2)).blocks.firstOrNull()
        return if (separator?.text == "" && after?.type == RichTextBlockType.Paragraph) caret + 1 else caret
    }

    /**
     * Draws the given ranges over the document, without changing it.
     *
     * A highlight is presentation: it is drawn over the text and it is not part
     * of the document. The HTML the owner holds does not change, the Markdown
     * projection does not change, the history does not grow a step, and the
     * owner is not told about anything — a highlight is not an edit.
     *
     * The ranges are offsets in [text]. A range that reaches past the end of the
     * text is drawn as far as the text goes, and one that is empty is not drawn
     * at all: the editor draws what is left of a range, and it never draws past
     * the text.
     *
     * @param highlights the ranges to draw over, in the order they are drawn.
     */
    @OptIn(ExperimentalRichTextApi::class)
    fun setHighlights(highlights: List<EditorHighlight>) {
        richTextState.highlights =
            highlights.map { highlight ->
                RichTextHighlight(highlight.range, SpanStyle(background = highlight.color))
            }
    }

    /** Removes every highlight, leaving the document as it was. */
    @OptIn(ExperimentalRichTextApi::class)
    fun clearHighlights() {
        richTextState.highlights = emptyList()
    }

    /**
     * The highlights that are drawn over the document right now.
     *
     * These are the app's own highlights — a range and the colour it is drawn
     * in — and not the library's: the library's type never leaves this class.
     * They are read-only: the drawing of them is the session's business, and a
     * caller that wants ranges over the document says so with [setHighlights].
     *
     * A caller that owns a search reads this to know what the search is
     * drawing: the matches of a search are ranges over the text, and a range
     * that outlived the text it was found in is a range over the wrong words.
     */
    @OptIn(ExperimentalRichTextApi::class)
    val highlights: List<EditorHighlight>
        get() = richTextState.highlights.map { EditorHighlight(it.range, it.style.background) }

    /**
     * Whether a toolbar action is active on the current selection.
     *
     * The toolbar asks the session, not the library: the answer is a fact about the
     * document, and the document is the session's business.
     */
    internal fun isActive(action: EditorAction): Boolean = richTextState.isActive(action)

    /** Whether the current selection sits on a link — the toolbar's "remove link". */
    internal val isLink: Boolean get() = richTextState.isLink

    /**
     * What the observation watches: the document's state, and the HTML it holds.
     *
     * The two are not the same thing, and the difference decides whether a change
     * is seen at all. The library's HTML serialiser reads the document's paragraph
     * model in place, so the HTML it returns changes without any snapshot state
     * changing — a flow that watched the HTML would sleep through every keystroke.
     *
     * The observation therefore reads the document's *observable* state — the parts
     * of it the library keeps in a snapshot state, and therefore announces:
     *
     * - the annotated string, which carries the text and the span styles, and is
     *   rewritten by every change to the text;
     * - the paragraph style at the caret, which is what an alignment changes;
     * - the heading, the list flags and the link flag at the caret, which is what a
     *   heading, a list and a link change.
     *
     * Together they cover every kind of change the editor makes: a keystroke, a
     * span style, an alignment, a list, a heading, a link. The HTML rides along as
     * the payload, but it is the *signal* that matters — a flow that watched the
     * HTML alone would sleep through every keystroke, and a flow that watched the
     * text alone would miss every change that leaves the text alone.
     *
     * The value that is dispatched is the HTML, and the session dispatches the same
     * HTML only once.
     */
    internal val observation: EditorObservation
        get() =
            EditorObservation(
                document = richTextState.annotatedString,
                paragraphStyle = richTextState.currentParagraphStyle,
                heading = richTextState.currentHeadingStyle,
                unorderedList = richTextState.isUnorderedList,
                orderedList = richTextState.isOrderedList,
                link = richTextState.isLink,
                html = richTextState.toHtml(),
            )

    /**
     * Dispatches every change of the document to the owner, as it happens.
     *
     * This is the one path a change takes out of the editor: the document is
     * watched, and every change is flushed to the owner. The composable below
     * runs it for the screen, and the adapter's own tests run it for the
     * session — so both of them exercise the same observation, and a test
     * cannot pass while the screen's path is broken.
     *
     * The flow watches the session's [observation] and dispatches the document's
     * HTML. There is no "skip the first emission" guard: the first emission is
     * the loaded content, and [flush] compares it against the loaded baseline,
     * so it dispatches nothing. A positional guard (`drop(1)`) would be wrong here —
     * an edit made before the flow's first emission is a real edit, and dropping
     * the first emission drops it with the phantom.
     */
    internal suspend fun dispatchEveryChange() {
        snapshotFlow { observation }
            .distinctUntilChanged()
            .collect { flush() }
    }

    /**
     * The editable surface, drawn over the document this session owns.
     *
     * The state is handed to the widget here and to nowhere else, which is what
     * keeps it out of a caller's hands.
     */
    @Composable
    internal fun EditorContent(
        modifier: Modifier = Modifier,
        readOnly: Boolean = false,
        placeholder: @Composable () -> Unit = {},
        containerColor: Color = Color.Unspecified,
    ) {
        RichTextEditorSurface(
            state = richTextState,
            modifier = modifier,
            readOnly = readOnly,
            placeholder = placeholder,
            containerColor = containerColor,
        )
    }

    /** The editable surface without a container, in the caller's own text style. */
    @Composable
    internal fun EditorFieldContent(
        modifier: Modifier = Modifier,
        textStyle: TextStyle? = null,
        cursorBrush: Brush? = null,
        decorationBox: @Composable (innerTextField: @Composable () -> Unit) -> Unit,
    ) {
        RichTextEditorFieldSurface(
            state = richTextState,
            modifier = modifier,
            textStyle = textStyle,
            cursorBrush = cursorBrush,
            decorationBox = decorationBox,
        )
    }

    internal companion object {
        /**
         * A session over a document that starts at [initialHtml].
         *
         * This is how a runtime creates a session: the caller names HTML and a
         * callback, and never the library.
         */
        fun over(
            initialHtml: String,
            onHtmlChange: (String) -> Unit,
        ): EditorSession =
            EditorSession(
                RichTextEditorPolicy.createState(initialHtml),
                onHtmlChange,
            )
    }
}

/**
 * A range of the document drawn over, without changing it.
 *
 * @param range the offsets of the range, in the session's [EditorSession.text].
 * @param color the colour the range is drawn in.
 */
data class EditorHighlight(val range: TextRange, val color: Color)

/**
 * The HTML of a code block, in the shape the document keeps it in.
 *
 * The language is in the class of the code inside the block, the way the
 * document's own writer writes it, and the code is escaped: the markup
 * characters in a block of code are code.
 */
private fun codeBlockHtml(
    language: String?,
    code: String,
): String {
    val languageClass =
        language?.takeIf { it.isNotBlank() }?.let { " class=\"language-${it.escapeHtmlAttribute()}\"" }.orEmpty()
    return "<pre><code$languageClass>${code.escapeHtmlText()}</code></pre>"
}

/**
 * The paragraph that holds the mark of a block of code that is being inserted.
 *
 * The mark is a character in the paragraph that follows the block, and it is
 * taken out of the document again as soon as the block is in. It is not in the
 * code: the library takes a block away when its last character is deleted, so a
 * mark inside the code would take an empty block with it — and an empty block
 * is the block a person asks for before they type the code into it.
 *
 * The paragraph is also the paragraph the insertion needs: the library inserts
 * HTML by reading it into paragraphs and putting those paragraphs between the
 * two halves of the paragraph the caret was in, and an insertion of a single
 * paragraph is merged into the text around it. The code of a block inserted on
 * its own would end up in the paragraph as plain text, and the block would not
 * be a block. The paragraph that holds the mark carries the text that was after
 * the caret, so it does not show up in the document as an extra empty
 * paragraph — except at the end of a note, where an empty paragraph after the
 * block is what lets the person carry on writing below the block.
 *
 * @param marker the mark itself — see [codeBlockMarker].
 */
private fun markerParagraph(marker: String): String = "<p>$marker</p>"

/**
 * The character the mark of an insertion is made of.
 *
 * It is a character that is not a word and not a space, so it does not change
 * the words of the note and it does not change the shape of the document.
 */
private const val MARKER_CHARACTER = '\u200B'

/**
 * The shortest mark of an insertion.
 *
 * A mark of one character would be found in the code of the block before it is
 * found in the paragraph that holds it: the code is taken literally, so it may
 * hold a character of its own.
 */
private const val MARKER_MINIMUM_LENGTH = 2

/**
 * The mark that says where the code of a block that is being inserted ends.
 *
 * The mark is in the document for as long as it takes to find it and to take it
 * out again, and it does three jobs at once. It says where the code ends, so
 * the caret can go there — inside the block, at the end of the code. It is the
 * one edit of the insertion the library's history records, so the block is one
 * step of undo and one step of redo. And it is found once and only once.
 *
 * That last job is the reason the mark is computed instead of fixed. A fixed
 * mark is a guess: the code of a block is the code the person wrote, and it may
 * hold the mark of the insertion itself — a fixed mark found in the code is a
 * mark taken out of the code, and the person loses characters of their own code
 * because of the way the block was inserted. So the mark is a run of characters
 * long enough to be in neither the document nor the code, and the code is never
 * changed to make room for it.
 *
 * @param text the text of the document the block goes into.
 * @param caret where in that text the block goes in.
 * @param code the code of the block.
 */
private fun codeBlockMarker(
    text: String,
    caret: Int,
    code: String,
): String {
    // The text before the caret and the code of the block are neighbours in the
    // document that is being made, so a run of mark characters may reach from one
    // into the other.
    val before = text.take(caret.coerceIn(0, text.length))
    val longest = maxOf(longestMarkRun(before + code), longestMarkRun(text))
    return MARKER_CHARACTER.toString().repeat(maxOf(MARKER_MINIMUM_LENGTH, longest + 1))
}

/** The longest run of the mark's character in [text]. */
private fun longestMarkRun(text: String): Int {
    var longest = 0
    var current = 0
    for (character in text) {
        current = if (character == MARKER_CHARACTER) current + 1 else 0
        if (current > longest) longest = current
    }
    return longest
}

/** Escapes the characters that would otherwise be markup inside a code block. */
private fun String.escapeHtmlText(): String =
    replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

/** Escapes the characters that would break out of an attribute's value. */
private fun String.escapeHtmlAttribute(): String =
    replace("&", "&amp;")
        .replace("\"", "&quot;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

/**
 * What the session's observation watches.
 *
 * @param document the document's text with its span styles — the library's
 *   observable document state.
 * @param paragraphStyle the paragraph style at the caret — what an alignment
 *   changes.
 * @param heading the heading at the caret — what a heading changes.
 * @param unorderedList whether the caret sits in an unordered list.
 * @param orderedList whether the caret sits in an ordered list.
 * @param link whether the selection sits on a link.
 * @param html the document's HTML — what the owner is given.
 */
internal data class EditorObservation(
    val document: AnnotatedString,
    val paragraphStyle: ParagraphStyle,
    val heading: HeadingStyle,
    val unorderedList: Boolean,
    val orderedList: Boolean,
    val link: Boolean,
    val html: String,
)

/**
 * Creates the editing session for one document.
 *
 * The session is keyed to the document's identity: a different key is a different
 * document, and it gets a fresh mutable state and a fresh history. The callback is
 * read through [rememberUpdatedState], so a caller that hands over a new lambda does
 * not get a new session — the selection and the history stay where they were.
 *
 * The loaded content is the baseline, so the load is never dispatched as an edit.
 * The document is observed, and every change is dispatched as it happens — including
 * a change that leaves the text alone, such as an alignment.
 *
 * ```kotlin
 * val session = rememberRichTextSession(key = noteId, initialHtml = bodyHtml) { html ->
 *     viewModel.onIntent(NotesEditorIntent.EditBody(html))
 * }
 *
 * // A rewrite from outside the editor takes the content the editor shows:
 * LaunchedEffect(bodyRevision) { session.replaceContent(bodyHtml) }
 *
 * // A save in the same frame as the last keystroke writes the text the user sees:
 * session.flush()
 * ```
 *
 * @param key the document's identity — a note id, a task id.
 * @param initialHtml the content the document starts from.
 * @param onHtmlChange called with the document's HTML on every change.
 */
@Composable
fun rememberRichTextSession(
    key: String,
    initialHtml: String,
    onHtmlChange: (String) -> Unit,
): EditorSession {
    val onHtmlChangeState = rememberUpdatedState(onHtmlChange)

    val session =
        remember(key) {
            EditorSession.over(initialHtml) { html -> onHtmlChangeState.value(html) }
        }

    // Every change is dispatched as it happens.
    //
    // The editor's text lives *inside* the state object, and the state object is the
    // same instance for the whole session — it has identity equality, so a
    // `LaunchedEffect` keyed on it starts once and never restarts. The effect has to
    // *read* the state to see the change: `snapshotFlow` re-emits whenever what it
    // reads changes.
    //
    // What it watches is the document's observable state, and what it dispatches is
    // the document's HTML. The state is what says "the document changed": the
    // library announces a change by rewriting the parts of the document it keeps in
    // a snapshot state — the annotated string for the text, the paragraph style for
    // an alignment, the heading, the list flags and the link flag for the rest —
    // while its HTML serialiser reads the document's model in place, so the HTML can
    // change without any snapshot state changing. A flow that watched the HTML alone
    // would never be woken up, and one that watched the text alone would miss every
    // change that leaves the text alone.
    LaunchedEffect(key, session) { session.dispatchEveryChange() }

    return session
}
