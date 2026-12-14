// `now` is a required parameter, threaded from the entry point down to
// `TimeEntryEditorSheet`, which takes it as required. It used to be read here as
// `Clock.System.now()` behind a file-level suppression whose recorded reason was
// "threading it is four signature changes across three screens, ending in a call
// no desktop Compose test on this host can execute (#201)". That reason is now
// paid: the signature change is not the obstacle it was described as, and a
// suppression whose justification is "we have not done the work yet" is a
// suppression that outlives its justification.
package com.singularity.todo.feature.tasks.presentation.components.detail

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Label
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.CalendarToday
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.reminders.ReminderOffsetState
import com.singularity.todo.core.text.OwnedText
import com.singularity.todo.core.text.StaticText
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.OverlayState
import com.singularity.todo.core.ui.components.localizedDueDateWithTime
import com.singularity.todo.core.ui.components.rememberOverlayState
import com.singularity.todo.core.ui.preview.PreviewThemed
import com.singularity.todo.core.ui.textfields.FlushFieldsOnDispose
import com.singularity.todo.core.ui.textfields.TextFieldFlush
import com.singularity.todo.core.ui.textfields.rememberBridgedTextFieldState
import com.singularity.todo.core.ui.touchTarget
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tasks.domain.logic.TaskComputed
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import com.singularity.todo.feature.tasks.domain.model.TaskWorkflowState
import com.singularity.todo.feature.tasks.domain.state.TaskEditorSheet
import com.singularity.todo.feature.tasks.presentation.theme.TaskSpacing
import com.singularity.todo.feature.tasks.preview.TaskPreviewSamples
import com.singularity.todo.preview.PreviewFixtures
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.task_no_start_date
import kotlin.time.Instant

/**
 * Unified task editor Composable for both Create and View modes.
 *
 * The fields are already bridged: the caller owns the source, knows its kind, and hands
 * over the state. This composable renders the editor and never asks which kind of upstream
 * it has — the two editors that serve the two kinds are [TaskEditorContent] and
 * [TaskCreateEditorContent].
 *
 * The order of the screen, top to bottom: the hero (the title and the description),
 * the offers ([bannerSections]), the attribute rows (priority, estimate, due date,
 * project, tags, …), and the view-mode child sections ([extraSections]).
 *
 * The offers keep their place above the rows and the child sections keep theirs below
 * them, whatever the caller passes in either slot.
 *
 * @param titleState The title's field state, bridged by the caller.
 * @param isCompleted Whether the task is completed (affects checkbox appearance).
 * @param onCheckToggle Called when the completion checkbox is toggled. `null` hides the
 *   checkbox — Create mode has no task to complete yet, and a checkbox that does nothing
 *   is worse than no checkbox.
 * @param descriptionField the description field, built by the caller with the source
 *   kind it holds. The renderer places it and does not decide the kind.
 * @param priority Current priority value.
 * @param onPriorityClear Called when the priority X button is tapped. Pass null in Create mode (no X shown).
 * @param dueDate Current due date (null means not set).
 * @param dueTime Current due time (null means not set).
 * @param onDueDateClear Called when the due date X button is tapped. Pass null in Create mode.
 * @param showDueDate Controls whether the due date row is rendered.
 * @param onPriorityClick Click on the Priority row opens the priority picker sheet.
 * @param onDueDateClick Click on the Due Date row opens the date picker sheet.
 * @param startDate Current start date (null means not set).
 * @param startTime Current start time (null means not set).
 * @param startDateCallbacks Callbacks for the start date row. Null = row is hidden.
 * @param project Current project ID, or null.
 * @param projectCallbacks Callbacks for the project row. Null = row is hidden.
 * @param tags Current list of tag IDs.
 * @param tagsCallbacks Callbacks for the tags row. Null = row is hidden.
 * @param recurrence Current recurrence spec, or null.
 * @param recurrenceCallbacks Callbacks for the recurrence row. Null = row is hidden.
 * @param isPinned Whether the task is pinned.
 * @param pinCallbacks Callbacks for the pin toggle row. Null = row is hidden.
 * @param blockedBy IDs of tasks this task depends on.
 * @param followsUp IDs of tasks this task follows up on.
 * @param bannerSections The offers the screen makes to the person — the first-run banner and
 *   the pending AI proposals. Drawn directly under the title and the description, above the
 *   attribute rows, for every task: an offer's place is the editor's decision, not a side
 *   effect of which other sections the caller passes.
 * @param extraSections Optional composable for the task's own state — the tags, the recurrence,
 *   the checklist, the subtasks, the attachments, the backlinks, the series card, the timer and the
 *   logbook. Drawn after the attribute rows — the due date, the priority and the project are what a
 *   person fills in, and child content drawn above them pushes those fields below the fold.
 *   Null — nothing is drawn.
 * @param bottomBar Optional bottom bar content. Typically [TaskSaveBar] in Create mode, null in View mode.
 * @param menuItems List of dropdown menu items. Shown when non-empty. Typically Archive/Delete in View mode.
 * @param onBack Called when the back button is tapped.
 * @param sheets The state the rows open their sheets through. Resolved by the caller, so the
 *   row that opens a sheet and the host that renders it share one state.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TaskEditorContent(
    taskId: String,
    titleState: TextFieldState,
    titleError: String?,
    isCompleted: Boolean,
    onCheckToggle: (() -> Unit)?,
    descriptionField: @Composable () -> Unit,
    priority: TaskPriority,
    onPriorityClear: (() -> Unit)?,
    dueDate: LocalDate?,
    dueTime: LocalTime?,
    dueDates: ImmutableList<LocalDate> = persistentListOf(),
    onDueDateClear: (() -> Unit)?,
    showDueDate: Boolean = true,
    onPriorityClick: (() -> Unit)? = null,
    onDueDateClick: (() -> Unit)? = null,
    someday: Boolean = false,
    reminderState: ReminderOffsetState = ReminderOffsetState.None,
    notificationsEnabled: Boolean = true,
    reminderCallbacks: ReminderRowCallbacks? = null,
    deadline: LocalDate? = null,
    deadlineIsOverdue: Boolean = false,
    deadlineCallbacks: DeadlineRowCallbacks? = null,
    startDate: LocalDate? = null,
    startTime: LocalTime? = null,
    startDateCallbacks: DateRowCallbacks? = null,
    project: ProjectId? = null,
    projectName: String? = null,
    projectColor: Int? = null,
    projectCallbacks: RowCallbacks<ProjectId?>? = null,
    tags: ImmutableList<TagId> = persistentListOf(),
    tagsCallbacks: RowCallbacks<List<TagId>>? = null,
    recurrence: RecurrenceSpec? = null,
    recurrenceCallbacks: RowCallbacks<RecurrenceSpec?>? = null,
    isPinned: Boolean = false,
    pinCallbacks: ToggleCallbacks? = null,
    estimateMinutes: Int? = null,
    estimateCallbacks: RowCallbacks<Int?>? = null,
    workflowState: TaskWorkflowState = TaskWorkflowState.Open,
    workflowStateCallbacks: RowCallbacks<TaskWorkflowState>? = null,
    checklistCount: Int = 0,
    attachmentsCount: Int = 0,
    checklistCallbacks: ChecklistCallbacks? = null,
    attachmentsCallbacks: AttachmentsCallbacks? = null,
    showAttachmentsRow: Boolean = true,
    bannerSections: (@Composable () -> Unit)? = null,
    extraSections: (@Composable () -> Unit)?,
    /**
     * Drawn inside the hero, between the title and the description.
     *
     * The link preview lives here and not in [bannerSections]: it describes the
     * address the *title* names, so it belongs to the hero, and an offer slot should
     * not be able to change where the description sits. Null — nothing is drawn.
     */
    heroExtra: (@Composable () -> Unit)? = null,
    moreParameters: ImmutableList<TaskOptionalProperty> = persistentListOf(),
    bottomBar: (@Composable () -> Unit)?,
    menuItems: ImmutableList<TaskEditorMenuItem>,
    onBack: () -> Unit,
    onAiClick: (() -> Unit)? = null,
    // Null means "this editor hosts no snackbar of its own" — the detail screen
    // wraps the editor in a Scaffold that already carries one, and two hosts
    // would race for the same message. The create screen has no other host, so
    // a failure there had nowhere to go at all.
    snackbarHost: (@Composable () -> Unit)? = null,
    sheets: OverlayState<TaskEditorSheet>,
    savedVisible: Boolean = false,
    /**
     * Whether this editor owns the top bar instead of the shell's destination name.
     *
     * The detail knows which task it shows, so its bar can carry the title once the
     * hero scrolls away; Create has no object yet, and a feature label is the honest
     * thing there. Owning the bar is therefore the detail's choice, not a default.
     */
    ownsBar: Boolean = false,
    /** The task's title, carried by the bar once the hero has scrolled out. */
    taskTitle: String? = null,
    /** The «Выполнено …» line under the hero of a completed task. */
    completedLabel: String? = null,
    /**
     * Whether the title is a field from the first frame.
     *
     * Create's title is: the draft exists to take a title. The detail's is text until
     * it is tapped — the document-style rule — so the hero reads as a title, not as a
     * form field, and a long one ellipsises instead of scrolling inside an input.
     */
    alwaysEditableTitle: Boolean = false,
    /**
     * Whether the title takes the focus as soon as the editor is composed.
     *
     * The capture case asks for it; the detail does not, and its title stays text
     * until it is tapped. See [TaskTitleRow].
     */
    autoFocusTitle: Boolean = false,
) {
    // The scroll offset and the hero's measured height live outside the Scaffold so
    // the bar can read them: the title appears in the bar only once the hero is gone,
    // and showing it before that would print the title twice on one screen.
    val scrollState = rememberScrollState()
    var heroHeightPx by remember { mutableIntStateOf(0) }
    // A blank title is no title: a task whose title the user emptied says nothing in
    // the bar rather than drawing an empty node there.
    val barName = taskTitle?.ifBlank { null }

    // The band the snackbar takes at the bottom of the editor.
    //
    // Material3's `Scaffold` draws the snackbar over the content and reserves
    // nothing for it, and the `+ Ещё` row is the last row of the scroll: under a
    // snackbar that row cannot be pressed, and it is the only way in to the
    // properties that are not on the screen.
    //
    // The band is measured rather than guessed — a message of another length is a
    // band of another height — and reserved as the bottom of the scroll, so the
    // scroll ends above the snackbar and the last row stays reachable.
    var snackbarHeight by remember { mutableStateOf(0.dp) }
    val density = LocalDensity.current
    Scaffold(
        topBar = {
            // Read inside the bar's own scope: scrolling then recomposes the bar and
            // nothing else, so the body does not re-lay-out on every pixel of scroll.
            val heroScrolledOut = heroHeightPx > 0 && scrollState.value >= heroHeightPx
            TaskDetailTopBar(
                onBackClick = onBack,
                onAiClick = onAiClick,
                menuItems = menuItems,
                savedVisible = savedVisible,
                // Owned from the first frame, not from the first scrolled pixel: taking
                // the bar over also swaps in this screen's back arrow, and an arrow that
                // changes identity as the user scrolls would change what back *does* —
                // the screen's flushes the draft, the shell's does not.
                ownsBar = ownsBar,
                // Empty until the hero is gone. That is the intended shape (the
                // wireframe draws `← ⋯`), and the title is on screen in the hero, so
                // naming it twice is the defect. `Tasks` stays the window/a11y label.
                title = barName.takeIf { heroScrolledOut },
            )
        },
        bottomBar = bottomBar ?: {},
        snackbarHost = {
            Box(
                modifier =
                    Modifier.onSizeChanged {
                        snackbarHeight = with(density) { it.height.toDp() }
                    },
            ) {
                snackbarHost?.invoke()
            }
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Column(
            modifier =
                Modifier
                    .padding(padding)
                    .padding(bottom = snackbarHeight)
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(horizontal = TaskSpacing.screenPadding),
            verticalArrangement = Arrangement.spacedBy(TaskSpacing.md),
        ) {
            Column(modifier = Modifier.onSizeChanged { heroHeightPx = it.height }) {
                // Title row
                TaskTitleRow(
                    taskId = taskId,
                    titleState = titleState,
                    isCompleted = isCompleted,
                    onCheckToggle = onCheckToggle,
                    titleError = titleError,
                    completedLabel = completedLabel,
                    alwaysEditable = alwaysEditableTitle,
                    autoFocus = autoFocusTitle,
                )

                // Under the title and above the description: the hero's own extra, which
                // is where a link preview belongs — it describes the title's address, not
                // the task, and it must not push the description out of the hero.
                heroExtra?.invoke()

                // Description
                descriptionField()
            }

            // The offers: the first-run banner and the pending AI proposals.
            //
            // They are drawn here — directly under the hero, above the attribute rows —
            // so their place does not depend on which child sections the caller passes
            // in the extra-sections slot. An offer a person is meant to act on belongs
            // at the top of the screen, not wherever the list of sections happens to end.
            //
            // The spacer is the group gap: the column's own spacing is one step
            // (the md step of TaskSpacing) between the rows of a group, and a group
            // starts after two of them. Without it the offer is one row away from the
            // description and the screen has no rhythm to read.
            bannerSections?.let { offer ->
                Spacer(modifier = Modifier.height(TaskSpacing.md))
                offer()
            }

            // Checklist row
            //
            // The row is drawn when the caller gives the editor a checklist to edit —
            // the create flow does, the detail flow does not (it lists the items under
            // the fields instead). A row that is not drawn is a row that cannot be
            // pressed; what it opened was the sheet, and the sheet is where the items
            // are added, because that is the only surface with an input for them.
            checklistCallbacks?.let { cb ->
                TaskAttributeCard(
                    icon = Icons.Filled.Checklist,
                    label = if (checklistCount > 0) "Checklist ($checklistCount)" else "Checklist",
                    isActive = checklistCount > 0,
                    onClick = cb.onOpen,
                    modifier = Modifier.testTag(TestTags.TASK_EDITOR_CHECKLIST_ROW),
                )
            }

            // Attachments row
            //
            // The row and the sheet are two different things that share one bundle
            // of callbacks: the row opens the sheet, and the sheet needs the
            // callbacks to add a link or a file. A caller that lists its
            // attachments under the fields instead — the task detail does — draws
            // no row here, and the sheet it opens from there still works.
            if (showAttachmentsRow) {
                attachmentsCallbacks?.let { cb ->
                    TaskAttributeCard(
                        icon = Icons.Filled.AttachFile,
                        label =
                            if (attachmentsCount > 0) {
                                "Attachments ($attachmentsCount)"
                            } else {
                                "Attachments"
                            },
                        isActive = attachmentsCount > 0,
                        onClick = cb.onOpen,
                        modifier = Modifier.testTag(TestTags.TASK_EDITOR_ATTACHMENTS_ROW),
                    )
                }
            }

            // Workflow-state row
            //
            // Shown after completion too, because the state records how the work went
            // and completion does not erase that. It is inert there: a completed task
            // is shown, not re-planned.
            workflowStateCallbacks?.let { cb ->
                TaskAttributeCard(
                    icon = Icons.Filled.PlayArrow,
                    label = workflowState.label(),
                    isActive = workflowState != TaskWorkflowState.Open,
                    onClick = cb.onClick ?: { sheets.show(TaskEditorSheet.WorkflowState) },
                    enabled = !isCompleted,
                    modifier = Modifier.testTag(TestTags.TASK_EDITOR_WORKFLOW_STATE_ROW),
                )
            }

            // Priority row
            TaskEditorPriorityRow(
                priority = priority,
                onPriorityClick = onPriorityClick ?: { sheets.show(TaskEditorSheet.Priority) },
                onPriorityClear = onPriorityClear,
            )

            // Estimate row
            estimateCallbacks?.let { cb ->
                TaskEditorEstimateRow(
                    estimateMinutes = estimateMinutes,
                    onEstimateClick = cb.onClick ?: { sheets.show(TaskEditorSheet.Estimate) },
                    onEstimateClear = cb.onClear,
                )
            }

            // Due date row
            if (showDueDate) {
                TaskEditorDueDateRow(
                    dueDate = dueDate,
                    dueTime = dueTime,
                    dueDates = dueDates,
                    onDueDateClick = onDueDateClick ?: { sheets.show(TaskEditorSheet.Date) },
                    onDueDateClear = onDueDateClear,
                    labelTestTag = TestTags.TASK_EDITOR_DUE_DATE_ROW_LABEL,
                    someday = someday,
                )
            }

            // The reminder row.
            //
            // It sits right under the due date, because a reminder is a fact
            // *about* the due moment — the row is always there, because a row
            // that appears only once something is set is a row nobody finds.
            reminderCallbacks?.let { cb ->
                TaskEditorReminderRow(
                    reminderState = reminderState,
                    notificationsEnabled = notificationsEnabled,
                    onReminderClick = cb.onClick ?: { sheets.show(TaskEditorSheet.Reminder) },
                    onReminderClear = cb.onClear,
                )
            }

            // The deadline row.
            //
            // The deadline is the bound by which the work has to be done; it is
            // not the due date, and it is not touched by it.
            deadlineCallbacks?.let { cb ->
                TaskEditorDeadlineRow(
                    deadline = deadline,
                    isOverdue = deadlineIsOverdue,
                    onDeadlineClick = cb.onClick ?: { sheets.show(TaskEditorSheet.Deadline) },
                    onDeadlineClear = cb.onClear,
                )
            }

            // Start date row
            startDateCallbacks?.let { cb ->
                StartDateRow(
                    startDate = startDate,
                    startTime = startTime,
                    callbacks = cb,
                    onStartDateClick = { sheets.show(TaskEditorSheet.StartDate) },
                )
            }

            // Project row
            projectCallbacks?.let { cb ->
                val projectLabel =
                    when {
                        project == null -> "No project"
                        !projectName.isNullOrBlank() -> projectName
                        else -> "Project unavailable"
                    }
                TaskAttributeCard(
                    icon = if (project != null) null else Icons.Filled.Folder,
                    label = projectLabel,
                    isActive = project != null,
                    leadingContent =
                        if (project != null) {
                            {
                                if (projectColor != null) {
                                    Box(
                                        modifier =
                                            Modifier
                                                .size(14.dp)
                                                .clip(CircleShape)
                                                .background(Color(projectColor)),
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Filled.Folder,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(TaskSpacing.iconSize),
                                    )
                                }
                            }
                        } else {
                            null
                        },
                    onClick = cb.onClick ?: { sheets.show(TaskEditorSheet.Project) },
                    trailingContent =
                        if (cb.onClear != null && project != null) {
                            {
                                IconButton(
                                    onClick = cb.onClear,
                                    modifier =
                                        Modifier
                                            .touchTarget()
                                            .size(24.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Close,
                                        contentDescription = "Clear project",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        } else {
                            null
                        },
                    modifier = Modifier.testTag(TestTags.TASK_EDITOR_PROJECT_ROW),
                )
            }
            // Tags row
            tagsCallbacks?.let { cb ->
                TaskAttributeCard(
                    icon = Icons.AutoMirrored.Filled.Label,
                    label = if (tags.isEmpty()) "Add tags" else "${tags.size} tag${if (tags.size > 1) "s" else ""}",
                    isActive = tags.isNotEmpty(),
                    onClick = cb.onClick ?: { sheets.show(TaskEditorSheet.Tags) },
                    modifier = Modifier.testTag(TestTags.TASK_EDITOR_TAGS_ROW),
                )
            }

            // Recurrence row
            recurrenceCallbacks?.let { cb ->
                TaskAttributeCard(
                    icon = Icons.Filled.Repeat,
                    label = recurrence?.let { "Repeats" } ?: "No repeat",
                    isActive = recurrence != null,
                    onClick = cb.onClick ?: { sheets.show(TaskEditorSheet.Recurrence) },
                    testTag = TestTags.TASK_EDITOR_RECURRENCE_LABEL,
                    modifier = Modifier.testTag(TestTags.TASK_EDITOR_RECURRENCE_ROW),
                )
            }

            // Pin row
            pinCallbacks?.let { cb ->
                TaskAttributeCard(
                    icon = Icons.Filled.PushPin,
                    label = if (isPinned) "Pinned" else "Not pinned",
                    isActive = isPinned,
                    onClick = cb.onToggle,
                    modifier =
                        Modifier
                            .testTag(TestTags.TASK_EDITOR_PIN_ROW),
                )
            }

            // The child's own content: the checklist, the tags, the subtasks, the
            // logbook, the time tracking — everything the caller supplies that shows
            // the task's state.
            //
            // It is drawn after the attribute rows, not before them: the due date, the
            // priority and the project are what a person fills in, and content drawn
            // above them pushes those fields below the fold.
            //
            // The spacer is the group gap — the child's own content is a group of its
            // own, and it starts one step further down than the rows beside it.
            extraSections?.let { sections ->
                Spacer(modifier = Modifier.height(TaskSpacing.md))
                sections()
            }

            // The `+ Ещё` row.
            //
            // It is drawn last, under everything the task has: it is the way in to
            // the properties that are not on the screen — the attachments, the
            // logbook, the related tasks, the time, the state — and it is the way
            // in only for a task that has none of them. A task that has an
            // attachment does not need a row that offers to add one.
            if (moreParameters.isNotEmpty()) {
                TaskAttributeCard(
                    icon = Icons.Filled.Add,
                    label = "+ Ещё",
                    onClick = { sheets.show(TaskEditorSheet.MoreParameters) },
                    modifier = Modifier.testTag(TestTags.TASK_EDITOR_MORE_PARAMETERS_ROW),
                )
            }

            Spacer(modifier = Modifier.height(TaskSpacing.xl))
        }
    }
}

@Composable
private fun StartDateRow(
    startDate: LocalDate?,
    startTime: LocalTime?,
    callbacks: DateRowCallbacks,
    onStartDateClick: () -> Unit,
) {
    val label =
        when {
            startDate == null -> stringResource(Res.string.task_no_start_date)
            else -> localizedDueDateWithTime(startDate, startTime)
        }
    TaskAttributeCard(
        icon = Icons.Filled.CalendarToday,
        label = label,
        isActive = startDate != null,
        onClick = callbacks.onClick ?: onStartDateClick,
        modifier = Modifier.testTag(TestTags.TASK_EDITOR_START_DATE_ROW),
    )
}

/**
 * The editor of a task whose upstream **owns** the title and the description.
 *
 * The upstream may replace the value with anything, including a value the field produced
 * earlier, so the source carries the count of the replacements. That count is the owner's
 * business: the editor does not keep it, and it does not decide whether the count moved —
 * it hands the source to the bridge and shows what comes back.
 *
 * @param titleSource the title's source. The owner builds it, and its type says who may
 *   replace the title.
 * @param descriptionSource the description's source, in the same shape.
 * @param onTitleChange called with the title the user typed.
 * @param onDescriptionChange called with the description's HTML as the user edits.
 * @param sheets the state the sheets are opened through and rendered from. The caller's rows
 *   open a sheet through this state, so the caller owns it and hands it over — there is no
 *   default, because a default is a second state, and two states are two states that will
 *   not agree.
 * @param titleError the message drawn under the title field when the title cannot be saved.
 * @param snackbarHost where transient failures land. `null` for an editor inside a surface
 *   that already hosts a snackbar.
 * @param savedVisible whether the top bar shows the "Saved" pill.
 * @param completedLabel the «Выполнено …» line under the hero, for a completed task. Null
 *   for a task still in work, and for a task whose completion date the caller does not have.
 * @param barTitle the task's title for the bar's collapsed state. The bar reads it once the
 *   hero has scrolled away; null means the caller does not want the bar to name the task.
 * @param titleFlush the handle the title's push is asked through, when the caller owns it.
 *   The bridge pushes the field's text upstream a beat after the keystroke, so a caller
 *   that writes the draft on its way out asks for that push through the handle first.
 *   Null — the editor makes its own handle and asks through it on disposal.
 * @param descriptionFlush the handle the description's push is asked through. See
 *   [titleFlush].
 */
@Composable
fun TaskEditorContent(
    model: TaskEditorModel,
    titleSource: OwnedText,
    descriptionSource: OwnedText,
    onTitleChange: (String) -> Unit,
    onDescriptionChange: (String) -> Unit,
    callbacks: TaskEditorCallbacks,
    isCompleted: Boolean = false,
    now: Instant,
    sheets: OverlayState<TaskEditorSheet>,
    showAttachmentsRow: Boolean = true,
    titleError: String? = null,
    snackbarHost: (@Composable () -> Unit)? = null,
    savedVisible: Boolean = false,
    completedLabel: String? = null,
    barTitle: String? = null,
    /** The link preview under the title; see the private editor's [heroExtra]. */
    heroExtra: (@Composable () -> Unit)? = null,
    /** Whether the title takes the focus when the editor opens. See [TaskTitleRow]. */
    autoFocusTitle: Boolean = false,
    titleFlush: TextFieldFlush? = null,
    descriptionFlush: TextFieldFlush? = null,
) {
    // The handles the fields' push is asked through.
    //
    // The editor owns the fields, so the editor owns the ask: the bridge unbinds a
    // handle when the field leaves, and Compose disposes the children before the
    // parent — a screen that asked in its own disposal would be asking a handle that
    // is already unbound, and the flush would do nothing.
    //
    // A caller that writes the draft on its way out needs the handle itself: it asks
    // for the push *before* the write, and the write carries the last keystroke. The
    // handle it passes in is bound to the same field, so the ask goes to the same
    // place either way.
    val ownTitleFlush = remember { TextFieldFlush() }
    val ownDescriptionFlush = remember { TextFieldFlush() }
    val titleHandle = titleFlush ?: ownTitleFlush
    val descriptionHandle = descriptionFlush ?: ownDescriptionFlush

    TaskEditorScaffold(
        model = model,
        callbacks = callbacks,
        titleState = rememberBridgedTextFieldState(titleSource, onTitleChange, titleHandle),
        descriptionField = {
            TaskDescriptionField(
                taskId = model.taskId?.value ?: "",
                source = descriptionSource,
                onDescriptionChange = onDescriptionChange,
                alwaysEditable = false,
                onSearchInternalLinks = callbacks.searchInternalLinks,
                flush = descriptionHandle,
            )
        },
        isCompleted = isCompleted,
        now = now,
        sheets = sheets,
        showAttachmentsRow = showAttachmentsRow,
        titleError = titleError,
        snackbarHost = snackbarHost,
        savedVisible = savedVisible,
        completedLabel = completedLabel,
        barTitle = barTitle,
        heroExtra = heroExtra,
        autoFocusTitle = autoFocusTitle,
    )

    // The title's flush is asked here: this effect is registered after the field's,
    // so it is disposed before it and the handle is still bound. The description asks
    // for its own flush — it is a child of this composable, and a child is disposed
    // before its parent.
    FlushFieldsOnDispose(titleHandle)
}

/**
 * The editor of a task whose upstream **loads** the title and the description once.
 *
 * The upstream replaces the value only with one the field never produced, so the echo guard
 * needs no lifting and there is no count to read. That is a different kind of source, and
 * it is a different editor: the kind is a compile-time property of the parameter, not a
 * question this component answers at runtime.
 *
 * @param titleSource the title's source. The owner builds it, and its type says who may
 *   replace the title.
 * @param descriptionSource the description's source, in the same shape.
 * @param onTitleChange called with the title the user typed.
 * @param onDescriptionChange called with the description's HTML as the user edits.
 * @param sheets the state the sheets are opened through and rendered from. The caller's rows
 *   open a sheet through this state, so the caller owns it and hands it over — there is no
 *   default, because a default is a second state, and two states are two states that will
 *   not agree.
 * @param titleError see [TaskEditorContent]. No default here either.
 * @param snackbarHost see [TaskEditorContent].
 */
@Composable
fun TaskCreateEditorContent(
    model: TaskEditorModel,
    titleSource: StaticText,
    descriptionSource: StaticText,
    onTitleChange: (String) -> Unit,
    onDescriptionChange: (String) -> Unit,
    callbacks: TaskEditorCallbacks,
    now: Instant,
    sheets: OverlayState<TaskEditorSheet>,
    titleError: String?,
    snackbarHost: (@Composable () -> Unit)? = null,
    /**
     * Whether the title takes the focus when the editor opens.
     *
     * The caller decides, not this function: whether an opening is a capture is the
     * caller's knowledge (a prepared draft is a different opening), and the decision
     * does not belong to a renderer.
     */
    autoFocusTitle: Boolean = false,
    /**
     * The flush for the bridged title field. The save writes the draft, and the
     * draft is fed by the field's push, which lands a beat after the keystroke — so
     * the save asks for the push through the handle before it writes.
     */
    titleFlush: TextFieldFlush? = null,
    /**
     * The flush for the description field. The save writes the draft, and the
     * field's dispatch lands a beat after the change — so the save asks for the
     * dispatch through the handle before it writes.
     */
    descriptionFlush: TextFieldFlush? = null,
) {
    TaskEditorScaffold(
        model = model,
        callbacks = callbacks,
        // The create editor writes at a moment of its own choosing — the save — and
        // never writes on the way out. The fields therefore do not push their text
        // when they leave the composition: the push would hand the upstream the text
        // of a draft the person threw away, and the draft the discard cleared would
        // come back.
        titleState =
            rememberBridgedTextFieldState(
                source = titleSource,
                onTextChanged = onTitleChange,
                flush = titleFlush,
                flushOnDispose = false,
            ),
        descriptionField = {
            TaskDescriptionField(
                taskId = model.taskId?.value ?: "",
                source = descriptionSource,
                onDescriptionChange = onDescriptionChange,
                alwaysEditable = true,
                onSearchInternalLinks = callbacks.searchInternalLinks,
                flush = descriptionFlush,
                flushOnDispose = false,
            )
        },
        isCompleted = false,
        now = now,
        sheets = sheets,
        titleError = titleError,
        snackbarHost = snackbarHost,
        // Create's title is a field from the first frame: the draft exists to take
        // one, and a title that must be tapped before typing is a tap between the
        // person and the thing they opened the screen to do.
        alwaysEditableTitle = true,
        autoFocusTitle = autoFocusTitle,
    )
}

/**
 * Unpacks [TaskEditorModel] and [TaskEditorCallbacks] into explicit parameters.
 *
 * The fields are already bridged by the caller, so this is where the two kinds meet: the
 * editor renders what it is given and never asks which kind of upstream it has.
 *
 * The scaffold also owns the sheets. There is exactly one state, and the row that opens a
 * sheet and the host that renders it share it — the state the caller's rows show into is
 * the state the host reads. The editor used to build a second model and a second callback
 * bundle for the host, which meant the host answered from values the editor no longer had:
 * a task id of `null` for a task that exists, and an empty checklist for a draft that had
 * items.
 *
 * The state is handed over, not defaulted. A default would be a second state, and the row
 * that opens a sheet and the host that renders it would be looking at different ones —
 * which is the bug this editor had, in the shape of a fallback.
 */
@Composable
private fun TaskEditorScaffold(
    model: TaskEditorModel,
    callbacks: TaskEditorCallbacks,
    titleState: TextFieldState,
    descriptionField: @Composable () -> Unit,
    isCompleted: Boolean,
    now: Instant,
    sheets: OverlayState<TaskEditorSheet>,
    showAttachmentsRow: Boolean = true,
    titleError: String? = null,
    snackbarHost: (@Composable () -> Unit)? = null,
    savedVisible: Boolean = false,
    completedLabel: String? = null,
    barTitle: String? = null,
    alwaysEditableTitle: Boolean = false,
    heroExtra: (@Composable () -> Unit)? = null,
    autoFocusTitle: Boolean = false,
) {
    // The deadline is overdue when it sits before today. "Today" comes from the
    // same `now` the rest of the editor is given, so the row and the sheet that
    // sets it agree on which day it is.
    val today = now.toLocalDateTime(TimeZone.currentSystemDefault()).date

    // A completed task is shown, not re-planned. The rows keep their values — they
    // are facts about the task — but the ✕ that erases one is not an affordance a
    // finished task offers: clearing the date of work already done changes nothing
    // a person means. Gated here, once, rather than at each row's call site.

    TaskEditorContent(
        taskId = model.taskId?.value ?: "",
        titleState = titleState,
        titleError = titleError,
        isCompleted = isCompleted,
        onCheckToggle = callbacks.onCheckToggle,
        descriptionField = descriptionField,
        priority = model.priority,
        onPriorityClear = callbacks.priority.withoutClearWhen(isCompleted).onClear,
        dueDate = model.dueDate,
        dueTime = model.dueTime,
        dueDates = model.dueDates,
        onDueDateClear = callbacks.dueDate.withoutClearWhen(isCompleted).onClear,
        showDueDate = true,
        onPriorityClick = callbacks.priority.onClick,
        onDueDateClick = callbacks.dueDate.onClick,
        someday = model.someday,
        reminderState = model.reminderState,
        notificationsEnabled = model.notificationsEnabled,
        reminderCallbacks = callbacks.reminder?.withoutClearWhen(isCompleted),
        deadline = model.deadline,
        deadlineIsOverdue = TaskComputed.isDeadlineOverdue(model.deadline, today, isCompleted),
        deadlineCallbacks = callbacks.deadline?.withoutClearWhen(isCompleted),
        startDate = model.startDate,
        startTime = model.startTime,
        startDateCallbacks = callbacks.startDate?.withoutClearWhen(isCompleted),
        project = model.project,
        projectName = model.projectName,
        projectColor = model.projectColor,
        projectCallbacks = callbacks.project?.withoutClearWhen(isCompleted),
        tags = model.tags,
        tagsCallbacks = callbacks.tags?.withoutClearWhen(isCompleted),
        recurrence = model.recurrence,
        recurrenceCallbacks = callbacks.recurrence?.withoutClearWhen(isCompleted),
        isPinned = model.isPinned,
        pinCallbacks = callbacks.pin,
        estimateMinutes = model.estimateMinutes,
        estimateCallbacks = callbacks.estimate?.withoutClearWhen(isCompleted),
        workflowState = model.workflowState,
        workflowStateCallbacks = callbacks.workflowState,
        checklistCount = model.checklist.size,
        attachmentsCount = model.attachments.size,
        checklistCallbacks = callbacks.checklist,
        attachmentsCallbacks = callbacks.attachments,
        showAttachmentsRow = showAttachmentsRow,
        bannerSections = callbacks.bannerSections,
        extraSections = callbacks.extraSections,
        moreParameters = model.moreParameters,
        bottomBar = callbacks.bottomBar,
        menuItems = callbacks.menuItems,
        onBack = callbacks.onBack,
        onAiClick = callbacks.onAiClick,
        snackbarHost = snackbarHost,
        sheets = sheets,
        savedVisible = savedVisible,
        // Owning the bar is what lets it name the task. Only the detail has a task to
        // name, so only the detail's call supplies a title; Create leaves the shell's
        // `Tasks` label alone rather than replacing it with an empty bar.
        ownsBar = barTitle != null,
        taskTitle = barTitle,
        completedLabel = completedLabel,
        alwaysEditableTitle = alwaysEditableTitle,
        heroExtra = heroExtra,
        autoFocusTitle = autoFocusTitle,
    )

    TaskEditorSheetsHost(
        model = model,
        callbacks = callbacks,
        activeSheet = sheets.sheet,
        // Passed down so the time-entry sheet's "now" default comes from the one
        // place that resolved the clock, rather than from a clock this screen
        // reaches for itself (#91). `now` is required, so a caller that has not
        // decided what "now" is cannot compile.
        now = now,
        onSheetDismiss = { sheets.dismissSheet() },
        isCompleted = isCompleted,
    )
}

// ─── Helpers ────────────────────────────────────────────────────────────────

// ===== Preview =====

@Preview
@Composable
private fun TaskEditorContentEmptyPreview() =
    PreviewThemed(darkTheme = false, useSurface = false) {
        TaskEditorContent(
            taskId = "",
            titleState = TextFieldState(""),
            titleError = null,
            isCompleted = false,
            onCheckToggle = null,
            descriptionField = {
                TaskDescriptionField(
                    taskId = "",
                    source = StaticText(""),
                    onDescriptionChange = {},
                    alwaysEditable = true,
                )
            },
            priority = TaskPriority.None,
            onPriorityClear = null,
            dueDate = null,
            dueTime = null,
            onDueDateClear = null,
            extraSections = null,
            bottomBar = null,
            menuItems = persistentListOf(),
            onBack = {},
            sheets = rememberOverlayState<TaskEditorSheet>(),
        )
    }

@Preview
@Composable
private fun TaskEditorContentFilledPreview() =
    PreviewThemed(darkTheme = false, useSurface = false) {
        val today = PreviewFixtures.today
        TaskEditorContent(
            taskId = "",
            titleState = TextFieldState("Buy groceries"),
            titleError = null,
            isCompleted = false,
            onCheckToggle = null,
            descriptionField = {
                TaskDescriptionField(
                    taskId = "",
                    source = StaticText("<p>Milk, eggs, bread</p>"),
                    onDescriptionChange = {},
                    alwaysEditable = true,
                )
            },
            priority = TaskPriority.High,
            onPriorityClear = {},
            dueDate = today,
            dueTime = LocalTime(14, 30),
            onDueDateClear = {},
            extraSections = null,
            bottomBar = null,
            menuItems =
                persistentListOf(
                    TaskEditorMenuItem("Archive", onClick = {}),
                    TaskEditorMenuItem("Delete", onClick = {}),
                ),
            onBack = {},
            sheets = rememberOverlayState<TaskEditorSheet>(),
        )
    }

@Preview
@Composable
private fun TaskEditorContentDarkPreview() =
    PreviewThemed(darkTheme = true, useSurface = false) {
        val today = PreviewFixtures.today
        val sampleTask = TaskPreviewSamples.task(id = "t2", title = "Review PR")
        TaskEditorContent(
            taskId = "",
            titleState = TextFieldState("Review PR"),
            titleError = null,
            isCompleted = false,
            onCheckToggle = null,
            descriptionField = {
                TaskDescriptionField(
                    taskId = "",
                    source = StaticText(""),
                    onDescriptionChange = {},
                    alwaysEditable = true,
                )
            },
            priority = TaskPriority.Urgent,
            onPriorityClear = {},
            dueDate = today,
            dueTime = null,
            onDueDateClear = {},
            extraSections = null,
            bottomBar = null,
            menuItems =
                persistentListOf(
                    TaskEditorMenuItem("Archive", onClick = {}),
                    TaskEditorMenuItem("Delete", onClick = {}),
                ),
            onBack = {},
            sheets = rememberOverlayState<TaskEditorSheet>(),
        )
    }
