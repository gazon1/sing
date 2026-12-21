package com.singularity.todo.core.ui.rich

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.FormatAlignLeft
import androidx.compose.material.icons.automirrored.filled.FormatAlignRight
import androidx.compose.material.icons.automirrored.filled.FormatListBulleted
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.FormatAlignCenter
import androidx.compose.material.icons.filled.FormatBold
import androidx.compose.material.icons.filled.FormatItalic
import androidx.compose.material.icons.filled.FormatListNumbered
import androidx.compose.material.icons.filled.FormatStrikethrough
import androidx.compose.material.icons.filled.FormatUnderlined
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Title
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.mohamedrejeb.richeditor.model.HeadingStyle
import com.mohamedrejeb.richeditor.model.RichTextState
import com.singularity.todo.core.ui.mapTestTagsAsResourceIds
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.editor_align_center
import singularity_todo.shared.generated.resources.editor_align_left
import singularity_todo.shared.generated.resources.editor_align_right
import singularity_todo.shared.generated.resources.editor_bold
import singularity_todo.shared.generated.resources.editor_bullet_list
import singularity_todo.shared.generated.resources.editor_code_block
import singularity_todo.shared.generated.resources.editor_external_link
import singularity_todo.shared.generated.resources.editor_heading_1
import singularity_todo.shared.generated.resources.editor_heading_2
import singularity_todo.shared.generated.resources.editor_heading_3
import singularity_todo.shared.generated.resources.editor_inline_code
import singularity_todo.shared.generated.resources.editor_internal_link
import singularity_todo.shared.generated.resources.editor_italic
import singularity_todo.shared.generated.resources.editor_more_options
import singularity_todo.shared.generated.resources.editor_numbered_list
import singularity_todo.shared.generated.resources.editor_redo
import singularity_todo.shared.generated.resources.editor_remove_link
import singularity_todo.shared.generated.resources.editor_strikethrough
import singularity_todo.shared.generated.resources.editor_underline
import singularity_todo.shared.generated.resources.undo

/**
 * Pure extension that maps an [EditorAction] onto a [RichTextState].
 * Pulled out of the Composable so the same `when`-table can be unit-tested
 * directly with a real [RichTextState] (no UI runtime required).
 */
internal fun RichTextState.apply(action: EditorAction): RichTextState =
    when (action) {
        EditorAction.Bold -> apply { toggleSpanStyle(SpanStyle(fontWeight = FontWeight.Bold)) }

        EditorAction.Italic -> apply { toggleSpanStyle(SpanStyle(fontStyle = FontStyle.Italic)) }

        EditorAction.Underline -> apply { toggleSpanStyle(SpanStyle(textDecoration = TextDecoration.Underline)) }

        EditorAction.Strike -> apply { toggleSpanStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) }

        EditorAction.Code -> apply { toggleCodeSpan() }

        // The language of a code block is the caller's business: the screen that
        // owns the note asks which language the block is written in.
        EditorAction.CodeBlock -> this

        EditorAction.H1 -> apply { setHeadingStyle(HeadingStyle.H1) }

        EditorAction.H2 -> apply { setHeadingStyle(HeadingStyle.H2) }

        EditorAction.H3 -> apply { setHeadingStyle(HeadingStyle.H3) }

        EditorAction.Bullet -> apply { toggleUnorderedList() }

        EditorAction.Ordered -> apply { toggleOrderedList() }

        EditorAction.ExternalLink -> this

        // handled via dialog, not toolbar
        EditorAction.InternalLink -> this

        // handled via dialog, not toolbar
        EditorAction.RemoveLink -> apply { removeLink() }

        // handled via dialog, not toolbar
        EditorAction.AlignLeft -> apply { toggleParagraphStyle(ParagraphStyle(textAlign = TextAlign.Start)) }

        EditorAction.AlignCenter -> apply { toggleParagraphStyle(ParagraphStyle(textAlign = TextAlign.Center)) }

        EditorAction.AlignRight -> apply { toggleParagraphStyle(ParagraphStyle(textAlign = TextAlign.End)) }
    }

/** Pure predicate that mirrors the visual "active" state for each toolbar button. */
internal fun RichTextState.isActive(action: EditorAction): Boolean =
    when (action) {
        EditorAction.Bold -> {
            currentSpanStyle.fontWeight?.let { it >= FontWeight.Bold } ?: false
        }

        EditorAction.Italic -> {
            currentSpanStyle.fontStyle == FontStyle.Italic
        }

        EditorAction.Underline -> {
            currentSpanStyle.textDecoration?.contains(TextDecoration.Underline) ?: false
        }

        EditorAction.Strike -> {
            currentSpanStyle.textDecoration?.contains(TextDecoration.LineThrough) ?: false
        }

        EditorAction.Code -> {
            isCodeSpan
        }

        EditorAction.CodeBlock -> {
            false
        }

        EditorAction.H1 -> {
            currentHeadingStyle == HeadingStyle.H1
        }

        EditorAction.H2 -> {
            currentHeadingStyle == HeadingStyle.H2
        }

        EditorAction.H3 -> {
            currentHeadingStyle == HeadingStyle.H3
        }

        EditorAction.Bullet -> {
            isUnorderedList
        }

        EditorAction.Ordered -> {
            isOrderedList
        }

        EditorAction.ExternalLink -> {
            isLink
        }

        EditorAction.InternalLink -> {
            false
        }

        EditorAction.RemoveLink -> {
            isLink
        }

        EditorAction.AlignLeft -> {
            currentParagraphStyle.textAlign == TextAlign.Start ||
                currentParagraphStyle.textAlign == TextAlign.Left
        }

        EditorAction.AlignCenter -> {
            currentParagraphStyle.textAlign == TextAlign.Center
        }

        EditorAction.AlignRight -> {
            currentParagraphStyle.textAlign == TextAlign.End
        }
    }

/**
 * One entry in the toolbar.
 *
 * [glyph] is a short word drawn where the icon would be. The icon set has one
 * picture for "a heading" and no H1/H2/H3, so all three levels drew the same
 * `Title` and were indistinguishable in the menu; a glyph names the level
 * instead. [icon] stays the picture for everything else — and the row's picture,
 * because only actions the icon set can draw sit on the row.
 */
internal data class ToolbarButton(
    val action: EditorAction,
    val icon: ImageVector,
    val label: StringResource,
    val glyph: String? = null,
)

/**
 * The picture and the spoken label for an action — the one place the toolbar
 * decides how an action looks. Exhaustive, so an action cannot reach the bar
 * without a glyph and a name.
 *
 */
internal fun toolbarButtonFor(action: EditorAction): ToolbarButton =
    when (action) {
        EditorAction.Bold -> {
            ToolbarButton(action, Icons.Filled.FormatBold, Res.string.editor_bold)
        }

        EditorAction.Italic -> {
            ToolbarButton(action, Icons.Filled.FormatItalic, Res.string.editor_italic)
        }

        EditorAction.Underline -> {
            ToolbarButton(action, Icons.Filled.FormatUnderlined, Res.string.editor_underline)
        }

        EditorAction.Strike -> {
            ToolbarButton(action, Icons.Filled.FormatStrikethrough, Res.string.editor_strikethrough)
        }

        EditorAction.H1 -> {
            ToolbarButton(action, Icons.Filled.Title, Res.string.editor_heading_1, glyph = "H1")
        }

        EditorAction.H2 -> {
            ToolbarButton(action, Icons.Filled.Title, Res.string.editor_heading_2, glyph = "H2")
        }

        EditorAction.H3 -> {
            ToolbarButton(action, Icons.Filled.Title, Res.string.editor_heading_3, glyph = "H3")
        }

        EditorAction.Bullet -> {
            ToolbarButton(action, Icons.AutoMirrored.Filled.FormatListBulleted, Res.string.editor_bullet_list)
        }

        EditorAction.Ordered -> {
            ToolbarButton(action, Icons.Filled.FormatListNumbered, Res.string.editor_numbered_list)
        }

        EditorAction.Code -> {
            ToolbarButton(action, Icons.Filled.Code, Res.string.editor_inline_code)
        }

        EditorAction.CodeBlock -> {
            ToolbarButton(action, Icons.Filled.Terminal, Res.string.editor_code_block)
        }

        EditorAction.AlignLeft -> {
            ToolbarButton(action, Icons.AutoMirrored.Filled.FormatAlignLeft, Res.string.editor_align_left)
        }

        EditorAction.AlignCenter -> {
            ToolbarButton(action, Icons.Filled.FormatAlignCenter, Res.string.editor_align_center)
        }

        EditorAction.AlignRight -> {
            ToolbarButton(action, Icons.AutoMirrored.Filled.FormatAlignRight, Res.string.editor_align_right)
        }

        EditorAction.ExternalLink -> {
            ToolbarButton(action, Icons.Filled.Link, Res.string.editor_external_link)
        }

        EditorAction.InternalLink -> {
            ToolbarButton(action, Icons.Filled.Link, Res.string.editor_internal_link)
        }

        EditorAction.RemoveLink -> {
            ToolbarButton(action, Icons.Filled.LinkOff, Res.string.editor_remove_link)
        }
    }

/** The row, from [EditorAction.primary]. */
private val primaryButtons: List<ToolbarButton> = EditorAction.primary.map(::toolbarButtonFor)

/**
 * The picture at the start of an overflow row: the level word for a heading, the
 * icon for everything else.
 */
@Composable
private fun ToolbarGlyph(
    button: ToolbarButton,
    tint: Color,
) {
    val glyph = button.glyph
    if (glyph == null) {
        Icon(button.icon, contentDescription = null, tint = tint)
    } else {
        Text(
            text = glyph,
            color = tint,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            modifier = Modifier.width(24.dp),
        )
    }
}

/** The tint that says whether an action is currently applied to the selection. */
@Composable
private fun activeActionTint(isActive: Boolean): Color =
    if (isActive) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

/** Undo is available only when the bar is enabled and the history has something to undo. */
internal fun isUndoEnabled(
    enabled: Boolean,
    canUndo: Boolean,
): Boolean = enabled && canUndo

/** Redo is available only when the bar is enabled and the history has something to redo. */
internal fun isRedoEnabled(
    enabled: Boolean,
    canRedo: Boolean,
): Boolean = enabled && canRedo

/**
 * Whether an action is offered by the toolbar in the current context.
 *
 * Link actions belong to the caller; remove-link is offered only on a link.
 */
internal fun EditorAction.isOffered(
    hasExternalLink: Boolean,
    hasInternalLink: Boolean,
    isLink: Boolean,
    hasCodeBlock: Boolean,
): Boolean =
    when (target) {
        EditorAction.Target.EXTERNAL_LINK -> hasExternalLink
        EditorAction.Target.INTERNAL_LINK -> hasInternalLink
        EditorAction.Target.REMOVE_LINK -> isLink
        EditorAction.Target.CODE_BLOCK -> hasCodeBlock
        EditorAction.Target.DOCUMENT -> true
    }

internal fun visibleOverflowGroups(
    hasExternalLink: Boolean,
    hasInternalLink: Boolean,
    isLink: Boolean,
    hasCodeBlock: Boolean = false,
): List<List<EditorAction>> =
    EditorAction.overflowGroups
        .map { group ->
            group.filter { action ->
                action.isOffered(
                    hasExternalLink = hasExternalLink,
                    hasInternalLink = hasInternalLink,
                    isLink = isLink,
                    hasCodeBlock = hasCodeBlock,
                )
            }
        }.filter { it.isNotEmpty() }

/**
 * Sticky formatting toolbar for the rich-text editor.
 * Stateless — every button click routes through [EditorSession], which applies the
 * action and dispatches the result, so the owner stays in control of when (and
 * how) the new HTML is persisted.
 *
 * Placed in [androidx.compose.material3.Scaffold.bottomBar] by the editor host.
 *
 * The link actions are optional: a surface that has no link picker passes `null`,
 * and the toolbar does not offer an action it cannot perform.
 *
 * The code-block action is optional in the same way: the language of a block is
 * the caller's business, so a surface that has no way to ask passes `null` and
 * the action is not offered.
 *
 * [trailingAction] is the caller's own action at the end of the bar — the Notes
 * screen puts its AI affordance there. The toolbar does not know what that
 * action is; the surface that owns the feature owns the affordance.
 *
 * [enabled] says whether the bar may change the content at all. A disabled bar
 * applies nothing: the buttons are disabled, the overflow menu is closed, and no
 * action reaches the document. The editor that is on its way out — one whose
 * closing write has already settled — needs this, because a formatting action
 * that reached the content would change what the editor shows without changing
 * what the store holds.
 */
@Composable
fun EditorToolbar(
    session: EditorSession,
    onLinkClick: (() -> Unit)? = null,
    onInternalLinkClick: (() -> Unit)? = null,
    onCodeBlockClick: (() -> Unit)? = null,
    trailingAction: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    var overflowExpanded by remember { mutableStateOf(false) }

    Row(
        modifier =
            modifier
                .fillMaxWidth()
                // Three formatting buttons plus Undo, Redo, the menu and AI are
                // seven 48 dp targets — 336 dp — which is what a 360 dp phone can
                // show at once. The scroll is what keeps that true on a narrower
                // window or a larger text scale, where the buttons no longer fit.
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 4.dp),
    ) {
        // Primary formatting buttons
        primaryButtons.forEach { button ->
            val isActive = session.isActive(button.action)
            IconButton(
                onClick = {
                    session.apply(button.action)
                },
                enabled = enabled,
                colors = IconButtonDefaults.iconButtonColors(contentColor = activeActionTint(isActive)),
            ) {
                Icon(
                    button.icon,
                    contentDescription = stringResource(button.label),
                    modifier = Modifier.size(22.dp),
                )
            }
        }

        // Undo / Redo — enabled only when the library's history has something to
        // move. A fresh note has nothing, and a button that looked live but did
        // nothing read as broken rather than unavailable.
        val canUndo = session.canUndo
        IconButton(
            onClick = { session.undo() },
            enabled = isUndoEnabled(enabled = enabled, canUndo = canUndo),
            colors =
                IconButtonDefaults.iconButtonColors(
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
        ) {
            Icon(
                Icons.AutoMirrored.Filled.Undo,
                contentDescription = stringResource(Res.string.undo),
                modifier = Modifier.size(22.dp),
            )
        }
        val canRedo = session.canRedo
        IconButton(
            onClick = { session.redo() },
            enabled = isRedoEnabled(enabled = enabled, canRedo = canRedo),
            colors =
                IconButtonDefaults.iconButtonColors(
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
        ) {
            Icon(
                Icons.AutoMirrored.Filled.Redo,
                contentDescription = stringResource(Res.string.editor_redo),
                modifier = Modifier.size(22.dp),
            )
        }

        // Overflow menu
        IconButton(
            onClick = { overflowExpanded = true },
            enabled = enabled,
            colors =
                IconButtonDefaults.iconButtonColors(
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
        ) {
            Icon(
                Icons.Default.MoreVert,
                contentDescription = stringResource(Res.string.editor_more_options),
                modifier = Modifier.size(22.dp),
            )
        }

        DropdownMenu(
            // A bar that turned disabled closes its menu: the rows inside it are
            // disabled too, and a menu that stays open over a disabled bar is a
            // menu that still looks available.
            expanded = overflowExpanded && enabled,
            onDismissRequest = { overflowExpanded = false },
            // Renders in its own popup window — mapTestTagsAsResourceIds required
            // so Maestro id: selectors can find items inside the menu.
            modifier = Modifier.mapTestTagsAsResourceIds(),
        ) {
            // The families are drawn as families: a divider between them, so the
            // menu reads as groups instead of a flat list of a dozen rows.
            //
            // A family whose actions are all hidden is dropped whole — a divider
            // with nothing between it and the next one reads as an accident.
            val visibleGroups =
                visibleOverflowGroups(
                    hasExternalLink = onLinkClick != null,
                    hasInternalLink = onInternalLinkClick != null,
                    isLink = session.isLink,
                    hasCodeBlock = onCodeBlockClick != null,
                ).map { group -> group.map(::toolbarButtonFor) }

            visibleGroups.forEachIndexed { index, buttons ->
                if (index > 0) {
                    HorizontalDivider()
                }
                buttons.forEach { button ->
                    val isActive = session.isActive(button.action)
                    DropdownMenuItem(
                        text = { Text(stringResource(button.label)) },
                        onClick = {
                            when (button.action.target) {
                                EditorAction.Target.EXTERNAL_LINK -> {
                                    overflowExpanded = false
                                    onLinkClick?.invoke()
                                }

                                EditorAction.Target.INTERNAL_LINK -> {
                                    overflowExpanded = false
                                    onInternalLinkClick?.invoke()
                                }

                                EditorAction.Target.CODE_BLOCK -> {
                                    overflowExpanded = false
                                    onCodeBlockClick?.invoke()
                                }

                                EditorAction.Target.DOCUMENT,
                                EditorAction.Target.REMOVE_LINK,
                                -> {
                                    session.apply(button.action)
                                }
                            }
                        },
                        enabled = enabled,
                        leadingIcon = {
                            ToolbarGlyph(button = button, tint = activeActionTint(isActive))
                        },
                    )
                }
            }
        }

        // The caller's own action at the end of the bar — the Notes screen's AI
        // affordance lives there, because the affordance is the feature's.
        trailingAction?.invoke()
    }
}
