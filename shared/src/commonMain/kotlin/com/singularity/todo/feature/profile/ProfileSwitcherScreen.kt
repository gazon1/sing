package com.singularity.todo.feature.profile

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.singularity.todo.core.refresh.RefreshableContent
import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.LoadingIndicator
import com.singularity.todo.core.ui.components.PendingSyncMarker
import com.singularity.todo.core.ui.components.TopAppBar
import com.singularity.todo.core.ui.focus.keyboardOwnedByTextEntry
import com.singularity.todo.core.ui.mapTestTagsAsResourceIds
import com.singularity.todo.core.ui.preview.PreviewThemed
import com.singularity.todo.core.ui.textfields.maxLengthTransformation
import com.singularity.todo.core.ui.theme.ProfileIdentityColors
import com.singularity.todo.feature.profile.presentation.ProfileAvatar
import com.singularity.todo.feature.profile.presentation.ProfileColorSwatches
import com.singularity.todo.feature.profile.preview.PreviewProfileRepository
import kotlinx.collections.immutable.ImmutableList
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.action_cancel
import singularity_todo.shared.generated.resources.action_create
import singularity_todo.shared.generated.resources.action_delete
import singularity_todo.shared.generated.resources.back
import singularity_todo.shared.generated.resources.profile_active
import singularity_todo.shared.generated.resources.profile_default
import singularity_todo.shared.generated.resources.profile_delete_message
import singularity_todo.shared.generated.resources.profile_delete_title
import singularity_todo.shared.generated.resources.profile_emoji
import singularity_todo.shared.generated.resources.profile_name
import singularity_todo.shared.generated.resources.profile_new
import singularity_todo.shared.generated.resources.profile_new_profile
import singularity_todo.shared.generated.resources.profile_profiles

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfileSwitcherScreen(
    modifier: Modifier = Modifier,
    onBack: () -> Unit = {},
) {
    val viewModel: ProfileSwitcherViewModel = koinViewModel()
    ProfileSwitcherContent(viewModel = viewModel, modifier = modifier, onBack = onBack)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProfileSwitcherContent(
    viewModel: ProfileSwitcherViewModel,
    modifier: Modifier = Modifier,
    onBack: () -> Unit = {},
) {
    val state by viewModel.stateFlow.collectAsStateWithLifecycle()
    var showCreateDialog by remember { mutableStateOf(false) }
    var profileToDelete by remember { mutableStateOf<Profile?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }

    // A failure the user has to be told about: the delete that was stopped
    // because its queue could not be counted, a profile that could not be
    // deleted, a switch that did not happen. The ViewModel puts the message in
    // its state; this is where the user reads it.
    LaunchedEffect(state.errorMessage) {
        val message = state.errorMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        viewModel.onIntent(ProfileSwitcherIntent.DismissError)
    }

    if (state.isLoading) {
        LoadingIndicator(modifier = modifier)
        return
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.profile_profiles)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(Res.string.back),
                        )
                    }
                },
            )
        },
    ) { padding ->
        RefreshableContent {
            ProfileListContent(
                profiles = state.profiles,
                activeProfileId = state.activeProfileId,
                modifier = modifier.padding(padding),
                onSelect = { viewModel.onIntent(ProfileSwitcherIntent.SwitchTo(it)) },
                onDeleteRequest = { profileToDelete = it },
                onCreateClick = { showCreateDialog = true },
            )
        }
    }

    if (showCreateDialog) {
        CreateProfileDialog(
            onDismiss = { showCreateDialog = false },
            onCreate = { name, emoji, colorIdx ->
                viewModel.onIntent(ProfileSwitcherIntent.Create(name, emoji, colorIdx))
                showCreateDialog = false
            },
        )
    }

    profileToDelete?.let { profile ->
        DeleteProfileDialog(
            profile = profile,
            onDismiss = { profileToDelete = null },
            onConfirm = {
                viewModel.onIntent(ProfileSwitcherIntent.Delete(profile.id))
                profileToDelete = null
            },
        )
    }

    // The delete that is held back: the profile holds changes the server has
    // not seen, and they go with it. The user is told how many, and decides.
    state.deleteWarning?.let { warning ->
        UnsentChangesDialog(
            warning = warning,
            onDismiss = { viewModel.onIntent(ProfileSwitcherIntent.DismissDeleteWarning) },
            onConfirm = { viewModel.onIntent(ProfileSwitcherIntent.ConfirmDelete(warning.profileId)) },
        )
    }
}

/**
 * The warning that stands between a profile and its deletion.
 *
 * It says what would be lost — the changes that are still waiting to be sent —
 * and offers both answers: keep the profile, or delete it and lose them.
 */
@Composable
private fun UnsentChangesDialog(
    warning: ProfileDeleteWarning,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val changes = warning.unsentChanges
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Unsent changes") },
        text = {
            Text(
                "\"${warning.profileName}\" has $changes change${if (changes == 1) "" else "s"} " +
                    "that have not been sent yet. Deleting the profile now loses ${if (changes == 1) "it" else "them"}.",
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text("Delete anyway", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Keep profile") }
        },
    )
}

@Composable
private fun ProfileListContent(
    profiles: ImmutableList<Profile>,
    activeProfileId: ProfileId,
    modifier: Modifier = Modifier,
    onSelect: (ProfileId) -> Unit,
    onDeleteRequest: (Profile) -> Unit,
    onCreateClick: () -> Unit,
) {
    Column(
        modifier =
            modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(Res.string.profile_profiles),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
            FilledTonalButton(
                onClick = onCreateClick,
                modifier = Modifier.testTag(TestTags.PROFILE_CREATE_BUTTON),
            ) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(Res.string.profile_new))
            }
        }

        Spacer(Modifier.height(16.dp))

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(profiles, key = { it.id.value }) { profile ->
                ProfileCard(
                    profile = profile,
                    isActive = profile.id == activeProfileId,
                    onSelect = { onSelect(profile.id) },
                    onDelete =
                        if (!profile.isDefault && profiles.size > 1) {
                            { onDeleteRequest(profile) }
                        } else {
                            null
                        },
                )
            }
        }
    }
}

@Composable
private fun DeleteProfileDialog(
    profile: Profile,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.profile_delete_title)) },
        text = { Text(stringResource(Res.string.profile_delete_message, profile.name)) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(Res.string.action_delete), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(Res.string.action_cancel)) }
        },
    )
}

@Composable
private fun ProfileCard(
    profile: Profile,
    isActive: Boolean,
    onSelect: () -> Unit,
    onDelete: (() -> Unit)?,
) {
    Card(
        modifier =
            Modifier
                .fillMaxWidth()
                .testTag(TestTags.profileItem(profile.name))
                .clickable(role = Role.Button) { onSelect() },
        colors =
            if (isActive) {
                androidx.compose.material3.CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                )
            } else {
                androidx.compose.material3.CardDefaults
                    .cardColors()
            },
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // The emoji-or-person fallback is shared with the account screen,
            // so a profile with no emoji still shows an avatar here.
            ProfileAvatar(
                emoji = profile.emoji,
                backgroundColor = ProfileIdentityColors.at(profile.colorIdx),
            )

            Spacer(Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = profile.name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                )
                if (profile.isDefault) {
                    Text(
                        text = stringResource(Res.string.profile_default),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            PendingSyncMarker(DocType.Profile, profile.id.value)
            if (isActive) {
                Icon(
                    Icons.Default.Check,
                    contentDescription = stringResource(Res.string.profile_active),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }

            if (onDelete != null) {
                IconButton(onClick = onDelete) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = stringResource(Res.string.action_delete),
                        tint = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

@Composable
private fun CreateProfileDialog(
    onDismiss: () -> Unit,
    onCreate: (name: String, emoji: String, colorIdx: Int) -> Unit,
) {
    val nameState = rememberTextFieldState()
    val emojiState = rememberTextFieldState("🤖")
    var colorIdx by remember { mutableIntStateOf(1) }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.mapTestTagsAsResourceIds(),
        title = { Text(stringResource(Res.string.profile_new_profile)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    state = nameState,
                    label = { Text(stringResource(Res.string.profile_name)) },
                    lineLimits = TextFieldLineLimits.SingleLine,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .testTag(TestTags.PROFILE_CREATE_NAME_INPUT)
                            .mapTestTagsAsResourceIds()
                            // A field being typed into owns the keyboard: the
                            // app-wide shortcuts stand down while the caret is in it.
                            .keyboardOwnedByTextEntry(),
                )
                OutlinedTextField(
                    state = emojiState,
                    label = { Text(stringResource(Res.string.profile_emoji)) },
                    lineLimits = TextFieldLineLimits.SingleLine,
                    // The whole edit is rejected when the result would be longer than
                    // two characters, exactly as the old onValueChange guard did —
                    // truncation would silently change what a paste produces.
                    inputTransformation = maxLengthTransformation(maxLength = 2),
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            // A field being typed into owns the keyboard: the
                            // app-wide shortcuts stand down while the caret is in it.
                            .keyboardOwnedByTextEntry(),
                )
                ProfileColorSwatches(
                    selectedIndex = colorIdx,
                    onSelect = { colorIdx = it },
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onCreate(nameState.text.toString(), emojiState.text.toString(), colorIdx)
                },
                enabled = nameState.text.isNotBlank(),
                // A dialog is its own Android window: the app-root
                // testTagsAsResourceId does not reach it, so an unexposed tag is
                // invisible to Maestro. See Modifier.mapTestTagsAsResourceIds.
                modifier =
                    Modifier
                        .testTag(TestTags.Dialog.CONFIRM)
                        .mapTestTagsAsResourceIds(),
            ) {
                Text(stringResource(Res.string.action_create))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(Res.string.action_cancel)) }
        },
    )
}

// Preview pattern: construct VM with Fake* deps directly
@androidx.compose.ui.tooling.preview.Preview
@Suppress("VIEW_MODEL_IN_COMPOSABLE", "ViewModelConstructorInComposable")
@Composable
private fun ProfileSwitcherScreenPreview() =
    PreviewThemed {
        val fakeProfileRepo = PreviewProfileRepository
        val vm =
            ProfileSwitcherViewModel(
                profileRepository = fakeProfileRepo,
                clock =
                    object : kotlin.time.Clock {
                        override fun now() = kotlin.time.Instant.fromEpochMilliseconds(0)
                    },
            )
        ProfileSwitcherContent(viewModel = vm)
    }

@androidx.compose.ui.tooling.preview.Preview
@Suppress("VIEW_MODEL_IN_COMPOSABLE", "ViewModelConstructorInComposable")
@Composable
private fun ProfileSwitcherScreenDarkPreview() =
    PreviewThemed(darkTheme = true) {
        val vm =
            ProfileSwitcherViewModel(
                profileRepository = PreviewProfileRepository,
                clock =
                    object : kotlin.time.Clock {
                        override fun now() = kotlin.time.Instant.fromEpochMilliseconds(0)
                    },
            )
        ProfileSwitcherContent(viewModel = vm)
    }
