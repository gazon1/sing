package com.singularity.todo.feature.calendarSync.presentation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.SettingsSection
import com.singularity.todo.core.ui.components.SettingsSwitchRow
import com.singularity.todo.core.ui.focus.keyboardOwnedByTextEntry
import com.singularity.todo.core.ui.text.SelectableText
import com.singularity.todo.core.ui.textfields.TextFieldFlush
import com.singularity.todo.core.ui.textfields.rememberBridgedTextFieldState
import com.singularity.todo.feature.calendarSync.auth.GoogleAuthorization
import com.singularity.todo.feature.calendarSync.auth.rememberGoogleConsent
import com.singularity.todo.feature.calendarSync.domain.model.CalendarSyncStatus
import com.singularity.todo.feature.calendarSync.domain.model.GoogleCalendarSummary
import com.singularity.todo.feature.calendarSync.permission.rememberCalendarPermissionRequester
import com.singularity.todo.feature.calendarSync.presentation.CalendarProvider.Google
import com.singularity.todo.feature.calendarSync.presentation.CalendarProvider.SystemCalendar
import com.singularity.todo.feature.calendarSync.presentation.CalendarSyncIntent.ConnectGoogle
import com.singularity.todo.feature.calendarSync.presentation.CalendarSyncIntent.GoogleAuthorizationCompleted
import com.singularity.todo.feature.calendarSync.presentation.CalendarSyncIntent.GoogleAuthorizationFailed
import com.singularity.todo.feature.calendarSync.presentation.CalendarSyncIntent.LoadCalendars
import com.singularity.todo.feature.calendarSync.presentation.CalendarSyncIntent.SaveGoogleClientId
import com.singularity.todo.feature.calendarSync.presentation.CalendarSyncIntent.SelectAppPackage
import com.singularity.todo.feature.calendarSync.presentation.CalendarSyncIntent.SelectCalendar
import com.singularity.todo.feature.calendarSync.presentation.CalendarSyncIntent.SelectGoogleCalendar
import com.singularity.todo.feature.calendarSync.presentation.CalendarSyncIntent.SelectProvider
import com.singularity.todo.feature.calendarSync.presentation.CalendarSyncIntent.SetEnabled
import com.singularity.todo.feature.calendarSync.presentation.CalendarSyncIntent.SetGoogleClientId
import com.singularity.todo.feature.calendarSync.presentation.CalendarSyncIntent.SetGoogleConnected
import com.singularity.todo.feature.calendarSync.presentation.CalendarSyncIntent.SetImportFromGoogle
import com.singularity.todo.feature.calendarSync.presentation.CalendarSyncIntent.SyncGoogleNow
import com.singularity.todo.feature.calendarSync.presentation.CalendarSyncIntent.SyncNow
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.koin.compose.viewmodel.koinViewModel
import kotlin.time.Duration

/**
 * Calendar sync settings screen.
 *
 * Allows the user to:
 * 1. Choose which calendar the feature talks to — the device's system calendar or Google
 * 2. Grant READ/WRITE_CALENDAR permissions (system calendar only, on first visit)
 * 3. Enable/disable sync, pick the target calendar, and trigger a manual sync
 *
 * Integrated into the Settings tab via [com.singularity.todo.feature.settings.SettingsScreen].
 */
@Composable
fun CalendarSyncSettingsScreen(modifier: Modifier = Modifier) {
    val viewModel: CalendarSyncViewModel = koinViewModel()
    val state by viewModel.stateFlow.collectAsStateWithLifecycle()

    val permissionRequester = rememberCalendarPermissionRequester()
    val googleConsent = rememberGoogleConsent(state.googleConfiguredClientId)

    LaunchedEffect(Unit) {
        viewModel.onIntent(LoadCalendars)
    }

    // The consent is a platform activity, so the screen owns the launcher and the
    // ViewModel owns the state: the ViewModel asks through `googleAuthorizationRequest`,
    // and the answer comes back as an intent. The same split the calendar permission
    // uses, for the same reason — the thing that has to run is a platform thing.
    val authorizationRequest = state.googleAuthorizationRequest
    LaunchedEffect(authorizationRequest, googleConsent) {
        val request =
            authorizationRequest
                ?: return@LaunchedEffect
        googleConsent.authorize(
            clientId = request.clientId,
            scopes = request.scopes,
            expectedState = request.state,
            buildUrl = { redirectUri ->
                GoogleAuthorization.buildUrl(
                    clientId = request.clientId,
                    redirectUri = redirectUri,
                    scopes = request.scopes,
                    codeChallenge = request.codeChallenge,
                    state = request.state,
                )
            },
        ) { result ->
            result
                .onSuccess { grant -> viewModel.onIntent(GoogleAuthorizationCompleted(grant)) }
                .onFailure { error ->
                    viewModel.onIntent(
                        GoogleAuthorizationFailed(
                            error.message
                                ?: "The Google sign-in did not finish",
                        ),
                    )
                }
        }
    }

    Column(
        modifier =
            modifier
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // ─── Provider selector ───────────────────────────────────────────
        // Always rendered, above both halves. It is the only part of this screen a desktop
        // user needs: Google works there and the system calendar does not, so a gate that
        // ran before the selector would hide the one working option behind an
        // "Android only" message.
        ProviderSelector(
            selected = state.provider,
            onSelect = { viewModel.onIntent(SelectProvider(it)) },
        )

        if (state.provider == Google) {
            GoogleCalendarPanel(
                state = state,
                onIntent = viewModel::onIntent,
                // The consent is the platform's own answer to whether a grant can be
                // asked for here, and the button that starts it reads it.
                consentSupported = googleConsent.isSupported,
            )
        } else {
            SystemCalendarPanel(
                state = state,
                // The port is the authority on whether the system calendar can be
                // reached here; the permission requester answers a different
                // question — whether this device may ask for the permission.
                isSupported = state.deviceSyncSupported,
                hasPermissions = permissionRequester.hasPermissions,
                onRequestPermission = { permissionRequester.requestPermissions() },
                onIntent = viewModel::onIntent,
            )
        }
    }
}

/**
 * The two-way choice between the device calendar and Google, as a segmented row.
 *
 * Segmented rather than a switch: the two are alternatives, not a strength of one, and a
 * switch would need a legend to say which way is which.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProviderSelector(
    selected: CalendarProvider,
    onSelect: (CalendarProvider) -> Unit,
) {
    SettingsSection(title = "Calendar Sync") {
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            CalendarProvider.entries.forEachIndexed { index, provider ->
                SegmentedButton(
                    selected = selected == provider,
                    onClick = { onSelect(provider) },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = CalendarProvider.entries.size),
                    label = { Text(providerLabel(provider)) },
                    // SegmentedButton exposes no testTag parameter, so the tag goes on
                    // the label the user reads. Keyed by that label rather than by the
                    // enum so a selector addresses what is on screen; a test asserting
                    // "Google Calendar is offered" then also fails if the label is lost.
                    modifier = Modifier.testTag(TestTags.CalendarSync.providerSegment(providerLabel(provider))),
                )
            }
        }
    }
}

/** Segmented-button labels. Short, because the row splits the width in two. */
private fun providerLabel(provider: CalendarProvider): String =
    when (provider) {
        SystemCalendar -> "System calendar"
        Google -> "Google Calendar"
    }

/**
 * "Last synced 06 Oct 2026 02:14", in the device's own zone.
 *
 * Extracted rather than inlined so the Google half formats its own timestamp exactly the way
 * the system half does. Two spellings of "when did this last run" on one screen would drift,
 * and a reader would be left comparing two formats to work out whether they meant different
 * things.
 */
private fun formatGoogleSyncTime(at: kotlin.time.Instant): String {
    val local = at.toLocalDateTime(TimeZone.currentSystemDefault())
    val month =
        local.month.name
            .lowercase()
            .replaceFirstChar { it.uppercase() }
            .take(3)
    val hour =
        local.hour
            .toString()
            .padStart(2, '0')
    val minute =
        local.minute
            .toString()
            .padStart(2, '0')
    return "$month ${local.day}, ${local.year} $hour:$minute"
}

/**
 * The system-calendar half, including both gates that used to guard the whole screen.
 *
 * The gates belong here rather than at the top of the screen: they are questions about the
 * device calendar, and Google neither asks for nor needs them. Run before the provider
 * choice, a desktop user would have been shown a permission prompt for a feature that
 * cannot work on their platform, and the working alternative was never reachable.
 *
 * @param isSupported The platform gate: whether the permission requester can reach the
 *   system calendar at all. False on desktop.
 * @param onRequestPermission Launches the system dialog.
 * @param onIntent Dispatches into the ViewModel.
 */
@Composable
private fun SystemCalendarPanel(
    state: CalendarSyncUiState,
    isSupported: Boolean,
    hasPermissions: Boolean,
    onRequestPermission: () -> Unit,
    onIntent: (CalendarSyncIntent) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        // ─── Platform support gate ───────────────────────────────────────
        // Checked before the permission gate on purpose. On desktop the permission
        // requester now reports "unsupported" rather than a fabricated `true`, and the
        // controls below it would render over no-op repositories — an empty calendar
        // list and an enable switch that only appeared to work. Saying so plainly is
        // better than a panel that lies.
        if (!isSupported) {
            UnavailableOnThisPlatform()
            return@Column
        }

        // ─── Permission gate ─────────────────────────────────────────────
        if (!hasPermissions) {
            PermissionGate(onRequestPermission = onRequestPermission)
            return@Column
        }

        SystemCalendarControls(state = state, onIntent = onIntent)
    }
}

/**
 * The system-calendar controls, unchanged in behaviour from before the provider selector
 * existed — including the enable gate on everything below it, so a disabled sync does not
 * present choices that nothing will act on.
 */
@Composable
private fun SystemCalendarControls(
    state: CalendarSyncUiState,
    onIntent: (CalendarSyncIntent) -> Unit,
) {
    // ─── Enable toggle ──────────────────────────────────────────────────
    SettingsSection(title = "System Calendar Sync") {
        SettingsSwitchRow(
            title = "Enable Sync",
            subtitle = "One-way: tasks sync to your system calendar",
            testTag = TestTags.CalendarSync.SYSTEM_ENABLE_SWITCH,
            checked = state.isEnabled,
            onCheckedChange = { onIntent(SetEnabled(it)) },
        )
    }

    // ─── Calendar app picker ─────────────────────────────────────────────
    if (state.isEnabled) {
        CalendarAppPicker(
            selectedAppPackage = state.selectedAppPackage,
            availableApps = state.availableApps,
            onSelectApp = { onIntent(SelectAppPackage(it)) },
            modifier = Modifier.testTag(TestTags.CalendarSync.SYSTEM_CALENDAR_APP_SECTION),
        )
    }

    // ─── Calendar selection ──────────────────────────────────────────────
    if (state.isEnabled) {
        SystemTargetCalendarSection(state = state, onIntent = onIntent)
    }

    // ─── Status ────────────────────────────────────────────────────────
    if (state.isEnabled) {
        SystemStatusSections(state = state, onIntent = onIntent)
    }
}

/** The device calendar to write into, chosen from the calendars the platform reports. */
@Composable
private fun SystemTargetCalendarSection(
    state: CalendarSyncUiState,
    onIntent: (CalendarSyncIntent) -> Unit,
) {
    SettingsSection(title = "Target Calendar") {
        if (state.availableCalendars.isEmpty() && state.isLoading) {
            Text(
                text = "Loading calendars...",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(vertical = 8.dp),
            )
        } else if (state.availableCalendars.isEmpty()) {
            Text(
                text = "No calendars available",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(vertical = 8.dp),
            )
        } else {
            state.availableCalendars.forEach { (id, name) ->
                RadioRow(
                    label = name,
                    selected = state.selectedCalendarId == id,
                    onClick = { onIntent(SelectCalendar(id)) },
                )
            }
        }
    }
}

/** Status and explanatory copy, kept together because both describe the device calendar. */
@Composable
private fun SystemStatusSections(
    state: CalendarSyncUiState,
    onIntent: (CalendarSyncIntent) -> Unit,
) {
    SettingsSection(title = "Status") {
        Text(
            text = systemStatusText(state.status),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(vertical = 4.dp),
        )

        Button(
            onClick = { onIntent(SyncNow) },
            enabled = state.status !is CalendarSyncStatus.Syncing,
            modifier =
                Modifier
                    .testTag(TestTags.CalendarSync.SYSTEM_SYNC_NOW_BUTTON)
                    .padding(top = 8.dp),
        ) {
            Text("Sync Now")
        }
    }

    // ─── Info ─────────────────────────────────────────────────────────
    SettingsSection(title = "About") {
        Text(
            text =
                "Syncs task title, due date, due time, and recurrence to your system calendar " +
                    "as all-day or timed events. Deep-links back to this app are embedded in the event description.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * The device calendar's own status line.
 *
 * Extracted so the shared "Sync Now" wording has exactly one rendering per provider: this
 * text reports what the *system* half last did, and presenting it as Google's status would
 * be a claim about a different calendar.
 */
private fun systemStatusText(status: CalendarSyncStatus): String =
    when (status) {
        is CalendarSyncStatus.Disabled -> {
            "Disabled"
        }

        is CalendarSyncStatus.Idle -> {
            val date =
                status.lastSyncedAt?.let { ts ->
                    val instant = kotlin.time.Instant.fromEpochMilliseconds(ts)
                    val local = instant.toLocalDateTime(TimeZone.currentSystemDefault())
                    val month =
                        local.month.name
                            .lowercase()
                            .replaceFirstChar { it.uppercase() }
                            .take(3)
                    val hour =
                        local.hour
                            .toString()
                            .padStart(2, '0')
                    val minute =
                        local.minute
                            .toString()
                            .padStart(2, '0')
                    "$month ${local.day}, ${local.year} $hour:$minute"
                }
                    ?: "Never"
            "Last synced: $date"
        }

        is CalendarSyncStatus.Syncing -> {
            "Syncing..."
        }

        is CalendarSyncStatus.Failed -> {
            "Failed: ${status.reason}"
        }
    }

/**
 * The Google half, which needs neither the device calendar nor its permission.
 *
 * Every branch here is a state the user can actually be in, and each one says what is
 * missing rather than rendering a control that does nothing: not connected, connected but
 * unable to renew, connected with no calendar chosen, connected and waiting on the list.
 */
@Composable
private fun GoogleCalendarPanel(
    state: CalendarSyncUiState,
    onIntent: (CalendarSyncIntent) -> Unit,
    consentSupported: Boolean,
) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        // The client id comes first because the sign-in needs it: a user who presses
        // "Connect" without one gets an error from Google's own page, which names
        // neither the setting nor where it belongs.
        GoogleClientIdSection(state = state, onIntent = onIntent)

        GoogleAccountSection(state = state, onIntent = onIntent, consentSupported = consentSupported)

        if (state.googleConnected) {
            GoogleCalendarPickerSection(state = state, onIntent = onIntent)
            GoogleImportSection(state = state, onIntent = onIntent)
        }

        GoogleSyncSection(state = state, onIntent = onIntent)
    }
}

/**
 * The OAuth client id the sign-in uses.
 *
 * ## Why the user can set it
 *
 * A client id is not a secret — it ships inside every copy of the app that uses
 * it, and Google's own guidance is that the client secret that goes with an
 * installed client is not confidential either. What the client id *does*
 * decide is which Google Cloud project the app talks to, and therefore whose
 * calendar the sync writes into. That is the user's choice, not the packager's,
 * so the field is here rather than only in a build file.
 *
 * ## Why it is its own section
 *
 * The client id is needed *before* the sign-in, not after it, and a user who
 * has never been to the Google Cloud console needs to read what to do. Keeping
 * it inside the account section would bury it under a button that cannot work
 * without it.
 */
@Composable
private fun GoogleClientIdSection(
    state: CalendarSyncUiState,
    onIntent: (CalendarSyncIntent) -> Unit,
) {
    // Bridged, not anchored: the field is editable, and the ViewModel needs the
    // text while the user types it — the bridge keeps the two in step. The value
    // is a *draft* until the button says otherwise, so a keystroke never writes
    // to the keystore; only the save does.
    val clientIdFlush = remember { TextFieldFlush() }
    val clientIdState =
        rememberBridgedTextFieldState(
            source = state.googleClientIdSource,
            onTextChanged = { onIntent(SetGoogleClientId(it)) },
            flush = clientIdFlush,
        )
    SettingsSection(title = "Google Cloud client id") {
        Text(
            "Create a Web application OAuth client in the Google Cloud console and paste its " +
                "client id here. On desktop, add http://localhost as an authorised redirect URI; " +
                "on Android the app talks to Google directly and needs no redirect URI. " +
                "The id is not a secret; the project behind it decides whose calendar the sync writes into.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            state = clientIdState,
            label = { Text("Client id") },
            lineLimits = TextFieldLineLimits.SingleLine,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp)
                    .testTag(TestTags.CalendarSync.GOOGLE_CLIENT_ID_INPUT)
                    // A field being typed into owns the keyboard: the
                    // app-wide shortcuts stand down while the caret is in it.
                    .keyboardOwnedByTextEntry(),
        )
        Button(
            // The save writes the draft, and the draft is fed by the field's push:
            // flush it before the write, or the save writes the text from before the
            // last keystroke.
            onClick = {
                clientIdFlush.flush()
                onIntent(SaveGoogleClientId)
            },
            enabled =
                clientIdState.text
                    .toString()
                    .isNotBlank(),
            modifier =
                Modifier
                    .padding(top = 8.dp)
                    .testTag(TestTags.CalendarSync.GOOGLE_CLIENT_ID_SAVE),
        ) {
            Text("Save client id")
        }
    }
}

/**
 * Connect or disconnect, plus the one warning the connection state can carry.
 *
 * The two states are one section because they are one account: a user looking for how to
 * reconnect should not have to first work out that the screen considers them connected.
 *
 * @param consentSupported whether this platform can ask for a Google grant at all. The
 *   answer belongs to the platform's consent, and the button reads it: a "Connect"
 *   that cannot work is disabled with a reason, not left to fail after the press.
 */
@Composable
private fun GoogleAccountSection(
    state: CalendarSyncUiState,
    onIntent: (CalendarSyncIntent) -> Unit,
    consentSupported: Boolean,
) {
    SettingsSection(title = "Google Account") {
        if (!state.googleConnected) {
            Text(
                text =
                    "Connecting asks Google for permission to read and edit your calendar. " +
                        "The app uses it only to sync your tasks.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 8.dp),
            )
            // The sign-in's own failure. It belongs here because this is the only
            // section rendered while the account is not connected — a failure written
            // into the calendar-picker error would never be seen.
            state.googleSignInError?.let { reason ->
                SelectableText(
                    text = "Could not connect your Google account: $reason",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }
            // The disconnect's own failure. It belongs here for the same reason the
            // sign-in's does: this is the only section rendered while the account is
            // not connected, and a failure written into the calendar-picker error
            // would never be seen.
            state.googleDisconnectError?.let { reason ->
                SelectableText(
                    text = reason,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }
            // Without a client id there is nothing to connect *to*. The button says so
            // rather than sending the user to Google's own error page, which names
            // neither the setting nor where it belongs.
            val hasClientId = !state.googleConfiguredClientId.isNullOrBlank()
            if (!hasClientId) {
                Text(
                    text = "Add your Google Cloud client id above and save it to connect an account.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }
            // The platform's own answer to "can this device ask Google for permission
            // at all". A desktop with no browser and a phone with no Play Services
            // cannot, and the button says so before the press rather than after it.
            if (!consentSupported) {
                Text(
                    text = "This device cannot run the Google sign-in, so an account cannot be " + "connected here.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }
            Button(
                onClick = { onIntent(ConnectGoogle) },
                enabled = !state.googleAuthorizing && hasClientId && consentSupported,
                modifier = Modifier.testTag(TestTags.CalendarSync.GOOGLE_CONNECT_BUTTON),
            ) {
                // The sign-in happens in the browser or in Google's own sheet, so the
                // app has nothing to show for a while. A button that stays "Connect"
                // through the whole of it reads as a button that does nothing — which
                // is exactly what this one used to do.
                Text(if (state.googleAuthorizing) "Waiting for the sign-in…" else "Connect Google account")
            }
            return@SettingsSection
        }

        // A grant with no refresh token is connected in every sense the settings screen
        // can see and still unable to make a call once the access token expires. Left
        // unsaid, sync would appear to work and then stop for no stated reason, which
        // reads as the app losing the connection rather than the grant never being able
        // to replace it.
        if (!state.googleCanRenew) {
            Text(
                text =
                    "This connection cannot be renewed in the background, so sync will stop " +
                        "when the current permission expires. Reconnect then to keep syncing.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier =
                    Modifier
                        .testTag(TestTags.CalendarSync.GOOGLE_RENEW_WARNING)
                        .padding(bottom = 8.dp),
            )
        }

        Button(
            onClick = { onIntent(SetGoogleConnected(false)) },
            modifier = Modifier.testTag(TestTags.CalendarSync.GOOGLE_DISCONNECT_BUTTON),
        ) {
            Text("Disconnect")
        }
    }
}

/** The Google calendar to sync into, or the reason there is nothing to choose from. */
@Composable
private fun GoogleCalendarPickerSection(
    state: CalendarSyncUiState,
    onIntent: (CalendarSyncIntent) -> Unit,
) {
    SettingsSection(title = "Google Calendar") {
        when {
            state.isLoading -> {
                Text(
                    text = "Loading calendars...",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }

            // Error first, and never merged into "no calendars": an empty list
            // after a failed read is the reason the field exists at all, and a
            // reauth or network problem has nothing to do with the account having
            // no calendars.
            state.googleError != null -> {
                SelectableText(
                    text = "Could not read your Google calendars: ${state.googleError}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier =
                        Modifier
                            .testTag(TestTags.CalendarSync.GOOGLE_LIST_ERROR)
                            .padding(vertical = 8.dp),
                )
            }

            state.googleCalendars.isEmpty() -> {
                Text(
                    text = "No calendars were found on this account",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }

            else -> {
                state.googleCalendars.forEach { calendar ->
                    RadioRow(
                        label = googleCalendarLabel(calendar),
                        selected = state.selectedGoogleCalendarId == calendar.id,
                        enabled = calendar.canWrite,
                        onClick = { onIntent(SelectGoogleCalendar(calendar.id)) },
                        // Keyed by the Google id rather than the row order: the listing is
                        // sorted by Google, so "the first row" is not a stable selector and
                        // would silently retarget whenever the account's order changed.
                        testTag = TestTags.CalendarSync.googleCalendarRow(calendar.id),
                    )
                }
            }
        }
    }
}

/** Whether foreign Google events come in, and how far the listing reaches. */
@Composable
private fun GoogleImportSection(
    state: CalendarSyncUiState,
    onIntent: (CalendarSyncIntent) -> Unit,
) {
    SettingsSection(title = "Import From Google") {
        SettingsSwitchRow(
            title = "Import events from Google",
            subtitle =
                "Events this app did not create are added as tasks you can edit, and " +
                    "edits flow back. Turning this off leaves your own tasks still syncing to Google.",
            testTag = TestTags.CalendarSync.GOOGLE_IMPORT_SWITCH,
            checked = state.importFromGoogle,
            onCheckedChange = { onIntent(SetImportFromGoogle(it)) },
        )
        // Read from the state, which carries the window the engine is configured with.
        // It used to read `ImportWindow.DEFAULT` directly, alongside two default
        // arguments that named the same constant — three sites, and a fourth copy here
        // was free to drift without anything noticing. The screen would then describe a
        // window the pass does not use.
        Text(
            text =
                "Imports events from the past ${formatWindowBound(state.importWindow.past)} " + "to ${
                    formatWindowBound(
                        state.importWindow.future,
                    )
                }.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier =
                Modifier
                    .testTag(TestTags.CalendarSync.GOOGLE_IMPORT_WINDOW)
                    .padding(top = 4.dp),
        )
    }
}

/**
 * The manual sync control, or the reason there isn't one.
 *
 * Deliberately has no status line: the one above belongs to the device calendar, and
 * reporting it here would describe a calendar this panel is not talking to.
 */
@Composable
private fun GoogleSyncSection(
    state: CalendarSyncUiState,
    onIntent: (CalendarSyncIntent) -> Unit,
) {
    SettingsSection(title = "Google Sync") {
        // No Sync button until a calendar is chosen. A button that is present and
        // does nothing is the failure this screen was restructured to avoid.
        if (state.googleReady) {
            Button(
                onClick = { onIntent(SyncGoogleNow) },
                // Disabled while a pass runs, because the coordinator is re-entrant but a
                // user pressing twice means two passes raced for the same cursor.
                enabled = !state.googleSyncing,
                modifier = Modifier.testTag(TestTags.CalendarSync.GOOGLE_SYNC_NOW_BUTTON),
            ) {
                Text(if (state.googleSyncing) "Syncing..." else "Sync Now")
            }

            // The outcome of the last pass. A Google sync that stops working has to say
            // so: before this, a failed pass left the button exactly as it was, and the
            // only evidence was a calendar that had quietly stopped updating.
            // One tag on whichever line is showing, rather than two: the pair is one
            // piece of information ("what did the last pass do") in two mutually
            // exclusive renderings. A test asserting the tag exists is asserting that
            // the pass reported *something*, and reads the text to learn which.
            val error = state.googleSyncError
            if (error != null) {
                SelectableText(
                    text = "Sync failed: $error",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier =
                        Modifier
                            .testTag(TestTags.CalendarSync.GOOGLE_SYNC_OUTCOME)
                            .padding(top = 4.dp),
                )
            } else {
                state.googleLastSyncedAt?.let { at ->
                    Text(
                        text = "Last synced ${formatGoogleSyncTime(at)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier =
                            Modifier
                                .testTag(TestTags.CalendarSync.GOOGLE_SYNC_OUTCOME)
                                .padding(top = 4.dp),
                    )
                }
            }
        } else {
            Text(
                text =
                    if (state.googleConnected) {
                        "Choose a calendar above to start syncing."
                    } else {
                        "Connect a Google account and choose a calendar to start syncing."
                    },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier =
                    Modifier
                        .testTag(TestTags.CalendarSync.GOOGLE_SYNC_NEEDS_CALENDAR)
                        .padding(vertical = 4.dp),
            )
        }
    }
}

/**
 * Label for a Google calendar row.
 *
 * The primary marker is spelled out rather than implied by row order: the list is sorted
 * by Google, and "the first one" is not a reason to believe a row is the account's own.
 * A read-only calendar is marked inline because the row is visibly unselectable and an
 * unexplained disabled control invites the user to hunt for the missing permission.
 */
private fun googleCalendarLabel(calendar: GoogleCalendarSummary): String =
    buildString {
        append(calendar.summary)
        if (calendar.isPrimary) append(" (primary)")
        if (!calendar.canWrite) append(" — read-only, this account cannot create events there")
    }

/**
 * Renders one end of the import window.
 *
 * Not the shared `formatDuration`, which takes milliseconds for elapsed *durations* and
 * would render 30 days as "720h". A calendar window is a distance in days, and "30 days" is
 * what a user can check their own calendar against.
 */
private fun formatWindowBound(duration: Duration): String {
    val days = duration.inWholeDays
    return if (days == 1L) "1 day" else "$days days"
}

@Composable
private fun PermissionGate(onRequestPermission: () -> Unit) {
    SettingsSection(title = "Permissions Required") {
        Text(
            text = "Calendar sync requires READ_CALENDAR and WRITE_CALENDAR permissions.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Button(
            onClick = onRequestPermission,
            modifier = Modifier.padding(top = 8.dp),
        ) {
            Text("Grant Permission")
        }
    }
}

/**
 * Shown where the system calendar cannot be reached at all (desktop today).
 *
 * The alternative — hiding the tab — would leave a settings entry that appears and does
 * nothing, which is the same defect in a different place.
 */
@Composable
private fun UnavailableOnThisPlatform() {
    SettingsSection(title = "System Calendar Sync") {
        Text(
            text = "System calendar sync needs Android. " + "Your tasks are unaffected — they stay in the app.",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.testTag(TestTags.CalendarSync.SYSTEM_UNAVAILABLE),
        )
    }
}

/**
 * A radio row that can refuse to be chosen.
 *
 * [enabled] exists for Google calendars the account may read but not write. The listing
 * port already promises writable calendars only, so this is defensive — but offering a
 * choice that fails at the first write is worse than saying no here, where it costs one
 * line of UI to prevent.
 */
@Composable
private fun RadioRow(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    enabled: Boolean = true,
    testTag: String? = null,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled, onClick = onClick, role = Role.RadioButton)
                // Applied before `clickable` so the tag lands on the node that owns the
                // click, matching how SettingsRow tags itself: one semantic node for the
                // whole row rather than a tagged wrapper around an untagged clickable.
                .then(if (testTag != null) Modifier.testTag(testTag) else Modifier)
                .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = if (enabled) onClick else null, enabled = enabled)
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color =
                if (enabled) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            modifier = Modifier.padding(start = 8.dp),
        )
    }
}
