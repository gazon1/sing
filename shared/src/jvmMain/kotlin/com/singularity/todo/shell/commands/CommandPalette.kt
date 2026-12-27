package com.singularity.todo.shell.commands

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.commands.CommandAction
import com.singularity.todo.core.commands.CommandSearch
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.focus.RequestPrimaryInputFocus
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.command_palette_empty
import singularity_todo.shared.generated.resources.command_palette_hint
import singularity_todo.shared.generated.resources.command_palette_title

/**
 * The command palette: one field, one list, one keyboard.
 *
 * The palette is an overlay over the screen that was on top — not a place the
 * app navigates to. It is drawn inside the window, so the screen underneath it
 * is still there when the palette closes, and the focus belongs to it again.
 *
 * The keyboard belongs to the palette while it is open: the arrows move the
 * highlight, Enter runs the highlighted command, Escape closes. The field owns
 * the ordinary typing.
 *
 * The focus moves into the field **once**, when the palette appears. It is not
 * taken back on every recomposition, and not after every keystroke: a palette
 * that pulled the focus back would fight the person who moved it.
 */
@Composable
internal fun CommandPaletteOverlay(
    actions: ImmutableList<CommandAction>,
    onExecute: (CommandAction) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // The query is the field's own text: the field owns it, and the palette
    // reads it. A copy of the text in a state of its own would be a second
    // owner of the same string.
    val queryState = rememberTextFieldState()
    val query by remember { derivedStateOf { queryState.text.toString() } }
    var highlighted by remember { mutableStateOf(0) }
    val searchFocus = remember { FocusRequester() }

    // Only the commands that can run right now are listed: a command that
    // cannot run is not an answer to "what can I do here".
    val available = actions.filter { it.isAvailable }
    val results = remember(available, query) { CommandSearch.rank(available, query).toImmutableList() }
    val selected = highlighted.coerceIn(0, (results.size - 1).coerceAtLeast(0))

    // The field takes the focus when the palette appears — the same policy the
    // screens use for their primary input, and the same "once" rule.
    RequestPrimaryInputFocus(searchFocus)

    // A new query means a new list, and the highlight starts at its top.
    LaunchedEffect(query) { highlighted = 0 }

    Box(
        modifier =
            modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.scrim.copy(alpha = SCRIM_ALPHA))
                .testTag(TestTags.COMMAND_PALETTE)
                .onPreviewKeyEvent { event ->
                    handlePaletteKey(
                        event = event,
                        results = results,
                        selected = selected,
                        onHighlight = { highlighted = it },
                        onExecute = onExecute,
                        onDismiss = onDismiss,
                    )
                },
        contentAlignment = Alignment.TopCenter,
    ) {
        PalettePanel(
            queryState = queryState,
            results = results,
            selected = selected,
            searchFocus = searchFocus,
            onExecute = onExecute,
        )
    }
}

/**
 * The palette's own panel: the field, the title, and the list of commands.
 *
 * The panel is drawn over the screen, and it is the part that holds the
 * field the person types into.
 */
@Composable
private fun PalettePanel(
    queryState: TextFieldState,
    results: ImmutableList<CommandAction>,
    selected: Int,
    searchFocus: FocusRequester,
    onExecute: (CommandAction) -> Unit,
) {
    Surface(
        modifier =
            Modifier
                .padding(top = PALETTE_TOP_PADDING.dp)
                .widthIn(max = PALETTE_MAX_WIDTH.dp),
        shape = MaterialTheme.shapes.large,
        tonalElevation = PALETTE_ELEVATION.dp,
    ) {
        Column(modifier = Modifier.padding(vertical = PALETTE_PADDING.dp)) {
            OutlinedTextField(
                state = queryState,
                lineLimits = TextFieldLineLimits.SingleLine,
                label = { Text(stringResource(Res.string.command_palette_hint)) },
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PALETTE_PADDING.dp)
                        .focusRequester(searchFocus)
                        .testTag(TestTags.COMMAND_PALETTE_SEARCH),
            )
            Text(
                text = stringResource(Res.string.command_palette_title),
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(start = PALETTE_PADDING.dp, top = PALETTE_PADDING.dp),
            )
            if (results.isEmpty()) {
                Text(
                    text = stringResource(Res.string.command_palette_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier =
                        Modifier
                            .padding(PALETTE_PADDING.dp)
                            .testTag(TestTags.COMMAND_PALETTE_EMPTY),
                )
            } else {
                Column(
                    modifier =
                        Modifier
                            .heightIn(max = PALETTE_MAX_HEIGHT.dp)
                            .verticalScroll(rememberScrollState()),
                ) {
                    results.forEachIndexed { index, action ->
                        PaletteRow(
                            action = action,
                            highlighted = index == selected,
                            onExecute = onExecute,
                        )
                    }
                }
            }
        }
    }
}

/**
 * One command in the list: its title, and the shortcut that runs it.
 */
@Composable
private fun PaletteRow(
    action: CommandAction,
    highlighted: Boolean,
    onExecute: (CommandAction) -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable { onExecute(action) }
                .background(
                    if (highlighted) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        Color.Transparent
                    },
                ).padding(horizontal = PALETTE_PADDING.dp, vertical = PALETTE_ROW_PADDING.dp)
                .testTag(TestTags.commandPaletteRow(action.id.value)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = action.command.title,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.weight(1f),
        )
        val shortcut = action.command.shortcut
        if (shortcut != null) {
            Text(
                text = shortcut.display,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * What the palette does with a key.
 *
 * The keys the palette owns are the ones that navigate a list and the one that
 * closes it. Everything else is left to the field, which is where the typing
 * goes.
 */
private fun handlePaletteKey(
    event: KeyEvent,
    results: List<CommandAction>,
    selected: Int,
    onHighlight: (Int) -> Unit,
    onExecute: (CommandAction) -> Unit,
    onDismiss: () -> Unit,
): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    return when (event.key) {
        Key.Escape -> {
            onDismiss()
            true
        }

        Key.DirectionDown -> {
            onHighlight((selected + 1).coerceIn(0, (results.size - 1).coerceAtLeast(0)))
            true
        }

        Key.DirectionUp -> {
            onHighlight((selected - 1).coerceIn(0, (results.size - 1).coerceAtLeast(0)))
            true
        }

        Key.Enter -> {
            results.getOrNull(selected)?.let { onExecute(it) }
            true
        }

        else -> {
            false
        }
    }
}

/** How much of the screen the scrim covers. */
private const val SCRIM_ALPHA = 0.5f

/** How far from the top of the window the palette hangs. */
private const val PALETTE_TOP_PADDING = 96

/** How wide the palette may be. */
private const val PALETTE_MAX_WIDTH = 640

/** How tall the list may be before it scrolls. */
private const val PALETTE_MAX_HEIGHT = 360

/** The padding around the palette's own content. */
private const val PALETTE_PADDING = 16

/** The padding of one row. */
private const val PALETTE_ROW_PADDING = 10

/** How far the palette stands above the screen. */
private const val PALETTE_ELEVATION = 6
