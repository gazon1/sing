package com.singularity.todo.core.ui.rich

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import com.mohamedrejeb.richeditor.model.RichTextState
import com.mohamedrejeb.richeditor.ui.BasicRichTextEditor
import com.mohamedrejeb.richeditor.ui.material3.RichText
import com.mohamedrejeb.richeditor.ui.material3.RichTextEditorDefaults
import com.mohamedrejeb.richeditor.ui.material3.RichTextEditor as MaterialRichTextEditor

/**
 * The editable surface: the document as the user types it.
 *
 * The feature owns the document and the session; this surface only draws it. The
 * placeholder belongs to the caller, because the words in it are the feature's.
 *
 * @param session the session holding the document.
 * @param readOnly whether the document is shown without an input field.
 * @param placeholder what an empty document shows.
 * @param containerColor the editor's background.
 */
@Composable
fun RichTextEditor(
    session: EditorSession,
    modifier: Modifier = Modifier,
    readOnly: Boolean = false,
    placeholder: @Composable () -> Unit = {},
    containerColor: Color = Color.Unspecified,
) {
    session.EditorContent(
        modifier = modifier,
        readOnly = readOnly,
        placeholder = placeholder,
        containerColor = containerColor,
    )
}

/**
 * The editable surface without a container: the document as the user types it, in
 * the caller's own text style.
 *
 * @param session the session holding the document.
 * @param textStyle the style the document is drawn in.
 * @param cursorBrush the caret's colour.
 * @param placeholder what an empty document shows.
 */
@Composable
fun RichTextEditorField(
    session: EditorSession,
    modifier: Modifier = Modifier,
    textStyle: TextStyle? = null,
    cursorBrush: Brush? = null,
    placeholder: @Composable () -> Unit = {},
) {
    session.EditorFieldContent(
        modifier = modifier,
        textStyle = textStyle,
        cursorBrush = cursorBrush,
        decorationBox = { innerTextField ->
            if (session.isEmpty) {
                placeholder()
            }
            innerTextField()
        },
    )
}

/**
 * The read-only surface: the document as the reader sees it.
 *
 * The HTML goes in and the text comes out; a link is opened through the URI
 * handler the caller installed, so where a link leads is the caller's business.
 *
 * @param html the document's HTML.
 * @param style the style the document is drawn in.
 */
@Composable
fun RichTextContent(
    html: String,
    modifier: Modifier = Modifier,
    style: TextStyle? = null,
) {
    val state = remember(html) { RichTextState().also { it.setHtml(html) } }
    RichText(
        state = state,
        modifier = modifier,
        style = style ?: LocalTextStyle.current,
    )
}

/**
 * The widget, drawn over a state the session owns.
 *
 * This is where the library's state is handed to the library's widget. The
 * function is internal and takes the state as an argument, so the state is passed
 * from the session to the widget and stops there: a caller that reaches this
 * function has to produce a state, and producing one means naming the library —
 * which the architecture gate forbids in production outside this package.
 */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun RichTextEditorSurface(
    state: RichTextState,
    modifier: Modifier = Modifier,
    readOnly: Boolean = false,
    placeholder: @Composable () -> Unit = {},
    containerColor: Color = Color.Unspecified,
) {
    MaterialRichTextEditor(
        state = state,
        modifier = modifier,
        colors = RichTextEditorDefaults.richTextEditorColors(containerColor = containerColor),
        placeholder = placeholder,
        readOnly = readOnly,
    )
}

/**
 * The widget without a container, drawn over a state the session owns.
 *
 * @see RichTextEditorSurface
 */
@Composable
internal fun RichTextEditorFieldSurface(
    state: RichTextState,
    modifier: Modifier = Modifier,
    textStyle: TextStyle? = null,
    cursorBrush: Brush? = null,
    decorationBox: @Composable (innerTextField: @Composable () -> Unit) -> Unit,
) {
    BasicRichTextEditor(
        state = state,
        modifier = modifier,
        textStyle = textStyle ?: LocalTextStyle.current,
        cursorBrush = cursorBrush ?: SolidColor(Color.Unspecified),
        decorationBox = decorationBox,
    )
}
