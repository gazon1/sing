package com.singularity.todo.feature.agenda.presentation.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.refresh.RefreshableContent
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.ConfirmActionDialog
import com.singularity.todo.core.ui.components.EmptyState
import com.singularity.todo.core.ui.components.LoadingIndicator
import com.singularity.todo.core.ui.components.Notification
import com.singularity.todo.core.ui.components.NotificationHost
import com.singularity.todo.core.ui.components.OverlayCodec
import com.singularity.todo.core.ui.components.OverlayEncoding
import com.singularity.todo.core.ui.components.OverlayState
import com.singularity.todo.core.ui.components.OverlayVariant
import com.singularity.todo.core.ui.components.TopAppBar
import com.singularity.todo.core.ui.components.decodePayload
import com.singularity.todo.core.ui.components.platformVerticalScrollbar
import com.singularity.todo.core.ui.components.rememberOverlayState
import com.singularity.todo.core.ui.components.sheet.ListPickerItem
import com.singularity.todo.core.ui.components.sheet.ListPickerSheet
import com.singularity.todo.core.ui.preview.PreviewThemed
import com.singularity.todo.feature.agenda.SavedAgendaViewId
import com.singularity.todo.feature.agenda.domain.logic.AgendaPresets
import com.singularity.todo.feature.agenda.domain.model.SavedAgendaView
import com.singularity.todo.feature.agenda.presentation.components.SavedAgendaCard
import com.singularity.todo.feature.agenda.presentation.nav.LocalAgendaNavigator
import com.singularity.todo.feature.agenda.presentation.nav.PreviewAgendaNavigator
import com.singularity.todo.feature.agenda.presentation.viewmodel.SavedAgendaListEvent
import com.singularity.todo.feature.agenda.presentation.viewmodel.SavedAgendaListIntent
import com.singularity.todo.feature.agenda.presentation.viewmodel.SavedAgendaListState
import com.singularity.todo.feature.agenda.presentation.viewmodel.SavedAgendaListViewModel
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.feature.profile.domain.port.ProfileRepository
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import kotlin.time.Instant

/**
 * Root composable for the saved agenda views list screen.
 * Uses [koinViewModel] to obtain the [SavedAgendaListViewModel] scoped to this nav entry.
 * Navigation events are handled via [LocalAgendaNavigator] provided by the nav graph.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SavedAgendaListScreen(modifier: Modifier = Modifier) {
    val navigator = LocalAgendaNavigator.current
    val viewModel: SavedAgendaListViewModel = koinViewModel()
    val state by viewModel.stateFlow.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val overlay = rememberOverlayState<SavedAgendaDialog>(codec = SavedAgendaDialogCodec)

    NotificationHost<SavedAgendaListEvent>(
        events = viewModel.events,
        mapper = { e ->
            when (e) {
                is SavedAgendaListEvent.ShowError -> {
                    Notification.Error(e.message)
                }

                is SavedAgendaListEvent.CopySuccess -> {
                    scope.launch {
                        snackbarHostState.showSnackbar(
                            message = "Copied to ${e.targetProfileName}",
                            duration = SnackbarDuration.Short,
                        )
                    }
                    Notification.None
                }
            }
        },
    )
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Saved Views", modifier = Modifier.testTag(TestTags.SHELL_BAR_TITLE)) },
                navigationIcon = {
                    IconButton(
                        onClick = { navigator.back() },
                        modifier = Modifier.testTag(TestTags.SAVED_AGENDA_LIST_BACK),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                // Android has one bar and the shell owns it. The list lives inside
                // the agenda graph, and the shell cannot leave that graph on its
                // own — so the list hands its title and its back arrow to the
                // shell instead of drawing a second bar under it.
                overrideShell = true,
                colors =
                    TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                    ),
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { navigator.openSavedAgendaCreate(AgendaPresets.All) },
                modifier = Modifier.testTag(TestTags.SAVED_AGENDA_CREATE_FAB),
            ) {
                Icon(Icons.Default.Add, contentDescription = "Create view")
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        modifier = modifier,
    ) { paddingValues ->
        RefreshableContent {
            SavedAgendaListContent(
                state = state,
                onViewSelected = { viewId -> navigator.openSavedAgendaResults(viewId) },
                onDelete = { viewId ->
                    overlay.show(SavedAgendaDialog.Delete(viewId, viewNameFor(state, viewId)))
                },
                onEdit = { viewId -> navigator.openSavedAgendaEdit(viewId) },
                onCopyToProfile = { viewId -> overlay.show(SavedAgendaDialog.Copy(viewId)) },
                modifier = Modifier.padding(paddingValues),
            )
        }
    }

    DialogsOverlay(
        overlay = overlay,
        viewModel = viewModel,
        state = state,
    )
}

// ─── Dialogs ─────────────────────────────────────────────────────────────────

@Composable
private fun DialogsOverlay(
    overlay: OverlayState<SavedAgendaDialog>,
    viewModel: SavedAgendaListViewModel,
    state: SavedAgendaListState,
) {
    // A restored dialog names a view that may be gone — deleted on another
    // device while this one was away. A list that has not been read yet is not
    // an answer, so the dialog waits for it; a list that has been read and does
    // not carry the view is an answer, and the dialog closes itself rather than
    // ask a person to delete something that is not there.
    val pendingViewId =
        when (val sheet = overlay.sheet) {
            is SavedAgendaDialog.Copy -> sheet.viewId
            is SavedAgendaDialog.Delete -> sheet.viewId
            else -> null
        }
    val loadedViews = (state as? SavedAgendaListState.Loaded)?.views
    LaunchedEffect(pendingViewId, loadedViews) {
        if (pendingViewId != null &&
            loadedViews != null &&
            loadedViews.none { it.id == pendingViewId }
        ) {
            overlay.dismissSheet()
        }
    }

    when (val dialog = overlay.sheet) {
        is SavedAgendaDialog.Copy -> {
            ProfilePickerSheetHost(
                viewId = dialog.viewId,
                onDismiss = { overlay.dismissSheet() },
                onPick = { profileId ->
                    viewModel.onIntent(SavedAgendaListIntent.CopyToProfile(dialog.viewId, profileId))
                    overlay.dismissSheet()
                },
            )
        }

        is SavedAgendaDialog.Delete -> {
            DeleteViewConfirmationDialog(
                viewId = dialog.viewId,
                // The name the list gives the view now, when the list has been
                // read: the view may have been renamed while this composition
                // was away, and the dialog asks about the view that is there.
                // The saved name is the fallback — a list that has not been
                // read yet says nothing.
                viewName = currentViewName(state, dialog.viewId) ?: dialog.viewName,
                onConfirm = {
                    viewModel.onIntent(SavedAgendaListIntent.Delete(dialog.viewId))
                    overlay.dismissSheet()
                },
                onDismiss = { overlay.dismissSheet() },
            )
        }

        null -> {
            Unit
        }
    }
}

internal sealed interface SavedAgendaDialog {
    data class Copy(val viewId: SavedAgendaViewId) : SavedAgendaDialog

    data class Delete(val viewId: SavedAgendaViewId, val viewName: String?) : SavedAgendaDialog
}

/**
 * The saved-state contract of [SavedAgendaDialog]'s payload-bearing variants.
 *
 * Both payloads are the id of the view, and — for the delete dialog — the name
 * the dialog shows: the id is what the screen acts on, the name is what the
 * person reads.
 */
internal object SavedAgendaDialogCodec : OverlayCodec<SavedAgendaDialog> {
    override fun encode(sheet: SavedAgendaDialog): OverlayEncoding =
        when (sheet) {
            is SavedAgendaDialog.Copy -> {
                OverlayEncoding.Payload(
                    OverlayVariant(
                        id = "agenda/copy",
                        payload =
                            StableJson
                                .encodeToJsonElement(
                                    SavedAgendaCopyPayload.serializer(),
                                    SavedAgendaCopyPayload(sheet.viewId.raw),
                                ).jsonObject,
                    ),
                )
            }

            is SavedAgendaDialog.Delete -> {
                OverlayEncoding.Payload(
                    OverlayVariant(
                        id = "agenda/delete",
                        payload =
                            StableJson
                                .encodeToJsonElement(
                                    SavedAgendaDeletePayload.serializer(),
                                    SavedAgendaDeletePayload(viewId = sheet.viewId.raw, viewName = sheet.viewName),
                                ).jsonObject,
                    ),
                )
            }
        }

    override fun decode(
        variantId: String,
        payload: JsonObject?,
    ): SavedAgendaDialog? =
        when (variantId) {
            "agenda/copy" -> {
                decodePayload(payload, SavedAgendaCopyPayload.serializer())?.let {
                    SavedAgendaDialog.Copy(SavedAgendaViewId(it.viewId))
                }
            }

            "agenda/delete" -> {
                decodePayload(payload, SavedAgendaDeletePayload.serializer())?.let {
                    SavedAgendaDialog.Delete(SavedAgendaViewId(it.viewId), it.viewName)
                }
            }

            else -> {
                null
            }
        }
}

@Serializable
private data class SavedAgendaCopyPayload(val viewId: String)

@Serializable
private data class SavedAgendaDeletePayload(val viewId: String, val viewName: String? = null)

private fun viewNameFor(
    state: SavedAgendaListState,
    viewId: SavedAgendaViewId,
): String =
    currentViewName(state, viewId)?.ifBlank { "this view" }
        ?: "this view"

/**
 * The name the list gives the view now, or null when the list does not say.
 *
 * A list that has not been read yet says nothing about the name; a list that
 * has been read and does not carry the view says the view is gone.
 */
private fun currentViewName(
    state: SavedAgendaListState,
    viewId: SavedAgendaViewId,
): String? =
    (state as? SavedAgendaListState.Loaded)
        ?.views
        ?.find { it.id == viewId }
        ?.name

@Composable
private fun DeleteViewConfirmationDialog(
    viewId: SavedAgendaViewId,
    viewName: String?,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    ConfirmActionDialog(
        title = "Delete view?",
        text = "\"${viewName ?: "this view"}\" will be permanently removed. This cannot be undone.",
        confirmButtonText = "Delete",
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}

@Composable
private fun ProfilePickerSheetHost(
    viewId: SavedAgendaViewId,
    onDismiss: () -> Unit,
    onPick: (ProfileId) -> Unit,
) {
    val profileRepo: ProfileRepository = koinInject()
    ProfilePickerSheet(
        viewId = viewId,
        profileRepo = profileRepo,
        onDismiss = onDismiss,
        onPick = onPick,
    )
}

/**
 * Content composable for the saved agenda views list screen.
 * Stateless — receives [SavedAgendaListState] and emits callbacks.
 */
@Composable
fun SavedAgendaListContent(
    state: SavedAgendaListState,
    onViewSelected: (SavedAgendaViewId) -> Unit,
    onDelete: (SavedAgendaViewId) -> Unit,
    onEdit: (SavedAgendaViewId) -> Unit,
    onCopyToProfile: (SavedAgendaViewId) -> Unit,
    modifier: Modifier = Modifier,
) {
    when (state) {
        SavedAgendaListState.Loading -> {
            LoadingIndicator(modifier = modifier.fillMaxSize())
        }

        is SavedAgendaListState.Loaded -> {
            if (state.views.isEmpty()) {
                EmptyState(
                    title = "No saved views yet",
                    subtitle = "Create one from the agenda tab",
                    modifier = modifier.fillMaxSize(),
                    testTag = TestTags.SAVED_AGENDA_EMPTY_TITLE,
                )
            } else {
                val listState = rememberLazyListState()
                LazyColumn(
                    state = listState,
                    modifier = modifier.fillMaxSize().platformVerticalScrollbar(listState),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(state.views, key = { it.id.raw }) { view ->
                        SavedAgendaCard(
                            view = view,
                            onClick = { onViewSelected(view.id) },
                            onDelete = { onDelete(view.id) },
                            onEdit = { onEdit(view.id) },
                            onCopyToProfile = { onCopyToProfile(view.id) },
                        )
                    }
                }
            }
        }
    }
}

/**
 * Bottom sheet for selecting a target profile when copying a saved view.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProfilePickerSheet(
    viewId: SavedAgendaViewId,
    profileRepo: ProfileRepository,
    onDismiss: () -> Unit,
    onPick: (ProfileId) -> Unit,
) {
    val profiles by profileRepo
        .observeAll()
        .collectAsStateWithLifecycle(initialValue = emptyList())

    ListPickerSheet(
        title = "Copy to profile",
        testTag = TestTags.SAVED_AGENDA_COPY_TO_PROFILE_SHEET,
        items =
            remember(profiles) {
                profiles
                    .map { profile ->
                        ListPickerItem(
                            key = profile.id,
                            label = profile.name,
                            subtitle = if (profile.isDefault) "Default" else null,
                            leading = { Text(profile.emoji, style = MaterialTheme.typography.titleLarge) },
                            testTag = TestTags.profileItem(profile.name),
                        )
                    }.toImmutableList()
            },
        onItemSelected = onPick,
        onDismiss = onDismiss,
    )
}

// ===== Previews =====

@androidx.compose.ui.tooling.preview.Preview
@Composable
private fun SavedAgendaListContentEmptyPreview() =
    PreviewAgendaNavigator {
        PreviewThemed(darkTheme = false) {
            SavedAgendaListContent(
                state = SavedAgendaListState.Loaded(emptyList()),
                onViewSelected = {},
                onDelete = {},
                onEdit = {},
                onCopyToProfile = {},
            )
        }
    }

@androidx.compose.ui.tooling.preview.Preview
@Composable
private fun SavedAgendaListContentLoadedPreview() =
    PreviewAgendaNavigator {
        PreviewThemed(darkTheme = false) {
            SavedAgendaListContent(
                state =
                    SavedAgendaListState.Loaded(
                        listOf(
                            SavedAgendaView(
                                id = SavedAgendaViewId("v1"),
                                userId = UserId("u1"),
                                name = "Weekly Review",
                                sectionsJson = "{}",
                                createdAt = Instant.fromEpochSeconds(1784253600),
                                updatedAt = Instant.fromEpochSeconds(1785496200),
                            ),
                            SavedAgendaView(
                                id = SavedAgendaViewId("v2"),
                                userId = UserId("u1"),
                                name = "Focus Today",
                                sectionsJson = "{}",
                                createdAt = Instant.fromEpochSeconds(1784253600),
                                updatedAt = Instant.fromEpochSeconds(1785496200),
                            ),
                        ),
                    ),
                onViewSelected = {},
                onDelete = {},
                onEdit = {},
                onCopyToProfile = {},
            )
        }
    }
