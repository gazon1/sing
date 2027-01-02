package com.singularity.todo.feature.projects.presentation.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.emoji.Emoji
import com.singularity.todo.core.emoji.EmojiCatalog
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.focus.keyboardOwnedByTextEntry
import com.singularity.todo.core.ui.text.SelectableText
import com.singularity.todo.core.ui.touchTarget
import com.singularity.todo.feature.projects.domain.logic.customEmojiFromInput
import com.vanniktech.emoji.EmojiCategory
import kotlinx.collections.immutable.ImmutableList
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.project_icon_add
import singularity_todo.shared.generated.resources.project_icon_clear_search
import singularity_todo.shared.generated.resources.project_icon_close
import singularity_todo.shared.generated.resources.project_icon_custom
import singularity_todo.shared.generated.resources.project_icon_emoji
import singularity_todo.shared.generated.resources.project_icon_no_match
import singularity_todo.shared.generated.resources.project_icon_none
import singularity_todo.shared.generated.resources.project_icon_recent
import singularity_todo.shared.generated.resources.project_icon_search
import singularity_todo.shared.generated.resources.project_icon_title

/**
 * The sheet where a project gets its icon.
 *
 * The icon is picked from the library's catalog, from the recently used row, or
 * typed into the free-text field at the bottom.
 *
 * The free-text field's contract is the app's own:
 *
 * - it takes **any** text. It is not restricted to one emoji and not checked
 *   against the catalog, because the provider holds some of the app's own
 *   forms (`🕊️`, `1️⃣`) as *variants* rather than as entries of their own, so
 *   "is it in the catalog?" is the wrong question;
 * - the text is **trimmed** — the characters Kotlin's `trim()` removes at the
 *   ends (spaces, tabs, line breaks and the Unicode space separators, a
 *   no-break space or an em space among them) are dropped and everything else
 *   is kept, the inner characters included — and then taken as it is: no
 *   normalization, no stripped variation selector, no split ZWJ sequence;
 * - an empty or whitespace-only field adds nothing. The sheet stays open and
 *   nothing is picked, so a stray space cannot become a project icon.
 *
 * #2932 owns the product decision on whether stricter validation belongs
 * here. Until then this is the behavior, and it is pinned by
 * `CustomEmojiInputTest` (shared), `IconPickerCustomEmojiTest` (desktop) and
 * `IconPickerCustomInputTest` (Android).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun IconPickerSheet(
    currentIcon: Emoji?,
    /**
     * The emoji the user picked before, most recent first, so they can be
     * picked again with one tap.
     *
     * The sheet draws what it is given: it neither reads the history nor
     * writes it, so it stays free of both storage and DI.
     */
    recentEmojis: ImmutableList<String>,
    onPick: (Emoji?) -> Unit,
    onDismiss: () -> Unit,
) {
    // The sheet opens partially expanded on Android, and the search field sits
    // below the recent row: without this the field is unreachable until the
    // user drags the sheet up. The grid inside keeps its own bounded height.
    Column(modifier = Modifier.padding(24.dp).verticalScroll(rememberScrollState())) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // The sheet is modal and picking is the only way out of it otherwise,
            // so "cancel without choosing" needs a control of its own. It is the
            // same close affordance the editor sheets use, so a dismiss looks the
            // same wherever it appears.
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.testTag(TestTags.PROJECT_PICKER_DISMISS),
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = stringResource(Res.string.project_icon_close),
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(stringResource(Res.string.project_icon_title), style = MaterialTheme.typography.titleMedium)
        }
        Spacer(Modifier.height(16.dp))

        EmojiSection(
            currentIcon = currentIcon,
            recentEmojis = recentEmojis,
            onPick = onPick,
        )

        Spacer(Modifier.height(12.dp))
        TextButton(onClick = { onPick(null) }) { Text(stringResource(Res.string.project_icon_none)) }

        Spacer(Modifier.height(24.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EmojiSection(
    currentIcon: Emoji?,
    recentEmojis: ImmutableList<String>,
    onPick: (Emoji?) -> Unit,
) {
    // No history, no section: an empty "Recent" heading above an empty row is
    // a blank the user has to read past on every opening of the sheet.
    if (recentEmojis.isNotEmpty()) {
        Text(
            text = stringResource(Res.string.project_icon_recent),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.testTag(TestTags.PROJECT_ICON_RECENT_SECTION),
        )
        Spacer(Modifier.height(8.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            recentEmojis.forEach { emoji ->
                EmojiChip(
                    emoji = emoji,
                    selected = emoji == currentIcon?.value,
                    onClick = { onPick(Emoji(emoji)) },
                )
            }
        }
        Spacer(Modifier.height(12.dp))
    }

    Text(stringResource(Res.string.project_icon_emoji), style = MaterialTheme.typography.titleSmall)
    Spacer(Modifier.height(8.dp))

    val searchState = rememberTextFieldState()
    EmojiSearchField(searchState)
    Spacer(Modifier.height(8.dp))

    EmojiGrid(
        query = searchState.text.toString(),
        currentIcon = currentIcon,
        onPick = onPick,
    )

    Spacer(Modifier.height(12.dp))
    val custom = rememberTextFieldState()
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            state = custom,
            label = { Text(stringResource(Res.string.project_icon_custom)) },
            modifier =
                Modifier
                    .weight(1f)
                    .testTag(TestTags.PROJECT_ICON_CUSTOM_FIELD)
                    // A field being typed into owns the keyboard: the
                    // app-wide shortcuts stand down while the caret is in it.
                    .keyboardOwnedByTextEntry(),
        )
        // The field takes free text, so the value is whatever the user typed,
        // trimmed — see `customEmojiFromInput`. Blank input picks nothing: the
        // sheet stays open and nothing is stored.
        TextButton(
            onClick = { customEmojiFromInput(custom.text.toString())?.let(onPick) },
            modifier = Modifier.testTag(TestTags.PROJECT_ICON_CUSTOM_ADD),
        ) { Text(stringResource(Res.string.project_icon_add)) }
    }
}

@Composable
private fun EmojiSearchField(searchState: TextFieldState) {
    OutlinedTextField(
        state = searchState,
        modifier =
            Modifier
                .fillMaxWidth()
                .testTag(TestTags.PROJECT_ICON_SEARCH)
                // A field being typed into owns the keyboard: the
                // app-wide shortcuts stand down while the caret is in it.
                .keyboardOwnedByTextEntry(),
        placeholder = { Text(stringResource(Res.string.project_icon_search)) },
        lineLimits = TextFieldLineLimits.SingleLine,
        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
        trailingIcon = {
            if (searchState.text.isNotEmpty()) {
                IconButton(onClick = { searchState.clearText() }) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = stringResource(Res.string.project_icon_clear_search),
                    )
                }
            }
        },
    )
}

/**
 * The catalog under the search field.
 *
 * With no query it is the provider's categories, in the provider's order; with a
 * query it is the library's shortcode search. The grid is bounded because a lazy
 * grid inside the sheet's unbounded column has to be told its height.
 */
@Composable
private fun EmojiGrid(
    query: String,
    currentIcon: Emoji?,
    onPick: (Emoji?) -> Unit,
) {
    if (query.isBlank()) {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(48.dp),
            modifier = Modifier.fillMaxWidth().height(emojiGridHeight),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            EmojiCatalog.categories.forEach { category ->
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        text = category.displayName(),
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                items(category.emojis) { emoji ->
                    EmojiChip(
                        emoji = emoji.unicode,
                        selected = emoji.unicode == currentIcon?.value,
                        onClick = { onPick(Emoji(emoji.unicode)) },
                    )
                }
            }
        }
        return
    }

    val results = remember(query) { EmojiCatalog.search(query) }
    if (results.isEmpty()) {
        SelectableText(
            text = stringResource(Res.string.project_icon_no_match, query),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag(TestTags.PROJECT_ICON_NO_MATCHES),
        )
        return
    }

    LazyVerticalGrid(
        columns = GridCells.Adaptive(48.dp),
        modifier = Modifier.fillMaxWidth().height(emojiGridHeight),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        items(results) { emoji ->
            EmojiChip(
                emoji = emoji.unicode,
                selected = emoji.unicode == currentIcon?.value,
                onClick = { onPick(Emoji(emoji.unicode)) },
            )
        }
    }
}

private val emojiGridHeight = 240.dp

/**
 * The library's categories name themselves in the user's language, English first.
 *
 * The library ships the names in its own languages and the app reads the one it
 * has. A category that names itself in neither is named by the bundle, so the
 * sheet never falls back to a word the reader cannot read.
 */
@Composable
private fun EmojiCategory.displayName(): String =
    categoryNames["en"] ?: categoryNames.values.firstOrNull() ?: stringResource(Res.string.project_icon_emoji)

/**
 * One emoji in the picker.
 *
 * The glyph is drawn the way it always was: one text in one circle. A composed
 * sequence — a ZWJ family, a flag, a skin-tone modifier, a variation selector
 * — is one grapheme and is drawn as one.
 */
@Composable
private fun EmojiChip(
    emoji: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Text(
        text = emoji,
        modifier =
            Modifier
                .touchTarget()
                .size(40.dp)
                .clip(CircleShape)
                .clickable(onClick = onClick, role = Role.Button)
                .background(
                    if (selected) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        Color.Transparent
                    },
                    CircleShape,
                ).padding(8.dp),
    )
}
