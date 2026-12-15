package com.singularity.todo.feature.profile.presentation

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.singularity.todo.feature.profile.preview.ProfilePreviewSamples

/**
 * The account section as it renders without a Koin graph.
 *
 * The settings preview needs the account tab drawn, and the account feature
 * owns what it looks like — so the feature publishes the shape, and the host
 * does not have to name the profile and session types to draw it (ADR
 * `2026-12-13-the-settings-host-composes-features-through-their-entry-points`).
 */
@Composable
fun AccountSettingsPreview(modifier: Modifier = Modifier) {
    AccountSettingsScreenPreviewContent(
        activeProfile = ProfilePreviewSamples.previewProfile,
        onNavigateToProfileSwitcher = {},
        onChangePassword = {},
        onSignOut = {},
        modifier = modifier,
    )
}
