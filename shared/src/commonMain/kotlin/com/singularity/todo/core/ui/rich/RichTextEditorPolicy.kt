package com.singularity.todo.core.ui.rich

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import com.mohamedrejeb.richeditor.annotation.ExperimentalRichTextApi
import com.mohamedrejeb.richeditor.document.RichTextBlockType
import com.mohamedrejeb.richeditor.highlight.CodeBlockColors
import com.mohamedrejeb.richeditor.model.RichTextFeature
import com.mohamedrejeb.richeditor.model.RichTextState

/**
 * The application's configuration of the editor library.
 *
 * The library grew a configuration surface of its own in 1.3 — a selection policy,
 * auto-linking, typing shortcuts, a set of supported features and the appearance of
 * headings, list markers and code blocks. Every one of those is a decision about how
 * the app behaves, and a decision that belongs to one place.
 *
 * If the features set them one by one, the Notes editor and the Task description
 * would drift apart, and the drift would be invisible until two notes disagreed
 * about what a typed `- ` means. So the policy lives here, in the adapter, and a
 * feature never names the library's configuration type: the feature asks the
 * adapter for an editor and gets the app's editor.
 *
 * ## The decisions, and why
 *
 * - **`preserveSelectionOnFocusLoss` is on.** The formatting bar is a row of
 *   buttons, and a button that takes the focus makes the Compose text field
 *   collapse the selection. A toolbar that cannot see the selection cannot say
 *   whether the text under the caret is bold, and a bold button that turns the
 *   formatting off is worse than one that says nothing. The editor keeps the
 *   range while it is unfocused, and the toolbar reads it.
 * - **`autoLinkEnabled` is on.** A pasted address that stays a word is a small
 *   annoyance the user has to fix by hand. The library links only `http://`,
 *   `https://` and `www.`, so the app's own `note://` and `task://` links are
 *   never touched by it: those stay app-owned, and the app routes them.
 * - **the typing shortcuts are off.** A typed `- `, `# ` or `**bold**` would
 *   change the text under the caret without the user asking for a format, and a
 *   note that says `2 * 3 = 6` would come back as `2 3 = 6`. The shortcuts are a
 *   feature of the library, not of this app, and a hidden transformation of what
 *   the user typed is not one the app wants.
 * - **the supported features are the library's own.** The set decides what may
 *   enter the editor — from a load, an import or a paste — and a narrower set
 *   would silently strip formatting that is already in a stored note. There is
 *   no inventory that proves such a set is safe, so the set stays open.
 * - **the headings and the list markers keep the library's shapes and the
 *   app's colours.** The library draws a heading in a size of its own and in
 *   no colour at all, so a heading takes the colour of the theme it is drawn
 *   in; a list marker takes the colour of the text it marks. The app therefore
 *   sets no heading style and no marker style of its own: the typography is
 *   the library's, the colour is the app's, and the document says the same
 *   thing either way.
 */
internal object RichTextEditorPolicy {
    /** Creates the configured state used by every editable and read-only surface. */
    fun createState(html: String): RichTextState =
        RichTextState().also { state ->
            apply(state)
            loadHtml(state, html)
        }

    /**
     * Code brings a following paragraph with it when inserted. Give imported
     * code-ending documents the same paragraph so continuing after the code
     * does not append to the block itself.
     */
    @OptIn(ExperimentalRichTextApi::class)
    fun loadHtml(
        state: RichTextState,
        html: String,
    ) {
        state.setHtml(html)
        if (state
                .toRichTextDocument()
                .blocks
                .lastOrNull()
                ?.type is RichTextBlockType.CodeBlock
        ) {
            state.setHtml(state.toHtml() + "<p><br></p>")
        }
    }

    /**
     * Applies the app's policy to [state].
     *
     * The state is configured before it holds anything: a policy that rewrote the
     * document would be a change of the document, and the session would hear
     * about it as an edit.
     */
    @OptIn(ExperimentalRichTextApi::class)
    fun apply(state: RichTextState) {
        state.config.preserveSelectionOnFocusLoss = true
        state.config.autoLinkEnabled = true
        state.config.listTypingShortcutsEnabled = false
        state.config.headingTypingShortcutsEnabled = false
        state.config.inlineTypingShortcutsEnabled = false
        state.config.features = RichTextFeature.All
    }

    /**
     * The appearance of a code block, in the app's colours.
     *
     * A code block is a new kind of thing in a note, so it gets the app's theme
     * rather than the library's mid-tones: the background is the theme's
     * subdued surface, the text is the theme's own text colour, and the tokens
     * take the theme's accents. Both themes are covered by the same names, so a
     * block that reads well in the light theme reads well in the dark one.
     */
    @OptIn(ExperimentalRichTextApi::class)
    fun codeBlockColors(
        keyword: SpanStyle,
        string: SpanStyle,
        number: SpanStyle,
        comment: SpanStyle,
        annotation: SpanStyle,
    ): CodeBlockColors =
        CodeBlockColors(keyword = keyword, string = string, number = number, comment = comment, annotation = annotation)
}

/**
 * Paints the editor's own appearance in the app's theme.
 *
 * The library draws a code block with its own colours unless it is told
 * otherwise, and the note is read in the app's theme. The styles are written in
 * a side effect, so the write happens after the composition and not during it.
 */
@OptIn(ExperimentalRichTextApi::class)
@Composable
internal fun ApplyRichTextTheme(state: RichTextState) {
    val scheme = MaterialTheme.colorScheme
    SideEffect {
        state.config.codeBlockBackgroundColor = scheme.surfaceVariant
        state.config.codeBlockTextStyle = SpanStyle(color = scheme.onSurface, fontFamily = FontFamily.Monospace)
        state.config.codeBlockColors =
            RichTextEditorPolicy.codeBlockColors(
                keyword = SpanStyle(color = scheme.primary),
                string = SpanStyle(color = scheme.tertiary),
                number = SpanStyle(color = scheme.secondary),
                comment = SpanStyle(color = scheme.onSurfaceVariant),
                annotation = SpanStyle(color = scheme.error),
            )
    }
}
