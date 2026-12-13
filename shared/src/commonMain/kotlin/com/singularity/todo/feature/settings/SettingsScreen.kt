package com.singularity.todo.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.singularity.todo.core.files.FileRevealer
import com.singularity.todo.core.llm.AiTestResult
import com.singularity.todo.core.settings.SettingsIntent
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.TaggedSnackbarHost
import com.singularity.todo.core.ui.components.TopAppBar
import com.singularity.todo.core.ui.components.sheet.BottomSheetHost
import com.singularity.todo.core.ui.components.sheet.rememberAppSheetState
import com.singularity.todo.core.ui.mapTestTagsAsResourceIds
import com.singularity.todo.core.ui.onboarding.OnboardingSettingsRepository
import com.singularity.todo.core.ui.preview.PreviewThemed
import com.singularity.todo.core.ui.theme.AiStatusColors
import com.singularity.todo.feature.backup.BackupSettingsEntry
import com.singularity.todo.feature.calendarSync.presentation.CalendarSyncSettingsScreen
import com.singularity.todo.feature.nav.AgendaStartRoute
import com.singularity.todo.feature.nav.AppDestination
import com.singularity.todo.feature.nav.NavCallbacks
import com.singularity.todo.feature.profile.presentation.AccountSettingsPreview
import com.singularity.todo.feature.profile.presentation.AccountSettingsScreen
import com.singularity.todo.feature.settings.screens.AgendaSettingsScreen
import com.singularity.todo.feature.settings.screens.AiProviderSettingsScreen
import com.singularity.todo.feature.settings.screens.FilesSettingsScreen
import com.singularity.todo.feature.settings.screens.InterfaceSettingsScreen
import com.singularity.todo.feature.settings.screens.NotificationSettingsScreen
import com.singularity.todo.feature.settings.screens.TasksSettingsScreen
import com.singularity.todo.feature.settings.screens.WorkScheduleSettingsScreen
import com.singularity.todo.feature.sync.presentation.SyncSettingsScreen
import com.singularity.todo.feature.tags.TagsSettingsEntry
import com.singularity.todo.feature.tags.presentation.TagGroupsSettingsEntry
import com.singularity.todo.feature.tags.presentation.TagGroupsSettingsPreview
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableMap
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun SettingsScreen(
    modifier: Modifier = Modifier,
    navCallbacks: NavCallbacks? = null,
) {
    val viewModel: SettingsViewModel = koinViewModel()
    val uiState by viewModel.stateFlow.collectAsStateWithLifecycle()
    var selectedTab by rememberSaveable { mutableStateOf(SettingsTab.Interface) }
    val snackbarHostState = remember { SnackbarHostState() }
    // Hoisted state for the tags undo-snackbar countdown bar.
    var tagsCountdownProgress by remember { mutableStateOf<Float?>(null) }

    // Show snackbar on error, then dismiss it
    @Suppress("USELESS_CAST") // sealed interface, one subtype; cast enables smart-cast
    LaunchedEffect((uiState as SettingsUiState.Content).errorMessage) {
        val msg =
            uiState.errorMessage
                ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.onIntent(SettingsIntent.DismissError)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                // The back arrow exists only where there is something to go back
                // to. `navCallbacks` is null when Settings is opened as a root
                // destination, and an arrow that goes nowhere is an affordance
                // that lies.
                //
                // On Android the icon is published to the shell, and a null icon
                // means the shell keeps its own back button — the shell's button
                // knows where the shell is.
                navigationIcon =
                    if (navCallbacks != null) {
                        {
                            IconButton(onClick = { navCallbacks.goBack() }) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                            }
                        }
                    } else {
                        null
                    },
                overrideShell = true,
            )
        },
        snackbarHost = { TaggedSnackbarHost(snackbarHostState, countdownProgress = tagsCountdownProgress) },
        modifier = modifier,
    ) { paddingValues ->
        when (val state = uiState) {
            else -> {
                SettingsContent(
                    state = state,
                    selectedTab = selectedTab,
                    onSelectTab = { selectedTab = it },
                    onIntent = viewModel::onIntent,
                    onOpenAttachmentsFolder = { viewModel.onIntent(SettingsIntent.OpenAttachmentsFolder) },
                    attachmentsPath = koinInject<FileRevealer>().attachmentsBasePath(),
                    onboarding = koinInject<OnboardingSettingsRepository>(),
                    modifier = Modifier.padding(paddingValues),
                    navCallbacks = navCallbacks,
                )
            }
        }
    }
}

/**
 * Nav rail + selected tab's body. This is the single source of truth for what
 * each [SettingsTab] renders — both the real screen and its `@Preview`s call
 * this same composable, so the two can no longer drift apart the way the old
 * `SettingsContent`/`SettingsContentPreview` pair did (they duplicated the
 * entire eleven-branch `when` with only the callbacks swapped for `{}`).
 *
 * Tabs whose body belongs to another feature (Tags, TagGroups, Backup) come
 * from that feature's own entry point, which resolves its ViewModel itself;
 * previews pass fixed content for those tabs through [previewOverrides]
 * instead of trying to fake a ViewModel.
 */
@Composable
private fun SettingsContent(
    state: SettingsUiState.Content,
    selectedTab: SettingsTab,
    onSelectTab: (SettingsTab) -> Unit,
    onIntent: (SettingsIntent) -> Unit,
    onOpenAttachmentsFolder: () -> Unit,
    attachmentsPath: String,
    // Nullable so the previews, which have no Koin graph, render the same screen minus
    // the one row that needs the store rather than failing to resolve it.
    onboarding: OnboardingSettingsRepository? = null,
    modifier: Modifier = Modifier,
    previewOverrides: ImmutableMap<SettingsTab, @Composable () -> Unit> = persistentMapOf(),
    navCallbacks: NavCallbacks? = null,
) {
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val narrow = maxWidth < 600.dp
        if (narrow) {
            Column(modifier = Modifier.fillMaxSize()) {
                SettingsTabSheet(
                    selectedTab = selectedTab,
                    onSelect = onSelectTab,
                )
                Box(
                    modifier =
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .widthIn(max = 720.dp),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    SettingsTabBody(
                        selectedTab = selectedTab,
                        state = state,
                        onIntent = onIntent,
                        onOpenAttachmentsFolder = onOpenAttachmentsFolder,
                        attachmentsPath = attachmentsPath,
                        onboarding = onboarding,
                        previewOverrides = previewOverrides,
                        navCallbacks = navCallbacks,
                        onSelectTab = onSelectTab,
                    )
                }
            }
        } else {
            Row(modifier = Modifier.fillMaxSize()) {
                SettingsNavRail(
                    selectedTab = selectedTab,
                    aiTestResult = state.aiEphemeral.testResult,
                    modifier = Modifier.fillMaxHeight(),
                    onSelect = onSelectTab,
                )
                VerticalDivider()

                Box(
                    modifier =
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .widthIn(max = 720.dp),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    SettingsTabBody(
                        selectedTab = selectedTab,
                        state = state,
                        onIntent = onIntent,
                        onOpenAttachmentsFolder = onOpenAttachmentsFolder,
                        attachmentsPath = attachmentsPath,
                        onboarding = onboarding,
                        previewOverrides = previewOverrides,
                        navCallbacks = navCallbacks,
                        onSelectTab = onSelectTab,
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsTabBody(
    selectedTab: SettingsTab,
    state: SettingsUiState.Content,
    onIntent: (SettingsIntent) -> Unit,
    onOpenAttachmentsFolder: () -> Unit,
    attachmentsPath: String,
    onboarding: OnboardingSettingsRepository?,
    previewOverrides: ImmutableMap<SettingsTab, @Composable () -> Unit>,
    navCallbacks: NavCallbacks?,
    onSelectTab: (SettingsTab) -> Unit,
) {
    previewOverrides[selectedTab]?.invoke() ?: when (selectedTab) {
        SettingsTab.Interface -> {
            InterfaceSettingsScreen(
                state = state,
                onIntent = onIntent,
                onboarding = onboarding,
            )
        }

        SettingsTab.Agenda -> {
            AgendaSettingsScreen(state = state, onIntent = onIntent)
        }

        SettingsTab.Notifications -> {
            NotificationSettingsScreen(state = state, onIntent = onIntent)
        }

        SettingsTab.AIProvider -> {
            AiProviderSettingsScreen(state = state, onIntent = onIntent)
        }

        SettingsTab.WorkSchedule -> {
            WorkScheduleSettingsScreen(state = state, onIntent = onIntent)
        }

        SettingsTab.Calendar -> {
            CalendarSyncSettingsScreen()
        }

        SettingsTab.Sync -> {
            SyncSettingsScreen()
        }

        SettingsTab.Tags -> {
            TagsSettingsEntry(
                onOpenTag = { tagId ->
                    navCallbacks?.navigate(
                        AppDestination.AgendaGraph(AgendaStartRoute.Tag(tagId)),
                    )
                },
            )
        }

        SettingsTab.TagGroups -> {
            TagGroupsSettingsEntry()
        }

        SettingsTab.Tasks -> {
            TasksSettingsScreen(state = state, onIntent = onIntent)
        }

        SettingsTab.Files -> {
            FilesSettingsScreen(
                attachmentsPath = attachmentsPath,
                onOpenAttachmentsFolder = onOpenAttachmentsFolder,
                logExportEphemeral = state.logExportEphemeral,
                onExportLogs = { onIntent(SettingsIntent.ExportLogs) },
            )
        }

        SettingsTab.Backup -> {
            BackupSettingsEntry(onBack = { onSelectTab(SettingsTab.Interface) })
        }

        SettingsTab.Account -> {
            AccountSettingsScreen()
        }
    }
}

@Composable
private fun SettingsNavRail(
    selectedTab: SettingsTab,
    aiTestResult: AiTestResult,
    modifier: Modifier = Modifier,
    onSelect: (SettingsTab) -> Unit,
) {
    // The rail is a fixed 80dp column holding twelve ~76dp rows. That is taller
    // than a phone viewport, so without a scroll the trailing tabs (Backup,
    // Account) are clipped and unreachable — the screen looked complete but two
    // settings were simply not tappable. Scrolls on every form factor; on a
    // tablet the content simply fits and the scroll never engages.
    Column(
        modifier =
            modifier
                .width(80.dp)
                .verticalScroll(rememberScrollState())
                .padding(vertical = 8.dp)
                .testTag(TestTags.Settings.NAV_RAIL_SCROLL),
    ) {
        // The same rows the narrow sheet renders — [SETTINGS_MENU_ROWS] is the
        // one flattening of [SETTINGS_GROUPS], so the two layouts cannot show
        // different sections, or the same sections in a different order.
        SETTINGS_MENU_ROWS.forEach { row ->
            when (row) {
                is SettingsMenuRow.Group -> {
                    Text(
                        text = row.group.title,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier =
                            Modifier
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                                .testTag(TestTags.settingsGroup(row.group.title)),
                    )
                }

                is SettingsMenuRow.Tab -> {
                    val tab = row.tab
                    val isSelected = tab == selectedTab
                    Column(
                        modifier =
                            Modifier
                                .clickable(role = Role.Tab) { onSelect(tab) }
                                .semantics { selected = isSelected }
                                .padding(vertical = 12.dp, horizontal = 8.dp)
                                .testTag(TestTags.settingsTab(tab.name)),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(
                            modifier =
                                Modifier
                                    .size(48.dp)
                                    .background(
                                        shape = CircleShape,
                                        color =
                                            if (isSelected) {
                                                MaterialTheme.colorScheme.primaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.surface
                                            },
                                    ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(tab.icon, contentDescription = tab.label)
                            if (tab == SettingsTab.AIProvider) {
                                AiStatusBadge(
                                    aiTestResult = aiTestResult,
                                    modifier =
                                        Modifier
                                            .align(Alignment.TopEnd)
                                            .offset(x = 2.dp, y = (-2).dp),
                                )
                            }
                        }
                        Text(
                            tab.label,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

/**
 * The narrow screen's way into the settings sections.
 *
 * It is a bottom sheet, not a dropdown: the sheet holds five headings and
 * thirteen tabs, and a dropdown popup is shorter than a phone — the rows of
 * the last group sat below its fold and had to be scrolled to.
 *
 * The sheet reads [SETTINGS_GROUPS], the same list the wide nav rail reads, so
 * the two layouts cannot drift apart again: the phone is a narrower version of
 * the rail, not a different screen.
 *
 * The trigger carries no fill, and that is deliberate: as a full-width filled
 * button this control was a dark band above every piece of content — louder
 * than the "Theme", "Accent Color" and "Font Size" cards below it — for what
 * is a navigation element, not the primary action. The wide layout renders
 * [SettingsNavRail], which carries no fill to keep, so this is the only place
 * the fill would have been.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsTabSheet(
    selectedTab: SettingsTab,
    onSelect: (SettingsTab) -> Unit,
) {
    var showSheet by rememberSaveable { mutableStateOf(false) }

    OutlinedButton(
        onClick = { showSheet = true },
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(8.dp)
                .testTag(TestTags.Settings.TAB_DROPDOWN),
    ) {
        Text(selectedTab.groupedLabel)
        Icon(Icons.Filled.ExpandMore, contentDescription = null)
    }

    if (showSheet) {
        // The sheet starts expanded: the visible state is the one it is shown
        // in, so it composes showing what it holds instead of animating from
        // hidden on every open. Partial expansion is disabled, so the sheet is
        // either fully open or gone. See
        // docs/decisions/2026-10-22-a-sheet-opens-to-what-it-holds.md.
        val sheetState =
            rememberAppSheetState(
                initialValue = SheetValue.Expanded,
                enabledValues = persistentSetOf(SheetValue.Hidden, SheetValue.Expanded),
            )
        // The canonical sheet host, not a bare ModalBottomSheet: it applies the
        // window insets and asserts the testTag→resource-id mapping on the
        // sheet's own window.
        BottomSheetHost(
            onDismiss = { showSheet = false },
            sheetState = sheetState,
        ) {
            Column(
                // The sheet renders into its own window, so the app-root
                // testTagsAsResourceId never reaches the rows.
                //
                // The column scrolls: eighteen rows do not fit a phone, and the
                // rows of the last group have to be reachable, not clipped.
                //
                // This is the sheet's *only* scroller, and it holds
                // [SETTINGS_MENU_ROWS] — every heading and every tab — so "a tab
                // can be scrolled to" is "the tab is a row of that list".
                // `verticalScroll` composes every row (nothing here is lazy), so
                // a row that exists in the list exists in the tree; the only way
                // to lose one is to drop it from the list, which
                // `SettingsMenuTest` fails on.
                modifier =
                    Modifier
                        .mapTestTagsAsResourceIds()
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                // The same rows the wide nav rail renders, from the same list:
                // the phone offers the rail's five headings with the rail's tabs
                // under them, in the rail's order.
                SETTINGS_MENU_ROWS.forEach { row ->
                    when (row) {
                        is SettingsMenuRow.Group -> {
                            Text(
                                text = row.group.title,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier =
                                    Modifier
                                        .padding(horizontal = 8.dp, vertical = 4.dp)
                                        .testTag(TestTags.settingsGroup(row.group.title)),
                            )
                        }

                        is SettingsMenuRow.Tab -> {
                            NavigationDrawerItem(
                                label = { Text(row.tab.label) },
                                selected = row.tab == selectedTab,
                                onClick = {
                                    onSelect(row.tab)
                                    showSheet = false
                                },
                                icon = { Icon(row.tab.icon, contentDescription = null) },
                                // The mapping lives on the sheet's column, once.
                                // Mapping the item as well mapped the same tag tree
                                // twice, which was a guess rather than a constraint.
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .testTag(TestTags.settingsTab(row.tab.name)),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AiStatusBadge(
    aiTestResult: AiTestResult,
    modifier: Modifier = Modifier,
) {
    val badgeColor =
        when (aiTestResult) {
            is AiTestResult.Ok -> AiStatusColors.Ok
            is AiTestResult.Error -> AiStatusColors.Error
            else -> AiStatusColors.Unknown
        }
    Box(
        modifier =
            modifier
                .size(8.dp)
                .background(badgeColor, CircleShape),
    )
}

// Reuses the real SettingsContent (see SettingsScreen.kt) instead of keeping a
// second, hand-copied `when` over SettingsTab — the two previously drifted
// apart because every real-screen change had to be hand-mirrored here.
//
// Tabs whose body normally comes from another feature's entry point and
// resolves its own ViewModel (Tags, TagGroups, Backup, Account) aren't wired
// to Koin in a @Preview, so those four are substituted through
// `previewOverrides` with fixed/fake state.
// Every other tab (Interface, Agenda, Notifications, AIProvider,
// WorkSchedule, Calendar, Files) renders through the exact same branch the
// real screen uses.

private val previewOverrides: ImmutableMap<SettingsTab, @Composable () -> Unit> =
    mapOf<SettingsTab, @Composable () -> Unit>(
        // The tags feature publishes no preview shape of the tags list, so the
        // preview names the section instead of drawing it. This placeholder is
        // NOT the tags UI: the tags screen is proved by the tags feature's own
        // tests, and a test that claims otherwise here would prove a word on a
        // screen.
        SettingsTab.Tags to {
            Text("Tags", modifier = Modifier.padding(16.dp))
        },
        // The tag groups publish their own shape: the screen, drawn with the
        // empty state, so the preview shows what the section really looks
        // like when there is nothing in it yet.
        SettingsTab.TagGroups to {
            TagGroupsSettingsPreview()
        },
        // The backup feature publishes no preview shape either — the backup
        // screen resolves its own ViewModel — so the preview names the section.
        // This placeholder is NOT the backup UI: the backup screen is proved by
        // the backup feature's own tests.
        SettingsTab.Backup to {
            Text("Backup", modifier = Modifier.padding(16.dp))
        },
        // The account feature publishes its shape, so the preview shows the
        // account section as it really draws.
        SettingsTab.Account to {
            AccountSettingsPreview()
        },
    ).toImmutableMap()

/**
 * The settings screen as it draws without a Koin graph.
 *
 * The screen itself resolves its ViewModel, so it cannot be rendered outside an
 * app. This is the published shape of the screen for the sections whose bodies
 * come from another feature: it renders the same [SettingsContent] the real
 * screen renders, with those sections substituted through [previewOverrides] by
 * the features that own them.
 *
 * It is public because a preview nobody can reach is not a preview. The desktop
 * test renders it with no Koin graph, so a substitution that reached for a
 * ViewModel fails there, where a test reads the failure, instead of in the IDE,
 * where nobody is looking.
 *
 * [onSelectTab] is the preview's own navigation. A preview holds no state, so
 * the caller holds the selected tab and hands the selection back; the preview
 * reports the section the user picked and draws it. The desktop test drives the
 * screen through it the way a user does, because a section that is never
 * picked is a section that is never drawn — and a substitution that is never
 * drawn is a substitution that is never checked.
 */
@Composable
fun SettingsPreview(
    selectedTab: SettingsTab,
    modifier: Modifier = Modifier,
    onSelectTab: (SettingsTab) -> Unit = {},
) {
    SettingsContent(
        state = SettingsUiState.Content(),
        selectedTab = selectedTab,
        onSelectTab = onSelectTab,
        onIntent = {},
        onOpenAttachmentsFolder = {},
        attachmentsPath = "/data/user/0/com.singularity.todo/files/attachments",
        previewOverrides = previewOverrides,
        modifier = modifier,
    )
}

@Preview
@Composable
private fun SettingsScreenLightPreview() =
    PreviewThemed(darkTheme = false, useSurface = false) {
        SettingsPreview(selectedTab = SettingsTab.Interface)
    }

@Preview
@Composable
private fun SettingsScreenDarkPreview() =
    PreviewThemed(darkTheme = true, useSurface = false) {
        SettingsPreview(selectedTab = SettingsTab.Account)
    }
