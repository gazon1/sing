package com.singularity.todo.feature.agenda.presentation.screen

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.SettingsActionRow
import com.singularity.todo.core.ui.components.TopAppBar
import com.singularity.todo.core.ui.components.platformVerticalScrollbar
import com.singularity.todo.feature.agenda.presentation.nav.LocalAgendaNavigator
import com.singularity.todo.feature.agenda.presentation.nav.SmartListId
import com.singularity.todo.feature.agenda.presentation.nav.SmartLists
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.agenda_smart_lists
import singularity_todo.shared.generated.resources.smart_list_blocked
import singularity_todo.shared.generated.resources.smart_list_blocked_subtitle
import singularity_todo.shared.generated.resources.smart_list_follow_ups
import singularity_todo.shared.generated.resources.smart_list_follow_ups_subtitle
import singularity_todo.shared.generated.resources.smart_list_in_progress
import singularity_todo.shared.generated.resources.smart_list_in_progress_subtitle
import singularity_todo.shared.generated.resources.smart_list_overdue
import singularity_todo.shared.generated.resources.smart_list_overdue_subtitle
import singularity_todo.shared.generated.resources.smart_list_stagnant
import singularity_todo.shared.generated.resources.smart_list_stagnant_subtitle
import singularity_todo.shared.generated.resources.smart_list_today
import singularity_todo.shared.generated.resources.smart_list_today_subtitle
import singularity_todo.shared.generated.resources.smart_list_upcoming
import singularity_todo.shared.generated.resources.smart_list_upcoming_subtitle

/**
 * The smart lists — the built-in views the app offers, in one place.
 *
 * The screen is a list of routes: every row opens the agenda it names. It exists
 * because the built-in views were reachable only by accident — the tab bar carried
 * two of them, the Statistics drill-down three more, and two of the presets the
 * app names were not reachable at all. A list of the views is the one place where
 * all of them are named at once.
 *
 * Like the saved-views list, it lives inside the agenda graph and hands its title
 * and its back arrow to the shell: the shell owns the bar, and the agenda graph
 * cannot be left from inside it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmartListsScreen(modifier: Modifier = Modifier) {
    val navigator = LocalAgendaNavigator.current

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(Res.string.agenda_smart_lists),
                        modifier = Modifier.testTag(TestTags.SHELL_BAR_TITLE),
                    )
                },
                navigationIcon = {
                    IconButton(
                        onClick = { navigator.back() },
                        modifier = Modifier.testTag(TestTags.SMART_LISTS_BACK),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                overrideShell = true,
                colors =
                    TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                    ),
            )
        },
        modifier = modifier,
    ) { paddingValues ->
        val listState = rememberLazyListState()
        LazyColumn(
            state = listState,
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(paddingValues)
                    .padding(horizontal = 16.dp)
                    .platformVerticalScrollbar(listState),
        ) {
            items(SmartLists.all, key = { it.id.name }) { list ->
                SettingsActionRow(
                    title = stringResource(list.id.titleRes),
                    subtitle = stringResource(list.id.subtitleRes),
                    onClick = { navigator.openSmartList(list.route) },
                    testTag = TestTags.smartListItem(list.id.name),
                )
            }
        }
    }
}

/** The name of a smart list, in the bundle the device is set to. */
private val SmartListId.titleRes: StringResource
    get() =
        when (this) {
            SmartListId.Today -> Res.string.smart_list_today
            SmartListId.Upcoming -> Res.string.smart_list_upcoming
            SmartListId.Overdue -> Res.string.smart_list_overdue
            SmartListId.InProgress -> Res.string.smart_list_in_progress
            SmartListId.FollowUps -> Res.string.smart_list_follow_ups
            SmartListId.Blocked -> Res.string.smart_list_blocked
            SmartListId.Stagnant -> Res.string.smart_list_stagnant
        }

/** One line about what the list holds, in the bundle the device is set to. */
private val SmartListId.subtitleRes: StringResource
    get() =
        when (this) {
            SmartListId.Today -> Res.string.smart_list_today_subtitle
            SmartListId.Upcoming -> Res.string.smart_list_upcoming_subtitle
            SmartListId.Overdue -> Res.string.smart_list_overdue_subtitle
            SmartListId.InProgress -> Res.string.smart_list_in_progress_subtitle
            SmartListId.FollowUps -> Res.string.smart_list_follow_ups_subtitle
            SmartListId.Blocked -> Res.string.smart_list_blocked_subtitle
            SmartListId.Stagnant -> Res.string.smart_list_stagnant_subtitle
        }
