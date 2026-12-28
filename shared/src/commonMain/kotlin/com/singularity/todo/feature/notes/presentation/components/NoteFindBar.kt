package com.singularity.todo.feature.notes.presentation.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.focus.keyboardOwnedByTextEntry
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.note_find_close
import singularity_todo.shared.generated.resources.note_find_matches
import singularity_todo.shared.generated.resources.note_find_next
import singularity_todo.shared.generated.resources.note_find_placeholder
import singularity_todo.shared.generated.resources.note_find_previous

/**
 * The bar that finds a word in the note being edited.
 *
 * The bar holds the query and says how many matches there are; the editor holds
 * the matches themselves, drawn over the text. The bar never changes the note:
 * a search is a way of reading the note, not a way of writing it.
 *
 * @param queryState the query the person typed.
 * @param matchCount how many matches the query has.
 * @param currentMatch which match is the current one, counted from zero. Minus
 *   one when there is no current match — the query has none.
 * @param onPrevious the current match moves to the one before it.
 * @param onNext the current match moves to the one after it.
 * @param onClose the bar closes and the matches leave the text.
 */
@Composable
internal fun NoteFindBar(
    queryState: TextFieldState,
    matchCount: Int,
    currentMatch: Int,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        OutlinedTextField(
            state = queryState,
            modifier =
                Modifier
                    .weight(1f)
                    .testTag(TestTags.NOTE_EDITOR_FIND_FIELD)
                    // A field being typed into owns the keyboard: the
                    // app-wide shortcuts stand down while the caret is in it.
                    .keyboardOwnedByTextEntry(),
            placeholder = { Text(stringResource(Res.string.note_find_placeholder)) },
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
            lineLimits = TextFieldLineLimits.SingleLine,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        )

        if (matchCount > 0) {
            Text(
                text = stringResource(Res.string.note_find_matches, currentMatch + 1, matchCount),
                modifier =
                    Modifier
                        .widthIn(min = 48.dp)
                        .testTag(TestTags.NOTE_EDITOR_FIND_COUNT),
            )
        }

        IconButton(
            onClick = onPrevious,
            enabled = matchCount > 0,
            modifier = Modifier.testTag(TestTags.NOTE_EDITOR_FIND_PREVIOUS),
        ) {
            Icon(Icons.Filled.KeyboardArrowUp, contentDescription = stringResource(Res.string.note_find_previous))
        }

        IconButton(
            onClick = onNext,
            enabled = matchCount > 0,
            modifier = Modifier.testTag(TestTags.NOTE_EDITOR_FIND_NEXT),
        ) {
            Icon(Icons.Filled.KeyboardArrowDown, contentDescription = stringResource(Res.string.note_find_next))
        }

        IconButton(
            onClick = onClose,
            modifier = Modifier.testTag(TestTags.NOTE_EDITOR_FIND_CLOSE),
        ) {
            Icon(Icons.Filled.Close, contentDescription = stringResource(Res.string.note_find_close))
        }
    }
}

/**
 * The ranges of [query] in [text], in the order they appear.
 *
 * The search is case-insensitive, and the ranges are the offsets of the text as
 * it is — the case is compared, the offsets are not: the text is read with
 * `regionMatches`, which compares characters and never rewrites the text, so a
 * range is a range of the text the editor draws.
 *
 * The matches do not overlap: a match that starts inside the previous one is
 * part of it, and the search continues after the end of the match it found.
 */
internal fun findMatches(
    text: String,
    query: String,
): List<TextRange> {
    if (query.isEmpty() || text.length < query.length) return emptyList()

    val matches = mutableListOf<TextRange>()
    var index = 0
    while (index <= text.length - query.length) {
        if (text.regionMatches(index, query, 0, query.length, ignoreCase = true)) {
            matches += TextRange(index, index + query.length)
            index += query.length
        } else {
            index++
        }
    }
    return matches
}
