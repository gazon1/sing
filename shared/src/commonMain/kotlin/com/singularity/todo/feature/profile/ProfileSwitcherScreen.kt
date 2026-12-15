package com.singularity.todo.feature.profile

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.singularity.todo.core.refresh.RefreshableContent
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.LoadingIndicator
import com.singularity.todo.core.ui.components.TopAppBar
import com.singularity.todo.core.ui.mapTestTagsAsResourceIds
import com.singularity.todo.core.ui.preview.PreviewThemed
import com.singularity.todo.core.ui.textfields.maxLengthTransformation
import com.singularity.todo.core.ui.theme.ProfileIdentityColors
import com.singularity.todo.core.ui.touchTarget
import com.singularity.todo.feature.profile.presentation.ProfileAvatar
import com.singularity.todo.feature.profile.preview.PreviewProfileRepository
import kotlinx.collections.immutable.ImmutableList
import org.koin.compose.viewmodel.koinViewModel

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
                title = { Text("Profiles") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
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
                text = "Profiles",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
            FilledTonalButton(
                onClick = onCreateClick,
                modifier = Modifier.testTag(TestTags.PROFILE_CREATE_BUTTON),
            ) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text("New")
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
        title = { Text("Delete profile?") },
        text = { Text("\"${profile.name}\" will be permanently deleted. This cannot be undone.") },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text("Delete", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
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
                .clickable { onSelect() },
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
                        text = "Default",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (isActive) {
                Icon(
                    Icons.Default.Check,
                    contentDescription = "Active",
                    tint = MaterialTheme.colorScheme.primary,
                )
            }

            if (onDelete != null) {
                IconButton(onClick = onDelete) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = "Delete",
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
        title = { Text("New Profile") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    state = nameState,
                    label = { Text("Name") },
                    lineLimits = TextFieldLineLimits.SingleLine,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .testTag(TestTags.PROFILE_CREATE_NAME_INPUT)
                            .mapTestTagsAsResourceIds(),
                )
                OutlinedTextField(
                    state = emojiState,
                    label = { Text("Emoji") },
                    lineLimits = TextFieldLineLimits.SingleLine,
                    // The whole edit is rejected when the result would be longer than
                    // two characters, exactly as the old onValueChange guard did —
                    // truncation would silently change what a paste produces.
                    inputTransformation = maxLengthTransformation(maxLength = 2),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ProfileIdentityColors.ordered.forEachIndexed { idx, color ->
                        Box(
                            modifier =
                                Modifier
                                    .touchTarget()
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .background(color)
                                    // A circle of colour is a button a screen reader has to be
                                    // able to name — it carries no text, and the check inside
                                    // is decorative.
                                    .semantics {
                                        contentDescription = "Colour ${ProfileIdentityColors.nameOf(color)}" +
                                            if (idx == colorIdx) ", selected" else ""
                                    }.clickable { colorIdx = idx },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (idx == colorIdx) {
                                Icon(
                                    Icons.Default.Check,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }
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
                Text("Create")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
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
