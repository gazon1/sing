package com.singularity.todo.feature.profile.presentation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.ConfirmActionDialog
import com.singularity.todo.core.ui.components.SettingsSection
import com.singularity.todo.core.ui.preview.PreviewThemed
import com.singularity.todo.core.ui.text.SelectableText
import com.singularity.todo.feature.auth.AuthIntent
import com.singularity.todo.feature.auth.AuthViewModel
import com.singularity.todo.feature.profile.Profile
import com.singularity.todo.feature.profile.preview.ProfilePreviewSamples
import com.singularity.todo.feature.settings.presentation.nav.LocalSettingsNavigator
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.account_active_profile
import singularity_todo.shared.generated.resources.account_attach
import singularity_todo.shared.generated.resources.account_attach_explanation
import singularity_todo.shared.generated.resources.account_change_password
import singularity_todo.shared.generated.resources.account_checking_session
import singularity_todo.shared.generated.resources.account_not_signed_in
import singularity_todo.shared.generated.resources.account_profiles
import singularity_todo.shared.generated.resources.account_security
import singularity_todo.shared.generated.resources.account_sign_out
import singularity_todo.shared.generated.resources.account_sign_out_anonymous
import singularity_todo.shared.generated.resources.account_sign_out_signed_in
import singularity_todo.shared.generated.resources.account_signed_in
import singularity_todo.shared.generated.resources.account_signed_in_as
import singularity_todo.shared.generated.resources.account_standalone_explanation
import singularity_todo.shared.generated.resources.account_switch_profile
import singularity_todo.shared.generated.resources.account_switch_profile_explanation
import singularity_todo.shared.generated.resources.account_title

@Composable
fun AccountSettingsScreen(
    modifier: Modifier = Modifier,
    vm: AccountSettingsViewModel = koinViewModel(),
) {
    val authVm: AuthViewModel = koinViewModel()
    val activeProfile by vm.activeProfile.collectAsStateWithLifecycle(initialValue = null)
    val session by authVm.session.collectAsStateWithLifecycle(initialValue = Session.Loading)
    val settingsNavigator = LocalSettingsNavigator.current
    var showSignOutConfirm by remember { mutableStateOf(false) }

    Column(
        modifier =
            modifier
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        activeProfile?.let { profile ->
            ActiveProfileSection(profile)
        }

        // The account the app is signed in to — or the fact that it is signed
        // in to none. The screen used to show two cards both titled "Account"
        // and never named the account, so a signed-in session and a signed-out
        // one looked the same.
        AccountStatusSection(session = session)

        // Change password — only shown for signed-in accounts.
        if (session is Session.SignedIn) {
            ChangePasswordSection(onChangePassword = { settingsNavigator.openChangePassword() })
        }

        ProfileSwitcherSection(onSwitchProfile = { settingsNavigator.openProfileSwitcher() })

        // Attach account — only shown for anonymous sessions.
        if (session is Session.Anonymous) {
            AttachAccountSection(onAttachAccount = { settingsNavigator.openAttachAccount() })
        }

        // Sign out — only for a session that has an account to sign out of. An
        // anonymous session has nothing to sign out of: the button there was an
        // enabled destructive action that signed out of nothing, and the card's
        // own wording had to explain that. The account card above already says
        // which state the session is in, and "Attach account" is the action an
        // anonymous session actually offers.
        if (session is Session.SignedIn) {
            SignOutSection(session = session, onSignOut = { showSignOutConfirm = true })
        }
    }

    if (showSignOutConfirm) {
        ConfirmActionDialog(
            title = stringResource(Res.string.account_sign_out),
            text = stringResource(signOutExplanation(session).res),
            confirmButtonText = stringResource(Res.string.account_sign_out),
            onConfirm = {
                showSignOutConfirm = false
                authVm.onIntent(AuthIntent.SignOut)
            },
            onDismiss = { showSignOutConfirm = false },
        )
    }
}

// ===== Preview =====

@Preview
@Composable
private fun AccountSettingsScreenLightPreview() =
    PreviewThemed(darkTheme = false, useSurface = false) {
        AccountSettingsScreenPreviewContent(
            activeProfile = ProfilePreviewSamples.previewProfile,
            onNavigateToProfileSwitcher = {},
            onChangePassword = {},
            onSignOut = {},
        )
    }

@Preview
@Composable
private fun AccountSettingsScreenDarkPreview() =
    PreviewThemed(darkTheme = true, useSurface = false) {
        AccountSettingsScreenPreviewContent(
            activeProfile = ProfilePreviewSamples.previewProfile,
            onNavigateToProfileSwitcher = {},
            onChangePassword = {},
            onSignOut = {},
        )
    }

/**
 * Stateless preview variant that takes an explicit callback instead of [LocalSettingsNavigator].
 * Mirrors the layout of [AccountSettingsScreen] without requiring the nav graph context.
 *
 * Public rather than internal because the desktop test module is a different
 * compilation and cannot see an `internal` declaration of this one — and the
 * screen it renders is the one that says who is signed in, so it is the one
 * worth a test.
 */
@Composable
fun AccountSettingsScreenPreviewContent(
    activeProfile: Profile?,
    onNavigateToProfileSwitcher: () -> Unit,
    onChangePassword: () -> Unit,
    onSignOut: () -> Unit,
    onAttachAccount: () -> Unit = {},
    session: Session =
        Session.SignedIn(
            userId =
                com.singularity.todo.core.ids.UserId
                    .fromString("preview-user-id"),
            email = "alice@example.com",
            accessToken = "preview-token",
            refreshToken = "preview-refresh",
        ),
    modifier: Modifier = Modifier,
) {
    Column(
        modifier =
            modifier
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        activeProfile?.let { profile ->
            ActiveProfileSection(profile)
        }

        AccountStatusSection(session = session)

        // Change password — only shown for signed-in accounts.
        if (session is Session.SignedIn) {
            ChangePasswordSection(onChangePassword = onChangePassword)
        }

        ProfileSwitcherSection(onSwitchProfile = onNavigateToProfileSwitcher)

        // Attach account — only shown for anonymous sessions.
        if (session is Session.Anonymous) {
            AttachAccountSection(onAttachAccount = onAttachAccount)
        }

        // Sign out — only for a session that has an account to sign out of.
        if (session is Session.SignedIn) {
            SignOutSection(session = session, onSignOut = onSignOut)
        }
    }
}

// ─── Sections ──────────────────────────────────────────────────────────────
//
// One definition per row of this screen, shared by [AccountSettingsScreen] and
// [AccountSettingsScreenPreviewContent]. The two used to drift — a label or a
// test tag changed in one was a divergence the other only revealed in a
// screenshot — so every row below is rendered by both.

@Composable
private fun ActiveProfileSection(profile: Profile) {
    SettingsSection(title = stringResource(Res.string.account_active_profile)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ProfileAvatar(profile = profile)
            Column {
                Text(
                    text = profile.name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = profile.id.value,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * The profile's emoji, or the person icon when the profile has none.
 *
 * The emoji field of the new-profile form is optional — only the name is
 * required — so a profile can legitimately have an empty one, and an empty
 * circle said nothing at all. The buttons next to it already fall back to
 * [Icons.Default.Person].
 */
@Composable
private fun ProfileAvatar(profile: Profile) {
    // The emoji-or-person fallback lives in the shared avatar component, so
    // this screen and the profile switcher cannot disagree about what a profile
    // with no emoji looks like.
    ProfileAvatar(emoji = profile.emoji)
}

/**
 * The account the app is signed in to — or the fact that it is signed in to
 * none.
 *
 * The screen used to hold two cards both titled "Account" and never named the
 * account, so a signed-in session and a signed-out one were not visually
 * distinguishable.
 */
@Composable
private fun AccountStatusSection(session: Session) {
    when (session) {
        is Session.SignedIn -> {
            SettingsSection(title = stringResource(Res.string.account_signed_in)) {
                Text(
                    text = stringResource(Res.string.account_signed_in_as),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SelectableText(
                    text = session.email,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.testTag(TestTags.AUTH_ACCOUNT_EMAIL),
                )
            }
        }

        is Session.Anonymous -> {
            SettingsSection(title = stringResource(Res.string.account_not_signed_in)) {
                // The title already says it; a second line saying it again
                // said nothing and made the card read as a stutter.
                SelectableText(
                    text = stringResource(Res.string.account_standalone_explanation),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }

        // The session is not known yet. The card used to be absent in this
        // state, so it appeared out of nothing once the session resolved; now it
        // says that it is looking. The action cards below it (security, attach
        // account, sign out) belong to a known state and still arrive with it.
        Session.Loading -> {
            SettingsSection(title = stringResource(Res.string.account_title)) {
                Text(
                    text = stringResource(Res.string.account_checking_session),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // A signed-out session never reaches this screen — the auth guard
        // shows the sign-in screen instead.
        Session.SignedOut -> {
            // Nothing to say about an account that is not there.
        }
    }
}

/** Change password — only shown for signed-in accounts. */
@Composable
private fun ChangePasswordSection(onChangePassword: () -> Unit) {
    SettingsSection(title = stringResource(Res.string.account_security)) {
        FilledTonalButton(
            onClick = onChangePassword,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.Default.Person, contentDescription = null)
            Text(
                text = stringResource(Res.string.account_change_password),
                modifier = Modifier.padding(start = 8.dp, end = 8.dp),
            )
            Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null)
        }
    }
}

@Composable
private fun ProfileSwitcherSection(onSwitchProfile: () -> Unit) {
    SettingsSection(title = stringResource(Res.string.account_profiles)) {
        FilledTonalButton(
            onClick = onSwitchProfile,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.Default.Person, contentDescription = null)
            Text(
                text = stringResource(Res.string.account_switch_profile),
                modifier = Modifier.padding(start = 8.dp, end = 8.dp),
            )
            Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null)
        }
        SelectableText(
            text = stringResource(Res.string.account_switch_profile_explanation),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

/** Attach account — only shown for anonymous sessions. */
@Composable
private fun AttachAccountSection(onAttachAccount: () -> Unit) {
    SettingsSection(title = stringResource(Res.string.account_attach)) {
        FilledTonalButton(
            onClick = onAttachAccount,
            modifier = Modifier.fillMaxWidth().testTag(TestTags.AUTH_ATTACH_ACCOUNT_BUTTON),
        ) {
            Icon(Icons.Default.Add, contentDescription = null)
            Text(
                text = stringResource(Res.string.account_attach),
                modifier = Modifier.padding(start = 8.dp, end = 8.dp),
            )
            Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null)
        }
        SelectableText(
            text = stringResource(Res.string.account_attach_explanation),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

@Composable
private fun SignOutSection(
    session: Session,
    onSignOut: () -> Unit,
) {
    SettingsSection(title = stringResource(Res.string.account_sign_out)) {
        FilledTonalButton(
            onClick = onSignOut,
            modifier = Modifier.fillMaxWidth().testTag(TestTags.AUTH_SIGN_OUT_BUTTON),
        ) {
            Icon(Icons.AutoMirrored.Filled.ExitToApp, contentDescription = null)
            Text(
                text = stringResource(Res.string.account_sign_out),
                modifier = Modifier.padding(start = 8.dp, end = 8.dp),
            )
        }
        SelectableText(
            text = stringResource(signOutExplanation(session).res),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

/**
 * What signing out will do — and that is not the same sentence when there is
 * no account to be signed out of.
 *
 * The card is drawn only for a signed-in session, so this is usually the
 * signed-in sentence. The other one is still reachable: the confirmation
 * dialog is open, and the session ends underneath it — the token is revoked,
 * the account is detached — so the sentence has to be true of the session the
 * dialog is about to act on, not of the one the screen was drawn for.
 *
 * It is public rather than private because it is the whole of the two-state
 * distinction on this screen: `SignOutExplanationTest` (desktopApp) asserts
 * that the signed-in sentence and the anonymous one differ, and a private
 * function could only be checked by reading it.
 *
 * The two sentences are resources, so the choice is a choice of *which*
 * resource — and the choice itself is what the test can see, without a
 * composition context to read a string out of.
 */
fun signOutExplanation(session: Session): SignOutExplanation =
    when (session) {
        is Session.SignedIn -> SignOutExplanation.SignedIn
        Session.Loading, Session.SignedOut, is Session.Anonymous -> SignOutExplanation.Anonymous
    }

/**
 * What signing out will say — one of two sentences, whichever fits the
 * session the sign-out is about to act on.
 *
 * The sentences themselves live in the resource bundle, so they are said in
 * the language the screen is drawn in.
 */
enum class SignOutExplanation(val res: StringResource) {
    SignedIn(Res.string.account_sign_out_signed_in),
    Anonymous(Res.string.account_sign_out_anonymous),
}
