package com.singularity.todo.feature.projects.presentation.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.singularity.todo.core.emoji.Emoji
import com.singularity.todo.core.text.StaticText
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.ColorSwatch
import com.singularity.todo.core.ui.components.DiscardChangesDialog
import com.singularity.todo.core.ui.components.ErrorResultDialog
import com.singularity.todo.core.ui.components.ImeAwareBackHandler
import com.singularity.todo.core.ui.components.LoadingIndicator
import com.singularity.todo.core.ui.components.Notification
import com.singularity.todo.core.ui.components.NotificationHost
import com.singularity.todo.core.ui.components.TopAppBar
import com.singularity.todo.core.ui.components.rememberOverlayState
import com.singularity.todo.core.ui.components.sheet.BottomSheetHost
import com.singularity.todo.core.ui.focus.keyboardOwnedByTextEntry
import com.singularity.todo.core.ui.textfields.TextFieldFlush
import com.singularity.todo.core.ui.textfields.rememberBridgedTextFieldState
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.projects.domain.state.ProjectEditorIntent
import com.singularity.todo.feature.projects.domain.state.ProjectEditorUiEvent
import com.singularity.todo.feature.projects.presentation.components.EditorParentPickerSheet
import com.singularity.todo.feature.projects.presentation.components.IconPickerSheet
import com.singularity.todo.feature.projects.presentation.components.ProjectIcon
import com.singularity.todo.feature.projects.presentation.nav.LocalProjectsNavigator
import com.singularity.todo.feature.projects.presentation.theme.ProjectColorPalette
import com.singularity.todo.feature.projects.presentation.viewmodel.ProjectEditorViewModel
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf

internal enum class ProjectEditorBackAction {
    Ignore,
    ConfirmDiscard,
    NavigateBack,
}

internal fun projectEditorBackAction(
    isSaving: Boolean,
    isDirty: Boolean,
): ProjectEditorBackAction =
    when {
        isSaving -> ProjectEditorBackAction.Ignore
        isDirty -> ProjectEditorBackAction.ConfirmDiscard
        else -> ProjectEditorBackAction.NavigateBack
    }

// ─── Screen ───────────────────────────────────────────────────────────────────

/**
 * Shell that creates [ProjectEditorViewModel] via Koin and delegates to
 * [ProjectEditorContent]. This is the navigation-entry composable.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ProjectEditorScreen(
    projectId: ProjectId?,
    modifier: Modifier = Modifier,
) {
    val nav = LocalProjectsNavigator.current
    val viewModel: ProjectEditorViewModel = koinViewModel { parametersOf(projectId) }
    val state by viewModel.stateFlow.collectAsStateWithLifecycle()

    var showDiscard by remember { mutableStateOf(false) }

    val guardedBack: () -> Unit = {
        when (projectEditorBackAction(isSaving = state.saving, isDirty = state.isDirty)) {
            // A user Back during a save is ignored: the save owns the entry until
            // it settles. The programmatic NavigateBack from the save is separate.
            ProjectEditorBackAction.Ignore -> Unit

            ProjectEditorBackAction.ConfirmDiscard -> showDiscard = true

            ProjectEditorBackAction.NavigateBack -> nav.back()
        }
    }

    // The system back press goes through the same guard as the header's button.
    //
    // The screen keeps its own handler, and with it stays outside the platform's
    // predictive back: the back press *asks* ("discard changes?"), and a question
    // has no preview to draw (#3301).
    ImeAwareBackHandler { guardedBack() }

    if (showDiscard) {
        DiscardChangesDialog(
            onDiscard = {
                showDiscard = false
                nav.back()
            },
            onKeepEditing = { showDiscard = false },
        )
    }

    ProjectEditorContent(
        viewModel = viewModel,
        modifier = modifier,
        onBack = guardedBack,
        onNavigateBack = { nav.back() },
    )
}

// ─── Content — accepts VM as parameter (usable without Koin) ──────────────────

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ProjectEditorContent(
    viewModel: ProjectEditorViewModel,
    modifier: Modifier = Modifier,
    onBack: () -> Unit,
    onNavigateBack: () -> Unit,
) {
    val state by viewModel.stateFlow.collectAsStateWithLifecycle()
    val recentEmojis by viewModel.recentEmojis.collectAsStateWithLifecycle(persistentListOf())
    val overlay = rememberOverlayState<EditorSheet>()

    // The editor's fields push their text upstream asynchronously — the push is
    // observed, so it lands a beat after the keystroke. The save writes the project,
    // so it has to ask for the pushes to happen now, or it writes the text from before
    // the last keystroke.
    val nameFlush = remember { TextFieldFlush() }
    val descriptionFlush = remember { TextFieldFlush() }

    NotificationHost(
        events = viewModel.events,
        mapper = { it.toNotification() },
        onNavigateBack = onNavigateBack,
        modifier = Modifier.testTag(TestTags.PROJECT_EDITOR_NOTIFICATION_HOST),
    )

    if (state.loading) {
        LoadingIndicator()
        return
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            EditorTopBar(
                isEditMode = state.isEditMode,
                canSave = state.name.text.isNotBlank() && !state.saving,
                isSaving = state.saving,
                onBack = onBack,
                onSave = {
                    nameFlush.flush()
                    descriptionFlush.flush()
                    viewModel.onIntent(ProjectEditorIntent.Save)
                },
            )
        },
    ) { padding ->
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            // ── Identity: name + description ──────────────────────────────
            IdentitySection(
                nameSource = state.nameSource,
                descriptionSource = state.descriptionSource,
                errorMessage = state.errorMessage,
                onNameChanged = { viewModel.onIntent(ProjectEditorIntent.NameChanged(it)) },
                onDescriptionChanged = { viewModel.onIntent(ProjectEditorIntent.DescriptionChanged(it)) },
                nameFlush = nameFlush,
                descriptionFlush = descriptionFlush,
            )

            // ── Appearance: icon + color ─────────────────────────────────
            AppearanceSection(
                selectedColor = state.color,
                selectedIcon = state.icon,
                onColorSelected = { viewModel.onIntent(ProjectEditorIntent.ColorChanged(it)) },
                onIconPickerRequested = { overlay.show(EditorSheet.Icon) },
            )

            // ── Organization: parent project ────────────────────────────
            OrganizationSection(
                hasParent = state.parentId != null,
                onParentPickerRequested = { overlay.show(EditorSheet.Parent) },
            )
        }
    }

    if (state.errorMessage != null && !state.saving) {
        ErrorResultDialog(
            text = state.errorMessage ?: "",
            onDismiss = { viewModel.onIntent(ProjectEditorIntent.ErrorShown) },
        )
    }

    when (val sheet = overlay.sheet) {
        is EditorSheet.Icon -> {
            IconPickerSheetHost(
                visible = true,
                currentIcon = state.icon,
                recentEmojis = recentEmojis,
                onPick = { icon ->
                    viewModel.onIntent(ProjectEditorIntent.IconChanged(icon))
                    overlay.dismissSheet()
                },
                onDismiss = { overlay.dismissSheet() },
            )
        }

        is EditorSheet.Parent -> {
            ParentPickerSheetHost(
                visible = true,
                onPick = {
                    viewModel.onIntent(ProjectEditorIntent.ParentChanged(it))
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

private sealed interface EditorSheet {
    data object Icon : EditorSheet

    data object Parent : EditorSheet
}

// ─── Sheet hosts ─────────────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun IconPickerSheetHost(
    visible: Boolean,
    currentIcon: Emoji?,
    recentEmojis: ImmutableList<String>,
    onPick: (Emoji?) -> Unit,
    onDismiss: () -> Unit,
) {
    if (visible) {
        BottomSheetHost(onDismiss = onDismiss) {
            IconPickerSheet(
                currentIcon = currentIcon,
                recentEmojis = recentEmojis,
                onPick = onPick,
                onDismiss = onDismiss,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ParentPickerSheetHost(
    visible: Boolean,
    onPick: (ProjectId?) -> Unit,
    onDismiss: () -> Unit,
) {
    if (visible) {
        BottomSheetHost(onDismiss = onDismiss) {
            EditorParentPickerSheet(
                onPick = onPick,
                onDismiss = onDismiss,
            )
        }
    }
}

// ─── Content sections ─────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditorTopBar(
    isEditMode: Boolean,
    canSave: Boolean,
    isSaving: Boolean,
    onBack: () -> Unit,
    onSave: () -> Unit,
) {
    TopAppBar(
        title = {
            Text(
                if (isEditMode) "Edit Project" else "New Project",
                modifier = Modifier.testTag(TestTags.SHELL_BAR_TITLE),
            )
        },
        navigationIcon = {
            IconButton(
                onClick = onBack,
                modifier = Modifier.testTag(TestTags.PROJECT_EDITOR_BACK),
            ) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
            }
        },
        actions = {
            IconButton(
                onClick = onSave,
                enabled = canSave,
                modifier = Modifier.testTag(TestTags.PROJECT_EDITOR_SAVE),
            ) {
                // A save in flight shows progress in the button that started it,
                // the same way the task editor's save bar does.
                if (isSaving) {
                    com.singularity.todo.core.ui.components
                        .ButtonSpinner()
                } else {
                    Icon(Icons.Filled.Check, contentDescription = "Save")
                }
            }
        },
        // On Android the shell owns the only bar: this one publishes its title
        // and its back arrow to the shell. The arrow is the editor's own, so it
        // pops the nested projects graph — and it keeps the unsaved-changes
        // guard, which the shell's arrow does not know about.
        overrideShell = true,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun IdentitySection(
    nameSource: StaticText,
    descriptionSource: StaticText,
    errorMessage: String?,
    onNameChanged: (String) -> Unit,
    onDescriptionChanged: (String) -> Unit,
    nameFlush: TextFieldFlush? = null,
    descriptionFlush: TextFieldFlush? = null,
) {
    val nameState =
        rememberBridgedTextFieldState(
            source = nameSource,
            onTextChanged = onNameChanged,
            flush = nameFlush,
        )
    val descriptionState =
        rememberBridgedTextFieldState(
            source = descriptionSource,
            onTextChanged = onDescriptionChanged,
            flush = descriptionFlush,
        )

    OutlinedTextField(
        state = nameState,
        label = { Text("Project name") },
        isError = errorMessage != null,
        supportingText = errorMessage?.let { { Text(it, color = MaterialTheme.colorScheme.error) } },
        lineLimits = TextFieldLineLimits.SingleLine,
        modifier =
            Modifier
                .fillMaxWidth()
                .testTag(TestTags.PROJECT_EDITOR_NAME_INPUT)
                // A field being typed into owns the keyboard: the
                // app-wide shortcuts stand down while the caret is in it.
                .keyboardOwnedByTextEntry(),
    )

    OutlinedTextField(
        state = descriptionState,
        label = { Text("Description (optional)") },
        lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 3),
        modifier =
            Modifier
                .fillMaxWidth()
                .testTag(TestTags.PROJECT_EDITOR_DESCRIPTION_INPUT)
                // A field being typed into owns the keyboard: the
                // app-wide shortcuts stand down while the caret is in it.
                .keyboardOwnedByTextEntry(),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppearanceSection(
    selectedColor: Int,
    selectedIcon: Emoji?,
    onColorSelected: (Int) -> Unit,
    onIconPickerRequested: () -> Unit,
) {
    Text("Appearance", style = MaterialTheme.typography.titleSmall)

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Color selector
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ProjectColorPalette.all.forEach { color ->
                ColorSwatch(
                    color = Color(color),
                    name = "Colour ${ProjectColorPalette.nameOf(color)}",
                    selected = selectedColor == color,
                    onClick = { onColorSelected(color) },
                    size = 32.dp,
                ) {
                    if (selectedColor == color) {
                        Icon(
                            Icons.Filled.Check,
                            contentDescription = null,
                            modifier = Modifier.size(32.dp).padding(6.dp),
                        )
                    }
                }
            }
        }

        Spacer(Modifier.width(8.dp))

        FilterChip(
            selected = selectedIcon != null,
            onClick = onIconPickerRequested,
            label = {
                Text(
                    if (selectedIcon != null) "Emoji" else "Icon",
                )
            },
            leadingIcon = {
                ProjectIcon(
                    icon = selectedIcon,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    size = 16.dp,
                )
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OrganizationSection(
    hasParent: Boolean,
    onParentPickerRequested: () -> Unit,
) {
    Text("Organization", style = MaterialTheme.typography.titleSmall)

    FilterChip(
        selected = hasParent,
        onClick = onParentPickerRequested,
        label = { Text("Parent project") },
        leadingIcon = { Icon(Icons.Filled.Folder, contentDescription = null, modifier = Modifier.size(16.dp)) },
    )
}

// ─── Notification mapper ────────────────────────────────────────────────────────

private fun ProjectEditorUiEvent.toNotification(): Notification =
    when (this) {
        ProjectEditorUiEvent.NavigateBack -> Notification.NavigateBack
    }
