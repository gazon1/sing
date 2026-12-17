package com.singularity.todo.feature.checklist.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.TouchTarget
import com.singularity.todo.core.ui.celebration.Celebration
import com.singularity.todo.core.ui.preview.PreviewThemed
import com.singularity.todo.feature.checklist.ChecklistMove

/**
 * The test tags of one row of [ChecklistItemRow].
 *
 * The row serves two kinds of item — a checklist item and a subtask — and each kind
 * lives in its own namespace of tags. Handing the row three separate tag parameters
 * would push its signature past the house limit for eight parameters, so the three
 * travel together in one value, and the caller names the kind it is rendering.
 */
data class ChecklistRowTags(
    /** The checkbox that toggles the item. */
    val checkbox: String,
    /** The title of the item. */
    val item: String,
    /** The button that deletes the item. */
    val delete: String,
) {
    companion object {
        /** The tags of a checklist item row. */
        fun forChecklistItem(
            id: String,
            title: String,
        ) = ChecklistRowTags(
            checkbox = TestTags.checklistItemCheckbox(id = id, title = title),
            item = TestTags.checklistItem(id = id, title = title),
            delete = TestTags.checklistItemDelete(id = id, title = title),
        )

        /** The tags of a subtask row. */
        fun forSubtask(title: String) =
            ChecklistRowTags(
                checkbox = TestTags.subtaskCheckbox(title),
                item = TestTags.subtaskItem(title),
                delete = TestTags.subtaskDelete(title),
            )
    }
}

/**
 * The reorder affordance of one row.
 *
 * Two steps, bounded by the ends of the list: the first row cannot go up and the
 * last cannot go down, and the button is *disabled* rather than hidden so the
 * controls keep a stable position and the row height never jumps.
 *
 * The two halves share one 48 dp column (each a 48×24 target). Three full 48 dp
 * squares — up, down, delete — beside the checkbox would leave a phone's row
 * with barely enough width for the title.
 */
data class ChecklistRowReorder(
    /** False on the first row. */
    val canMoveUp: Boolean,
    /** False on the last row. */
    val canMoveDown: Boolean,
    val moveUpTag: String,
    val moveDownTag: String,
    val onMove: (ChecklistMove) -> Unit,
)

/**
 * The one row widget for an item that is ticked — a checklist item or a subtask.
 *
 * The task screen shows two lists of parts, and they used to be two lists of text
 * with a tick character in front of them, drawn by two near-identical private rows.
 * The user asked for the two lists to look the same and to be ticked the same way,
 * so the row is one widget: a Material3 checkbox, a `bodyLarge` title, and a line
 * through the title once the item is finished.
 *
 * Ticking is what the two kinds share. What a tap on the *title* does is not
 * shared, because it is not the same question: a subtask is a task with a screen
 * of its own, a checklist item is not. That difference is expressed by the caller
 * passing or omitting [onOpen], and the title never falls back to the toggle —
 * a tap on the text used to complete the item, which is a destructive action
 * hidden behind the one gesture that reads as "let me read this".
 *
 * The row is deliberately decoupled from any feature package — it takes primitives
 * (`text`, `checked`), so a checklist item and a subtask can both be rendered by it
 * without either feature knowing about the other.
 *
 * @param text      The title of the item.
 * @param checked   Whether the item is completed (determines the strike-through).
 * @param onToggle  Called when the checkbox is clicked. The checkbox is the only
 *   control that changes [checked]; nothing else in the row toggles the item.
 * @param onDelete  Optional delete action. When null the delete button is hidden.
 * @param onOpen    Optional action that opens the item as a task of its own. A
 *   subtask is a task and keeps its own screen; a checklist item is not a task and
 *   offers nothing to open. When null the title is inert: it is a label, and a tap
 *   on it does nothing at all — in particular it does not complete the item.
 * @param tags      The test tags of this row.
 * @param modifier  Standard Compose modifier.
 */
@Composable
fun ChecklistItemRow(
    text: String,
    checked: Boolean,
    onToggle: () -> Unit,
    onDelete: (() -> Unit)? = null,
    onOpen: (() -> Unit)? = null,
    reorder: ChecklistRowReorder? = null,
    tags: ChecklistRowTags = ChecklistRowTags.forChecklistItem(id = text, title = text),
    modifier: Modifier = Modifier,
) {
    // The title's click is the caller's decision and it is spelled out as one
    // modifier, not as a fallback inside a click handler: when the caller passes
    // no `onOpen` the label is inert. It used to fall back to `onToggle`, so a
    // tap on the text completed the item — a destructive write behind the one
    // gesture that reads as "let me read this line".
    val titleClick: Modifier = if (onOpen != null) Modifier.clickable(role = Role.Button) { onOpen() } else Modifier

    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Celebration(
            // Note: checklist items have no stable ID in the current API, so `text`
            // is used as triggerKey. Items with identical text within one task will
            // share a celebration signal — acceptable for this primitive type.
            triggerKey = if (checked) text else "",
        ) {
            Checkbox(
                checked = checked,
                onCheckedChange = { onToggle() },
                modifier = Modifier.testTag(tags.checkbox),
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodyLarge,
            textDecoration = if (checked) TextDecoration.LineThrough else TextDecoration.None,
            color =
                if (checked) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
            modifier =
                Modifier
                    .weight(1f)
                    .then(titleClick)
                    .testTag(tags.item),
        )

        if (reorder != null) {
            Column {
                ChecklistMoveButton(
                    imageVector = Icons.Filled.KeyboardArrowUp,
                    contentDescription = "Move up",
                    enabled = reorder.canMoveUp,
                    onClick = { reorder.onMove(ChecklistMove.Up) },
                    modifier = Modifier.testTag(reorder.moveUpTag),
                )
                ChecklistMoveButton(
                    imageVector = Icons.Filled.KeyboardArrowDown,
                    contentDescription = "Move down",
                    enabled = reorder.canMoveDown,
                    onClick = { reorder.onMove(ChecklistMove.Down) },
                    modifier = Modifier.testTag(reorder.moveDownTag),
                )
            }
        }

        if (onDelete != null) {
            // The delete is a direct button and not an overflow menu: the menu used
            // to hold a second action — "convert to task" — and a menu of one item
            // is one tap more than the action is worth.
            IconButton(
                onClick = onDelete,
                modifier = Modifier.testTag(tags.delete),
            ) {
                Icon(
                    Icons.Filled.Close,
                    contentDescription = "Delete",
                    tint = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

/**
 * One half of a row's reorder control: a 48 dp wide, half-height target with a
 * 20 dp glyph.
 *
 * Material's `IconButton` cannot be half-height: it lays its clickable out as a
 * square. The two halves stacked make the 48×48 the control is meant to offer,
 * without the width of two square buttons.
 */
@Composable
private fun ChecklistMoveButton(
    imageVector: ImageVector,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier =
            modifier
                .size(width = TouchTarget.MinSize, height = TouchTarget.MinSize / 2)
                .clip(MaterialTheme.shapes.small)
                .clickable(
                    onClick = onClick,
                    enabled = enabled,
                    role = Role.Button,
                ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = imageVector,
            contentDescription = contentDescription,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}

// ===== Preview =====

@Preview
@Composable
private fun ChecklistItemRowLightPreview() =
    PreviewThemed(darkTheme = false) {
        ChecklistItemRow(
            text = "Buy groceries",
            checked = false,
            onToggle = {},
            onDelete = {},
        )
    }

@Preview
@Composable
private fun ChecklistItemRowDoneDarkPreview() =
    PreviewThemed(darkTheme = true) {
        ChecklistItemRow(
            text = "Read documentation",
            checked = true,
            onToggle = {},
            onDelete = {},
        )
    }
