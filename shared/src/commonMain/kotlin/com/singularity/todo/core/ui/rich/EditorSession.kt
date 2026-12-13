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
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import com.mohamedrejeb.richeditor.model.HeadingStyle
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
 * The constructor is private, and the two ways in are named: one takes the HTML a
 * document starts from, the other takes a state the caller built. The second is
 * the adapter's own test seam — a test holds the document, so that it can edit it
 * the way a keystroke does — and it is the one place where a caller names the
 * library's type. Production code cannot: the architecture gate
 * (`RichTextVendorBoundaryTest`) forbids the library's name outside this package,
 * and a caller that cannot name the type cannot build the state that the second way
 * in needs. The two rules together say what the boundary says: production feature
 * code cannot obtain, inspect or replace the document's state.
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
        richTextState.setHtml(html)
        richTextState.history.clear()
        baseline = richTextState.toHtml()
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

    /** Applies a formatting action and dispatches the result. */
    fun apply(action: EditorAction) {
        richTextState.apply(action)
        flush()
    }

    /** Takes the document back one step. */
    fun undo() {
        richTextState.history.undo()
    }

    /** Takes the document forward one step. */
    fun redo() {
        richTextState.history.redo()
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
        ): EditorSession = EditorSession(RichTextState().also { it.setHtml(initialHtml) }, onHtmlChange)

        /**
         * A session over a state the caller built.
         *
         * The adapter's own tests need it: they hold the document, so that they can
         * edit it the way a keystroke does, and watch what the session does with it.
         * Production code has no reason to build the state itself — the gate says
         * so, and the state is the adapter's business.
         */
        fun over(
            state: RichTextState,
            onHtmlChange: (String) -> Unit,
        ): EditorSession = EditorSession(state, onHtmlChange)
    }
}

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
