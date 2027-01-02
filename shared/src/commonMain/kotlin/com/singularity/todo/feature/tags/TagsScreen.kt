package com.singularity.todo.feature.tags

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.refresh.RefreshableContent
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.ContentState
import com.singularity.todo.core.ui.components.DeleteActionButton
import com.singularity.todo.core.ui.components.OverlayCodec
import com.singularity.todo.core.ui.components.OverlayEncoding
import com.singularity.todo.core.ui.components.OverlayState
import com.singularity.todo.core.ui.components.OverlayVariant
import com.singularity.todo.core.ui.components.PendingSyncMarker
import com.singularity.todo.core.ui.components.StatefulContent
import com.singularity.todo.core.ui.components.TaggedSnackbarHost
import com.singularity.todo.core.ui.components.decodePayload
import com.singularity.todo.core.ui.components.rememberOverlayState
import com.singularity.todo.feature.tags.components.AddTagDialog
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Tags list screen.
 *
 * Owns its own [Scaffold] with a [TaggedSnackbarHost] wired to [TagsViewModel]'s
 * undo-delete countdown, so the snackbar is owned by the screen that triggered
 * the delete rather than by a parent screen.
 *
 * @param viewModel The [TagsViewModel] scoped to this screen. Provides state,
 *   intent handling, and the undo-delete countdown progress.
 * @param modifier Standard Compose modifier.
 * @param quickCapture The quick capture of a note, drawn above the tag list.
 *   The screen does not decide what it holds: the caller says where the note
 *   it captures is written and where it opens, and the screen only draws it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TagsScreen(
    viewModel: TagsViewModel,
    modifier: Modifier = Modifier,
    onOpenTag: (TagId) -> Unit = {},
    quickCapture: @Composable () -> Unit = {},
) {
    val state by viewModel.stateFlow.collectAsStateWithLifecycle()
    val pendingDelete by viewModel.pendingDelete.collectAsStateWithLifecycle()
    val countdownProgress by viewModel.countdownProgress.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val overlay = rememberOverlayState<TagDialog>(codec = TagDialogCodec)

    // Show undo-delete snackbar and drive countdown via LaunchedEffect.
    LaunchedEffect(pendingDelete?.tagId) {
        val pending = pendingDelete ?: return@LaunchedEffect
        val result =
            snackbarHostState.showSnackbar(
                message = "\"${pending.title}\" deleted",
                actionLabel = "Undo",
            )
        if (result == androidx.compose.material3.SnackbarResult.ActionPerformed) {
            viewModel.onIntent(TagsIntent.UndoDeleteTapped)
        }
    }

    val contentState = state.toContentState()

    Scaffold(
        snackbarHost = { TaggedSnackbarHost(snackbarHostState, countdownProgress = countdownProgress) },
        floatingActionButton = {
            // Only once there are tags to list: the empty and error states have
            // nothing to add to, and the button was already Ready-only.
            if (contentState !is ContentState.Ready) return@Scaffold
            FloatingActionButton(
                onClick = { overlay.show(TagDialog.Add) },
                modifier = Modifier.testTag(TestTags.TAGS_FAB),
            ) {
                Icon(Icons.Filled.Add, contentDescription = "Add tag")
            }
        },
        modifier = modifier,
    ) { paddingValues ->
        RefreshableContent {
            Column(modifier = Modifier.padding(paddingValues)) {
                // The quick capture of a note: the tag list is where a person
                // is looking at what they have labelled, and a thought that
                // arrives there should not have to be walked to the notes list
                // to be written down.
                quickCapture()
                StatefulContent(
                    state = contentState,
                    emptyTitle = "No tags yet",
                    emptyTestTag = TestTags.TAGS_LIST_EMPTY,
                ) { tags, contentModifier ->
                    // The button lives in the Scaffold's FAB slot, not over this
                    // Box: Material3 places the snackbar clear of that slot, which
                    // an overlaid button inside the content is invisible to (#2814).
                    TagList(
                        tags = tags,
                        onDelete = { id -> viewModel.onIntent(TagsIntent.Delete(id)) },
                        onRename = { tag -> overlay.show(TagDialog.Rename(tag)) },
                        onOpen = onOpenTag,
                        modifier = contentModifier,
                    )
                }
            }
        }
    }

    TagDialogHost(
        overlay = overlay,
        state = state,
        onCreate = { name, color ->
            viewModel.onIntent(TagsIntent.Create(name, color))
            overlay.dismissSheet()
        },
        onRename = { id, name, color ->
            viewModel.onIntent(TagsIntent.Rename(id, name, color))
            overlay.dismissSheet()
        },
    )
}

/**
 * The tag dialogs of the screen.
 *
 * A rename that comes back from saved state names the tag and nothing else:
 * the tag itself is looked up in the loaded list, because the restore path
 * may not read anything. A tag that is gone closes the dialog instead of
 * showing one with nothing in it.
 */
@Composable
private fun TagDialogHost(
    overlay: OverlayState<TagDialog>,
    state: TagsUiState,
    onCreate: (name: String, color: Int) -> Unit,
    onRename: (id: TagId, name: String, color: Int) -> Unit,
) {
    // The tags that are *known*: the loaded list, an empty list, or nothing at
    // all when the list could not be read.
    //
    // A failed load is not an empty list. An empty list is an answer — there are
    // no tags — and it closes a restored rename, because the tag it names is
    // indeed not among them. A failed load is no answer, and a rename closed on
    // it is a rename that never comes back: the tag is right there, the load
    // just did not finish yet.
    val loadedTags: List<Tag>? =
        when (state) {
            is TagsUiState.Content -> state.tags
            is TagsUiState.Empty -> emptyList()
            is TagsUiState.Loading -> null
            is TagsUiState.Error -> null
        }
    val pendingRename = overlay.sheet as? TagDialog.RenamePending
    LaunchedEffect(pendingRename, loadedTags) {
        if (pendingRename != null && loadedTags != null && loadedTags.none { it.id == pendingRename.tagId }) {
            overlay.dismissSheet()
        }
    }

    // The tag a rename is about: the one the person tapped, or the one the
    // restored dialog names.
    val renameTag: Tag? =
        when (val sheet = overlay.sheet) {
            is TagDialog.Rename -> sheet.tag
            is TagDialog.RenamePending -> loadedTags?.firstOrNull { it.id == sheet.tagId }
            else -> null
        }

    when (overlay.sheet) {
        is TagDialog.Add -> {
            AddTagDialog(
                onConfirm = { name, color -> onCreate(name, color) },
                onDismiss = { overlay.dismissSheet() },
            )
        }

        is TagDialog.Rename, is TagDialog.RenamePending -> {
            if (renameTag != null) {
                AddTagDialog(
                    onConfirm = { name, color -> onRename(renameTag.id, name, color) },
                    onDismiss = { overlay.dismissSheet() },
                    title = "Rename Tag",
                    initialName = renameTag.name,
                    initialColor = renameTag.color,
                    confirmLabel = "Save",
                )
            }
        }

        null -> {
            Unit
        }
    }
}

internal sealed interface TagDialog {
    data object Add : TagDialog

    data class Rename(val tag: Tag) : TagDialog

    /**
     * A rename that comes back from saved state.
     *
     * It names the tag and nothing else: the tag itself is looked up in the
     * loaded list, because the restore path may not read anything.
     */
    data class RenamePending(val tagId: TagId) : TagDialog
}

/**
 * The saved-state contract of [TagDialog]'s payload-bearing variant.
 *
 * Only the tag's id is saved. The name and the color the dialog shows are
 * read from the loaded list when the composition is back.
 */
internal object TagDialogCodec : OverlayCodec<TagDialog> {
    override fun encode(sheet: TagDialog): OverlayEncoding =
        when (sheet) {
            is TagDialog.Rename -> {
                OverlayEncoding.Payload(
                    OverlayVariant(
                        id = "tags/rename",
                        payload =
                            StableJson
                                .encodeToJsonElement(
                                    TagRenamePayload.serializer(),
                                    TagRenamePayload(sheet.tag.id.value),
                                ).jsonObject,
                    ),
                )
            }

            is TagDialog.RenamePending -> {
                OverlayEncoding.Payload(
                    OverlayVariant(
                        id = "tags/rename",
                        payload =
                            StableJson
                                .encodeToJsonElement(
                                    TagRenamePayload.serializer(),
                                    TagRenamePayload(sheet.tagId.value),
                                ).jsonObject,
                    ),
                )
            }

            TagDialog.Add -> {
                OverlayEncoding.ClassName
            }
        }

    override fun decode(
        variantId: String,
        payload: JsonObject?,
    ): TagDialog? =
        when (variantId) {
            "tags/rename" -> {
                decodePayload(payload, TagRenamePayload.serializer())?.let { TagDialog.RenamePending(TagId(it.tagId)) }
            }

            else -> {
                null
            }
        }
}

@Serializable
private data class TagRenamePayload(val tagId: String)

internal fun TagsUiState.toContentState(): ContentState<ImmutableList<Tag>> =
    when (this) {
        is TagsUiState.Loading -> {
            ContentState.Loading
        }

        is TagsUiState.Empty -> {
            ContentState.Empty
        }

        is TagsUiState.Error -> {
            ContentState.Error(AppError.Unknown(message, code = "tags.render.failed"))
        }

        is TagsUiState.Content -> {
            ContentState.Ready(tags.toImmutableList())
        }
    }

@Composable
private fun TagList(
    tags: ImmutableList<Tag>,
    onDelete: (TagId) -> Unit,
    onRename: (Tag) -> Unit,
    onOpen: (TagId) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier.testTag(TestTags.TAGS_LIST),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(tags, key = { it.id.value }) { tag ->
            TagCard(
                tag = tag,
                onDelete = { onDelete(tag.id) },
                onRename = { onRename(tag) },
                onOpen = { onOpen(tag.id) },
            )
        }
    }
}

@Composable
fun TagCard(
    tag: Tag,
    onDelete: () -> Unit,
    onRename: () -> Unit,
    onOpen: () -> Unit,
) {
    androidx.compose.material3.Card(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onOpen, role = Role.Button)
                .testTag(TestTags.tagOpen(tag.name)),
        colors =
            androidx.compose.material3.CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
            ),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier =
                    Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(Color(tag.color)),
            )
            Text(
                text = tag.name,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f).padding(start = 12.dp),
            )
            PendingSyncMarker(DocType.Tag, tag.id.value)
            IconButton(
                onClick = onRename,
                modifier = Modifier.testTag(TestTags.tagRename(tag.name)),
            ) {
                Icon(
                    imageVector = Icons.Filled.Edit,
                    contentDescription = "Rename ${tag.name}",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            DeleteActionButton(onClick = onDelete)
        }
    }
}
