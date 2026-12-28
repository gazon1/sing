package com.singularity.todo.feature.projects.presentation.screen

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.platform.systemToday
import com.singularity.todo.core.refresh.RefreshableContent
import com.singularity.todo.core.search.SearchMode
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.EmptyState
import com.singularity.todo.core.ui.components.platformVerticalScrollbar
import com.singularity.todo.core.ui.components.rememberOverlayState
import com.singularity.todo.core.ui.components.sheet.rememberAppSheetState
import com.singularity.todo.core.ui.focus.keyboardOwnedByTextEntry
import com.singularity.todo.feature.projects.presentation.components.ProjectDetailActions
import com.singularity.todo.feature.projects.presentation.model.ProjectDetailUi
import com.singularity.todo.feature.projects.presentation.nav.ProjectsNavigator
import com.singularity.todo.feature.tasks.domain.logic.Blocking
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.presentation.components.TaskCard
import com.singularity.todo.feature.tasks.presentation.components.TaskCardActions
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableSet
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.empty_no_tasks
import singularity_todo.shared.generated.resources.empty_no_tasks_match_filters
import singularity_todo.shared.generated.resources.project_add_existing_task
import singularity_todo.shared.generated.resources.project_add_task_placeholder
import singularity_todo.shared.generated.resources.project_search_tasks_placeholder
import singularity_todo.shared.generated.resources.project_see_all_tasks
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** Task list section of [ProjectDetailScreen]: quick-add input, task cards, and
 * "See all N tasks" link.
 *
 * Exposed as public to support preview providers and unit tests without a VM.
 */
@Composable
fun ProjectBodySection(
    ui: ProjectDetailUi,
    hideCompleted: Boolean,
    hideBlocked: Boolean,
    availableTasks: ImmutableList<Task>,
    actions: ProjectDetailActions,
    nav: ProjectsNavigator,
    modifier: Modifier = Modifier,
) {
    RefreshableContent {
        Column(modifier = modifier.fillMaxWidth()) {
            ProjectDetailQuickAddInput(
                availableTasks = availableTasks,
                actions = actions,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            ProjectTasksHeader(
                totalCount = ui.totalCount,
                hideCompleted = hideCompleted,
                hideBlocked = hideBlocked,
                actions = actions,
            )
            if (ui.tasks.isEmpty()) {
                ProjectTasksEmptyState(
                    totalCount = ui.totalCount,
                    modifier = Modifier.padding(32.dp),
                )
            } else {
                val blockedTaskIds =
                    remember(ui.tasks) {
                        Blocking.blockedTaskIds(ui.tasks).toImmutableSet()
                    }
                val listState = rememberLazyListState()
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth().platformVerticalScrollbar(listState),
                ) {
                    items(ui.tasks, key = { it.id.value }) { task ->
                        TaskCard(
                            task = task,
                            today = systemToday(),
                            blockedTaskIds = blockedTaskIds,
                            onClick = { nav.openTask(task.id) },
                            actions =
                                TaskCardActions(
                                    onPin = { actions.onPin(task.id) },
                                    onDelete = { actions.onDeleteTask(task.id) },
                                ),
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                }
            }
            if (ui.totalCount > 5) {
                TextButton(
                    onClick = { nav.openTasks(ui.project.id) },
                    modifier = Modifier.padding(horizontal = 16.dp),
                ) {
                    Text(
                        pluralStringResource(
                            Res.plurals.project_see_all_tasks,
                            ui.totalCount,
                            ui.totalCount,
                        ),
                    )
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
                }
            }
        }
    }
}

/**
 * The "Tasks" header: the title and the two filter toggles.
 *
 * Its own composable so that [ProjectBodySection] stays inside the 80-line
 * budget: the header is the largest block in the body, and naming it makes
 * the body read as quick-add, header, list.
 */
@Composable
private fun ProjectTasksHeader(
    totalCount: Int,
    hideCompleted: Boolean,
    hideBlocked: Boolean,
    actions: ProjectDetailActions,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "Tasks",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.testTag(TestTags.PROJECT_DETAIL_TASKS_HEADER),
        )
        if (totalCount > 0) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // Same text-link idiom as the completed toggle, so the two
                // read as one control rather than two competing styles.
                //
                // `toggleable`, not `clickable`: the link is a switch — it
                // says whether the completed tasks are hidden — and a
                // `clickable` with a checkbox role carries no state, so a
                // screen reader could not tell a set switch from an unset
                // one (ADR 2026-12-16-a-tag-row-is-the-switch-it-draws).
                // The label already says what the switch does, so the state
                // is carried by the standard `ToggleableState` alone.
                Text(
                    if (hideCompleted) "Show completed" else "Hide completed",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier =
                        Modifier
                            .toggleable(
                                value = hideCompleted,
                                role = Role.Checkbox,
                                onValueChange = { actions.onToggleHideCompleted() },
                            ),
                )
                Text(
                    "  ·  ",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    if (hideBlocked) "Show blocked" else "Hide blocked",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier =
                        Modifier
                            .toggleable(
                                value = hideBlocked,
                                role = Role.Checkbox,
                                onValueChange = { actions.onToggleHideBlocked() },
                            ),
                )
            }
        }
    }
}

/**
 * Whether project reminders can actually fire.
 *
 * False on **every** platform, unlike [com.singularity.todo.feature.reminders.ReminderScheduler.isSupported]
 * which is false only on desktop. A `ProjectReminder` row has no consumer anywhere:
 * there is no scheduler, and no receiver branch. Flipping this to `true` is the whole
 * of the remaining work for the slice, and it must not be flipped before the scheduler
 * exists — the failure mode is a reminder that reads as armed and never arrives.
 *
 * Read by [ProjectBottomActionBar] to gate the bell.
 */
const val PROJECT_REMINDERS_SUPPORTED: Boolean = false

/**
 * Bottom action bar with reminder, attachment, archive/unarchive, and more buttons.
 *
 * ## The reminder button is disabled, and it is not a platform limitation
 *
 * `ProjectReminder` is persisted but **no platform ever fires it**: there is no
 * `ProjectReminderScheduler` on any platform, and `AlarmReceiver` has no project
 * branch. `docs/decisions/2026-09-30-project-reminder-own-table.md` states this
 * outright — the model and UI shipped, the fire path is the deliberate follow-up.
 *
 * So the bell would have persisted a reminder that can never arrive, on Android as
 * well as desktop. It is kept, disabled, rather than deleted: the intent, the sheet,
 * the repository and the `fireAt` maths are all correct and tested, and the follow-up
 * only has to supply the scheduler and flip [PROJECT_REMINDERS_SUPPORTED].
 *
 * Deleting the button instead would leave the whole vertical slice unwired, which is
 * the defect `scripts/find-unwired-surfaces.py` exists to catch — trading a visible
 * lie for an invisible half-feature.
 */
@Composable
fun ProjectBottomActionBar(
    isArchived: Boolean,
    actions: ProjectDetailActions,
    modifier: Modifier = Modifier,
) {
    BottomAppBar(modifier = modifier.fillMaxWidth()) {
        IconButton(
            onClick = actions::onOpenReminderSheet,
            enabled = PROJECT_REMINDERS_SUPPORTED,
        ) {
            Icon(Icons.Filled.Notifications, "Remind (not yet available)")
        }
        IconButton(onClick = actions::onOpenAttachmentSheet) {
            Icon(Icons.Filled.Folder, "Attach")
        }
        Spacer(Modifier.weight(1f))
        if (isArchived) {
            IconButton(onClick = { actions.onToggleArchive() }) {
                Icon(Icons.Filled.PushPin, "Unarchive")
            }
        }
        IconButton(onClick = actions::onOpenIconSheet) {
            Icon(Icons.Filled.MoreVert, "More")
        }
    }
}

/**
 * The empty state of a project that shows no tasks.
 *
 * The project has no tasks of its own, so it says so — and it says only that.
 * The built-in preset for an empty task list adds a subtitle that tells the
 * reader to tap the plus sign to create one, and here the plus sign does
 * something else: it opens the picker of the tasks that already exist. A
 * subtitle that promises the wrong action is worse than no subtitle, so this
 * state carries the title alone.
 *
 * A project whose tasks are all hidden by the filters is a different case: the
 * tasks are there, the screen cannot show them, and it says so.
 *
 * @param totalCount How many tasks the project has, filters included.
 * @param modifier Compose modifier.
 */
@Composable
fun ProjectTasksEmptyState(
    totalCount: Int,
    modifier: Modifier = Modifier,
) {
    if (totalCount == 0) {
        EmptyState(
            title = stringResource(Res.string.empty_no_tasks),
            testTag = TestTags.PROJECT_DETAIL_EMPTY,
            modifier = modifier,
        )
    } else {
        EmptyState(
            title = stringResource(Res.string.empty_no_tasks_match_filters),
            testTag = TestTags.PROJECT_DETAIL_EMPTY,
            modifier = modifier,
        )
    }
}

// ─── Quick Add (private — only used by ProjectBodySection) ─────────────────────

sealed class QuickAddSheet {
    data object Picker : QuickAddSheet()
}

@Composable
private fun ProjectDetailQuickAddInput(
    availableTasks: ImmutableList<Task>,
    actions: ProjectDetailActions,
    modifier: Modifier = Modifier,
) {
    val textState = rememberTextFieldState()
    val popup = rememberOverlayState<QuickAddSheet>()
    val focus = LocalFocusManager.current

    Box(modifier = modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            IconButton(onClick = { popup.show(QuickAddSheet.Picker) }) {
                Icon(
                    Icons.Filled.Add,
                    stringResource(Res.string.project_add_existing_task),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
            Spacer(Modifier.width(4.dp))
            OutlinedTextField(
                state = textState,
                placeholder = { Text(stringResource(Res.string.project_add_task_placeholder)) },
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .testTag(TestTags.PROJECT_DETAIL_QUICK_ADD)
                        // A field being typed into owns the keyboard: the
                        // app-wide shortcuts stand down while the caret is in it.
                        .keyboardOwnedByTextEntry(),
                lineLimits = TextFieldLineLimits.SingleLine,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                onKeyboardAction = {
                    val text = textState.text.toString()
                    if (text.isNotBlank()) {
                        actions.onCreateTask(text)
                        textState.clearText()
                        focus.clearFocus()
                    }
                },
            )
        }
        if (popup.sheet == QuickAddSheet.Picker) {
            AddExistingTaskPopup(
                tasks = availableTasks,
                onPick = { taskId ->
                    actions.onMoveTaskToProject(taskId)
                    popup.dismissSheet()
                },
                onDismiss = {
                    popup.dismissSheet()
                },
            )
        }
    }
}

/**
 * The mode the "add an existing task" popup searches in.
 *
 * The popup is a surface, and a surface states the mode it searches in (F8).
 * It reads the tasks it already holds, and the term may occur anywhere in the
 * task's title or in its description (F3) — so it states the contains mode.
 * The switch belongs to the search screen; a popup that has no switch states
 * the mode it uses.
 *
 * The contains mode folds the diacritics the way the index folds them (F7),
 * so a search for "cafe" finds "Café" here as well.
 */
private val TASK_PICKER_SEARCH_MODE: SearchMode = SearchMode.Contains

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddExistingTaskPopup(
    tasks: ImmutableList<Task>,
    onPick: (TaskId) -> Unit,
    onDismiss: () -> Unit,
) {
    val queryState = rememberTextFieldState()
    val filtered by remember(tasks) {
        derivedStateOf {
            val query = queryState.text.toString()
            if (query.isBlank()) {
                tasks.take(10)
            } else {
                tasks.filter { TASK_PICKER_SEARCH_MODE.matches(it, query) }.take(10)
            }
        }
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        modifier = Modifier.fillMaxWidth(),
        sheetState = rememberAppSheetState(initialValue = SheetValue.Hidden),
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 32.dp),
        ) {
            Text(
                stringResource(Res.string.project_add_existing_task),
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                state = queryState,
                placeholder = { Text(stringResource(Res.string.project_search_tasks_placeholder)) },
                modifier =
                    Modifier
                        .fillMaxWidth()
                        // A field being typed into owns the keyboard: the
                        // app-wide shortcuts stand down while the caret is in it.
                        .keyboardOwnedByTextEntry(),
                lineLimits = TextFieldLineLimits.SingleLine,
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
            )
            Spacer(Modifier.height(8.dp))
            if (filtered.isEmpty()) {
                Text(
                    "No tasks found",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                LazyColumn(modifier = Modifier.fillMaxWidth()) {
                    items(filtered, key = { it.id.value }) { task ->
                        ListItem(
                            headlineContent = { Text(task.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            modifier = Modifier.clickable(role = Role.Button) { onPick(task.id) },
                        )
                    }
                }
            }
        }
    }
}

// ─── Pure formatter ─────────────────────────────────────────────────────────

/**
 * Formats a saved-at timestamp as a human-readable relative string.
 */
@OptIn(ExperimentalTime::class)
fun formatSavedRelative(
    now: Instant,
    lastEdited: Instant,
): String {
    val diffMs = now.toEpochMilliseconds() - lastEdited.toEpochMilliseconds()
    return when {
        diffMs < 60_000 -> "Saved just now"
        diffMs < 3_600_000 -> "Saved ${diffMs / 60_000}m ago"
        else -> "Saved ${diffMs / 3_600_000}h ago"
    }
}
