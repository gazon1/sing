// `now` is a required parameter, passed on to `TimeEntryEditorSheet` and to the
// nested `TaskEditorContent`. It used to be read here as `Clock.System.now()`
// behind a file-level suppression, whose recorded reason was that threading it is
// four signature changes across three screens "ending in a call no desktop Compose
// test on this host can execute (#201)". The four signatures are made; the reason
// described a difficulty rather than a blocker, and a suppression justified by work
// not yet done tends to outlive the work.

package com.singularity.todo.feature.tasks.presentation.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.singularity.todo.core.files.FilePickPurpose
import com.singularity.todo.core.files.rememberAppFilePicker
import com.singularity.todo.core.linkpreview.LinkPreviewState
import com.singularity.todo.core.linkpreview.PreviewUrls
import com.singularity.todo.core.notifications.NotificationSettingsPort
import com.singularity.todo.core.notifications.rememberNotificationPermissionRequester
import com.singularity.todo.core.platform.TimeZoneProvider
import com.singularity.todo.core.refresh.RefreshableContent
import com.singularity.todo.core.reminders.ReminderOffsetState
import com.singularity.todo.core.search.SearchMode
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.BlockedCompletionDialog
import com.singularity.todo.core.ui.components.ImeAwareNavigationBackHandler
import com.singularity.todo.core.ui.components.Notification
import com.singularity.todo.core.ui.components.NotificationHost
import com.singularity.todo.core.ui.components.TaggedSnackbarHost
import com.singularity.todo.core.ui.components.formatDateCount
import com.singularity.todo.core.ui.components.localizedShortDateWithYear
import com.singularity.todo.core.ui.components.rememberDialogState
import com.singularity.todo.core.ui.detail.rememberSavedPillState
import com.singularity.todo.core.ui.rich.LinkKind
import com.singularity.todo.core.ui.rich.LinkResult
import com.singularity.todo.feature.attachments.AttachmentsIntent
import com.singularity.todo.feature.attachments.AttachmentsUiEvent
import com.singularity.todo.feature.attachments.AttachmentsViewModel
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.search.domain.port.InternalLinkRepository
import com.singularity.todo.feature.tasks.domain.model.DependencyVerb
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import com.singularity.todo.feature.tasks.domain.model.TaskWorkflowState
import com.singularity.todo.feature.tasks.domain.state.FirstRun
import com.singularity.todo.feature.tasks.domain.state.ScheduleChange
import com.singularity.todo.feature.tasks.domain.state.TaskDetailExtras
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.domain.state.TaskDetailUiEvent
import com.singularity.todo.feature.tasks.domain.state.TaskEditorSheet
import com.singularity.todo.feature.tasks.domain.state.TaskTitleValidation
import com.singularity.todo.feature.tasks.presentation.components.TaskAiBottomSheet
import com.singularity.todo.feature.tasks.presentation.components.detail.AttachmentsCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.DateRowCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.DeadlineRowCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.FirstRunSection
import com.singularity.todo.feature.tasks.presentation.components.detail.LinkedBacklinksCard
import com.singularity.todo.feature.tasks.presentation.components.detail.LogbookSection
import com.singularity.todo.feature.tasks.presentation.components.detail.RelatedTaskItemUi
import com.singularity.todo.feature.tasks.presentation.components.detail.RelatedTasksSection
import com.singularity.todo.feature.tasks.presentation.components.detail.ReminderRowCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.RowCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.ScheduleCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.SubtasksSection
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskDetailAttachmentsSection
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskDetailChecklistSection
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskDetailProposalSection
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskDetailRecurrenceSection
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskDetailTagsSection
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskEditorCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskEditorContent
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskEditorMenuItem
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskEditorModel
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskLinkPreview
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskOptionalProperty
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskSeriesCard
import com.singularity.todo.feature.tasks.presentation.components.detail.ToggleCallbacks
import com.singularity.todo.feature.tasks.presentation.components.detail.hiddenOptionalProperties
import com.singularity.todo.feature.tasks.presentation.components.detail.rememberSavedOptionalProperties
import com.singularity.todo.feature.tasks.presentation.nav.LocalTasksNavigator
import com.singularity.todo.feature.tasks.presentation.state.TaskDetailUiState
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskDetailCoordinator
import com.singularity.todo.feature.timetracking.domain.model.hasTrackedTime
import com.singularity.todo.feature.timetracking.presentation.components.TimeEntryEditorSheet
import com.singularity.todo.feature.timetracking.presentation.components.TimeTrackingSection
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.completed_on
import singularity_todo.shared.generated.resources.menu_archive
import singularity_todo.shared.generated.resources.menu_delete
import singularity_todo.shared.generated.resources.menu_restore
import kotlin.time.Instant

/**
 * The task detail, as a screen.
 *
 * ## The order of the screen
 *
 * Top to bottom: the hero (the title and the description), the offers — the first-run
 * banner and the stack of pending AI proposals — the attribute rows (the priority, the
 * estimate, the due date, the start date, the project, the tags, the recurrence, the
 * pin and the workflow state), and then the task's own sections (the related tasks,
 * tags, checklist items, subtasks, attachments, backlinks, series card, timer and
 * logbook).
 *
 * The offers have a place of their own: they sit above the attribute rows for every
 * task, and where they sit does not depend on which sections the task happens to carry.
 * An offer a person is meant to act on is reachable without scrolling past the whole
 * task. The attribute rows keep the order they have always had.
 */
@Suppress("LongMethod", "CyclomaticComplexMethod", "FunctionSignature")
@Composable
fun TaskDetailContent(
    coordinator: TaskDetailCoordinator,
    modifier: Modifier = Modifier,
    now: Instant,
) {
    val state by coordinator.stateFlow.collectAsStateWithLifecycle()
    val navigator = LocalTasksNavigator.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var showAiSheet by rememberSaveable { mutableStateOf(false) }
    // The pill that says an inline edit landed — the same state holder the note editor
    // uses. The screen is the single collector of this channel, so it pulses the holder
    // here rather than collecting the flow a second time.
    val savedPill = rememberSavedPillState()
    // Separate flag rather than one `showSheet` enum: the two sheets are
    // reachable from two different sections far apart in the list, and an enum
    // would mean every call site names a state it does not own.
    var showTimeEntrySheet by rememberSaveable { mutableStateOf(false) }
    val sheets = rememberDialogState<TaskEditorSheet>()
    // One collector, one owner.
    //
    // The events live in a channel, and a channel has one consumer: two
    // collectors of the same flow split the events between them, and each
    // collector keeps only the ones it recognises. This screen had two — one
    // for the "saved" message, one inside NotificationHost — so whether the
    // undo toast appeared was a matter of which collector the event landed in.
    // The delete flow measured it landing wrong: after "Удалить" the undo
    // toast was not on the screen at all.
    //
    // So the screen collects once and hands the notifications over.
    val notifications = remember { Channel<Notification>(Channel.BUFFERED) }

    LaunchedEffect(coordinator.events) {
        coordinator.events.collect { event ->
            when (event) {
                // A debounced inline edit landed. Pulse the pill without a snackbar:
                // autosaves on every pause are not operations the user asked for.
                TaskDetailUiEvent.SavedPulse -> {
                    savedPill.pulse()
                }

                is TaskDetailUiEvent.Saved -> {
                    scope.launch {
                        snackbarHostState.showSnackbar(
                            message = event.message,
                            duration = SnackbarDuration.Short,
                        )
                    }
                }

                is TaskDetailUiEvent.Error -> {
                    notifications.send(Notification.Error(event.message))
                }

                is TaskDetailUiEvent.UndoDelete -> {
                    notifications.send(
                        Notification.Undo(
                            title = "Task deleted",
                            actionLabel = "Undo",
                            onAction = { coordinator.onIntent(TaskDetailIntent.Domain.Restore) },
                        ),
                    )
                }

                is TaskDetailUiEvent.UndoArchive -> {
                    notifications.send(
                        Notification.Undo(
                            title = "Task archived",
                            actionLabel = "Undo",
                            onAction = { coordinator.onIntent(TaskDetailIntent.Domain.Restore) },
                            onDeclined = { navigator.back() },
                        ),
                    )
                }

                is TaskDetailUiEvent.UndoRemoveTag -> {
                    notifications.send(
                        Notification.Undo(
                            title = "Tag \"${event.tagName}\" removed",
                            actionLabel = "Undo",
                            onAction = {
                                coordinator.onIntent(TaskDetailIntent.Domain.RestoreTag(event.tagId))
                            },
                        ),
                    )
                }

                is TaskDetailUiEvent.UndoDeleteChecklistItem -> {
                    notifications.send(
                        Notification.Undo(
                            title = "Item deleted",
                            actionLabel = "Undo",
                            onAction = {
                                coordinator.onIntent(
                                    TaskDetailIntent.Domain.RestoreChecklistItem(event.item),
                                )
                            },
                        ),
                    )
                }

                is TaskDetailUiEvent.UndoDeleteSubtask -> {
                    notifications.send(
                        Notification.Undo(
                            title = "Subtask \"${event.title}\" deleted",
                            actionLabel = "Undo",
                            onAction = {
                                coordinator.onIntent(TaskDetailIntent.Domain.RestoreSubtask(event.taskId))
                            },
                        ),
                    )
                }

                is TaskDetailUiEvent.UndoDeleteSeries -> {
                    notifications.send(
                        Notification.Undo(
                            title = "Series deleted · ${formatDateCount(event.dates)}",
                            actionLabel = "Undo",
                            onAction = {
                                coordinator.onIntent(TaskDetailIntent.Domain.RestoreSeries(event.taskIds))
                            },
                            // The screen leaves when the offer is declined — not before it
                            // is made. The toast lives in this screen's composition, so a
                            // navigation that came first would destroy the very offer it
                            // was supposed to accompany: the user would see the series
                            // archived and no way back.
                            onDeclined = { navigator.back() },
                        ),
                    )
                }

                TaskDetailUiEvent.NavigateBack -> {
                    notifications.send(Notification.NavigateBack)
                }
            }
        }
    }

    // The system back press means what the editor's back button means — and
    // with the keyboard open it means "close the keyboard" first. The task
    // detail edits its title and its description in place, so a back press
    // that leaves the screen while the keyboard is up throws the edit away.
    //
    // With the keyboard down, the back press is the navigation's: the screen
    // does not listen for it, so the navigation can preview the pop and let it
    // follow the finger. What the screen still owes the pop — the draft that
    // has to be written before the entry leaves — rides along with it.
    ImeAwareNavigationBackHandler()

    // The draft is this entry's own business, and this entry's own disposal asks
    // for it: when the entry leaves the composition — a pop, a graph that is left,
    // a completed predictive gesture — the draft is written here.
    //
    // It used to be registered with the navigation, so that the pop would run it.
    // That made the flush the *navigation's* business, and the navigation is not
    // the only thing being popped: an app-wide registry of such callbacks runs
    // the actions of whichever entry happens to be leaving (#3298). The entry
    // knows its own draft, so the entry asks for the write itself.
    //
    // The write itself belongs to the writer's scope, so it lands even though this
    // entry's ViewModel — and its scope — are cleared right after this.
    DisposableEffect(coordinator) {
        onDispose { coordinator.flushDraft() }
    }

    NotificationHost(
        events = notifications.receiveAsFlow(),
        onNavigateBack = { navigator.back() },
    )

    Box(modifier = modifier.fillMaxSize()) {
        RefreshableContent {
            when (val s = state) {
                TaskDetailUiState.Loading -> {
                    LoadingState()
                }

                is TaskDetailUiState.Error -> {
                    ErrorState(
                        message = s.message,
                        onRetry = { coordinator.retry() },
                    )
                }

                is TaskDetailUiState.Loaded -> {
                    val ui = s.ui
                    val extras = s.extras

                    // The offers the screen makes: the first-run banner and the pending
                    // AI proposals. `Unresolved` means the coordinator's cold-start work
                    // has not landed yet — there is nothing to show, and inventing an
                    // empty offer would flash a section that disappears a frame later.
                    val offers =
                        when (extras) {
                            is TaskDetailExtras.Unresolved -> null
                            is TaskDetailExtras.Ready -> extras
                        }
                    val firstRun = offers?.firstRun ?: FirstRun.Unresolved
                    val proposals = offers?.proposals ?: persistentListOf()
                    val proposalFailures = offers?.proposalFailures ?: persistentMapOf()

                    // The zone the completion date is rendered in. The injected provider,
                    // not `TimeZone.currentSystemDefault()`: the port is what the rest of
                    // the app reads "today" through, so a screen that reached past it
                    // would disagree with them on a simulated clock.
                    val timeZone: TimeZone = koinInject<TimeZoneProvider>().current()

                    // The notification permission and the way out of it.
                    //
                    // The permission state decides whether the reminder row
                    // says «Уведомления выключены» or the offset it holds.
                    // The settings port decides whether there is a screen to
                    // open at all — the desktop app has none, so it offers no
                    // action rather than one that opens nothing.
                    val notificationPermission = rememberNotificationPermissionRequester()
                    val notificationSettings: NotificationSettingsPort = koinInject()
                    val canOpenNotificationSettings = notificationSettings.isSupported

                    val attachmentsVm: AttachmentsViewModel = koinViewModel { parametersOf(ui.task.id) }
                    val attachments by attachmentsVm.attachments.collectAsStateWithLifecycle()
                    LaunchedEffect(attachmentsVm) {
                        attachmentsVm.events.collect { event ->
                            when (event) {
                                is AttachmentsUiEvent.UndoDelete -> {
                                    notifications.send(
                                        Notification.Undo(
                                            title = "Attachment deleted",
                                            actionLabel = "Undo",
                                            onAction = {
                                                attachmentsVm.onIntent(
                                                    AttachmentsIntent.RestoreAttachment(event.attachmentId),
                                                )
                                            },
                                        ),
                                    )
                                }

                                else -> {}
                            }
                        }
                    }

                    // The attach-file entry point. Declared here rather than inside the
                    // attachments card so the launcher survives recomposition with the
                    // same identity, and so the card stays a presentational component.
                    val pickAttachment =
                        rememberAppFilePicker(FilePickPurpose.Attachment) { picked ->
                            if (picked != null) {
                                attachmentsVm.onIntent(
                                    AttachmentsIntent.SaveFile(
                                        sourcePath = picked.path,
                                        mimeType = picked.mimeType,
                                        taskId = ui.task.id,
                                    ),
                                )
                            }
                        }

                    // The properties the user has added through the `+ Ещё` sheet,
                    // and the sections that are open.
                    //
                    // Both are the screen's own state and not the task's: a section
                    // that is open is a way of looking at the task, not a fact about
                    // it, and nothing is written until the user writes something into
                    // it.
                    //
                    // Saved, not merely remembered: a rotation rebuilds the
                    // composition from nothing, and a screen that forgets what the
                    // user just asked for takes the section away again — the one
                    // thing the `+ Ещё` sheet promised.
                    var revealedProperties by rememberSavedOptionalProperties(ui.task.id)
                    var expandedProperties by rememberSavedOptionalProperties(ui.task.id)

                    val toggleSection: (TaskOptionalProperty) -> Unit = { property ->
                        expandedProperties =
                            if (property in expandedProperties) {
                                expandedProperties - property
                            } else {
                                expandedProperties + property
                            }
                    }

                    // The relations, with the projects they point at. Computed here
                    // and not inside the section slot: whether the related-tasks
                    // section is on the screen is a question about the task, and the
                    // slot that draws the section cannot answer it.
                    val projectsRepo: ProjectsRepository = koinInject()
                    val projects by
                        projectsRepo
                            .observeAllIncludingClosed()
                            .collectAsStateWithLifecycle(initialValue = emptyList())
                    val internalLinkRepo: InternalLinkRepository = koinInject()
                    val relatedProjects =
                        remember(projects) { projects.associate { it.id to it.name } }
                    val relationItems =
                        remember(ui.blockedBy, ui.followsUp, ui.relatedTasks, relatedProjects) {
                            val byId = ui.relatedTasks.associateBy { it.id }

                            fun itemFor(
                                id: TaskId,
                                verb: DependencyVerb,
                            ): RelatedTaskItemUi {
                                val task = byId[id]
                                return if (task != null) {
                                    RelatedTaskItemUi(
                                        id = id,
                                        title = task.title,
                                        verb = verb,
                                        projectName = task.projectId?.let { relatedProjects[it] },
                                        canOpen = true,
                                    )
                                } else {
                                    RelatedTaskItemUi(
                                        id = id,
                                        title = "Unavailable task",
                                        verb = verb,
                                        projectName = null,
                                        canOpen = false,
                                    )
                                }
                            }
                            buildList {
                                ui.blockedBy.forEach { add(itemFor(it, DependencyVerb.BLOCKS)) }
                                ui.followsUp.forEach { add(itemFor(it, DependencyVerb.FOLLOWS_UP)) }
                            }.sortedBy { it.title.lowercase() }.toImmutableList()
                        }
                    val currentRelations =
                        remember(ui.blockedBy, ui.followsUp) {
                            buildMap {
                                ui.blockedBy.forEach { put(it, DependencyVerb.BLOCKS) }
                                ui.followsUp.forEach { put(it, DependencyVerb.FOLLOWS_UP) }
                            }
                        }

                    // Which of the optional properties the task has something to
                    // show, and which of them are therefore on the screen.
                    //
                    // One owner for the rule: a section with nothing in it is not
                    // drawn, and the `+ Ещё` sheet offers exactly the ones that are
                    // not drawn. Two owners would let the sheet offer a section
                    // that is on the screen, or hide one that is.
                    val propertiesWithContent =
                        buildSet {
                            if (attachments.isNotEmpty()) add(TaskOptionalProperty.Attachments)
                            if (ui.logbookEntries.isNotEmpty()) add(TaskOptionalProperty.Logbook)
                            if (relationItems.isNotEmpty()) add(TaskOptionalProperty.RelatedTasks)
                            if (ui.timeSlotState.hasTrackedTime) add(TaskOptionalProperty.TimeTracking)
                            if (ui.task.workflowState != TaskWorkflowState.Open) {
                                add(TaskOptionalProperty.WorkflowState)
                            }
                        }
                    val hiddenProperties =
                        hiddenOptionalProperties(
                            hasContent = propertiesWithContent,
                            revealed = revealedProperties,
                        )
                    val visibleProperties =
                        TaskOptionalProperty.entries.toSet() - hiddenProperties.toSet()

                    TaskEditorContent(
                        model =
                            TaskEditorModel(
                                taskId = ui.task.id,
                                priority = ui.task.priority,
                                dueDate = ui.task.dueDate,
                                dueTime = ui.task.dueTime,
                                startDate = ui.task.startDate,
                                startTime = ui.task.startTime,
                                project = ui.task.projectId,
                                projectName = ui.project?.name,
                                projectColor = ui.project?.color,
                                tags = remember(ui.tags) { ui.tags.map { it.id }.toImmutableList() },
                                recurrence = ui.task.recurrence,
                                isPinned = ui.task.isPinned,
                                estimateMinutes = ui.task.estimateMinutes,
                                blockedBy = ui.blockedBy,
                                followsUp = ui.followsUp,
                                workflowState = ui.task.workflowState,
                                relatedTasks = ui.relatedTasks,
                                // The attachments sheet reads the model's list, and the
                                // sheet is where an attachment is deleted. The detail
                                // kept its attachments out of the model — the section
                                // below the fields had them — so the sheet said "no
                                // attachments yet" on a task that had them, and there
                                // was nothing to delete from the one place that
                                // deletes.
                                attachments = remember(attachments) { attachments.toImmutableList() },
                                // The three planning facts that used to have no
                                // row on this screen: the deferred bucket, the
                                // deadline and the reminder.
                                //
                                // The deadline is the task's `endDate`, and the
                                // reminder's offset is read back from the stored
                                // reminder — the offset is not stored on the
                                // task, so there is no other place to read it
                                // from.
                                someday = ui.task.someday,
                                deadline = ui.task.endDate,
                                // What the app knows about the reminder. A
                                // reminder whose offset this build does not
                                // know is still a reminder: it is shown as
                                // one, and it is not rewritten into the
                                // nearest offset the app happens to offer.
                                reminderState =
                                    remember(ui.reminders) {
                                        ReminderOffsetState.of(
                                            ui.reminders.firstOrNull()?.offsetMinutes,
                                        )
                                    },
                                notificationsEnabled = notificationPermission.hasPermissions,
                                // The properties that are not on the screen. The
                                // `+ Ещё` sheet offers exactly these, and the row
                                // that opens it is drawn only when there is
                                // something to offer.
                                moreParameters = remember(hiddenProperties) { hiddenProperties.toImmutableList() },
                            ),
                        titleSource = ui.titleSource,
                        // Nothing under the field until the title has been edited — a
                        // task that arrived with a valid title is not an edit in progress,
                        // and opening it must not paint a red message. A task that arrived
                        // with a blank title keeps the message: the title is still invalid,
                        // and hiding it would hide why the autosave refuses the write.
                        titleError =
                            TaskTitleValidation
                                .error(ui.titleDraft.value)
                                .takeIf { ui.task.title.isBlank() || ui.titleDraft.value != ui.task.title },
                        descriptionSource = ui.descriptionSource,
                        savedVisible = savedPill.visible,
                        onTitleChange = { coordinator.onIntent(TaskDetailIntent.Domain.TitleChanged(it)) },
                        onDescriptionChange = {
                            coordinator.onIntent(TaskDetailIntent.Domain.DescriptionChanged(it))
                        },
                        // The preview of the address in the title.
                        //
                        // The refresh is keyed by the address, not fired unconditionally:
                        // `LaunchedEffect` re-runs when the key changes, and the cache
                        // answers a fresh entry without a request — so opening the task
                        // once costs one fetch, and editing the title costs one per
                        // *different* address. Nothing is fetched on recomposition.
                        heroExtra = {
                            val preview =
                                when (val ex = extras) {
                                    is TaskDetailExtras.Unresolved -> LinkPreviewState.None
                                    is TaskDetailExtras.Ready -> ex.linkPreview
                                }
                            val url = remember(ui.titleDraft.value) { PreviewUrls.primaryIn(ui.titleDraft.value) }
                            LaunchedEffect(url) {
                                if (url != null) {
                                    coordinator.onIntent(TaskDetailIntent.Domain.RefreshLinkPreview)
                                }
                            }
                            TaskLinkPreview(
                                state = preview,
                                onHide = { coordinator.onIntent(TaskDetailIntent.Domain.HideLinkPreview) },
                            )
                        },
                        callbacks =
                            TaskEditorCallbacks(
                                onBack = {
                                    // The flush rides along with the pop.
                                    navigator.back()
                                },
                                onCheckToggle = { coordinator.onIntent(TaskDetailIntent.Domain.ToggleComplete) },
                                searchInternalLinks = { query ->
                                    val notes =
                                        internalLinkRepo
                                            .searchNotes(query, SearchMode.Word)
                                            .map { LinkResult(it.id.value, it.title, LinkKind.Note) }
                                    val tasks =
                                        internalLinkRepo
                                            .searchTasks(query, SearchMode.Word)
                                            .map { LinkResult(it.id.value, it.title, LinkKind.Task) }
                                    notes + tasks
                                },
                                // The state row is drawn only when the task has a
                                // state or the user has asked for the row: an unset
                                // state is not a fact about the work, and a row that
                                // says "Open" about work nobody claimed is a
                                // leftover.
                                workflowState =
                                    if (TaskOptionalProperty.WorkflowState in visibleProperties) {
                                        RowCallbacks(
                                            onChange = {
                                                coordinator.onIntent(
                                                    TaskDetailIntent.Domain.SetWorkflowState(it),
                                                )
                                            },
                                            onClick = { sheets.show(TaskEditorSheet.WorkflowState) },
                                        )
                                    } else {
                                        null
                                    },
                                priority =
                                    RowCallbacks(
                                        onChange = {
                                            coordinator.onIntent(
                                                TaskDetailIntent.Domain.SetPriority(it),
                                            )
                                        },
                                        onClick = { sheets.show(TaskEditorSheet.Priority) },
                                        onClear = {
                                            coordinator.onIntent(
                                                TaskDetailIntent.Domain.SetPriority(TaskPriority.None),
                                            )
                                        },
                                    ),
                                dueDate =
                                    DateRowCallbacks(
                                        // The date and its time are facts of
                                        // the schedule, so they are written
                                        // through it: one write, one copy of
                                        // the task, one place where the rules
                                        // between the facts are applied.
                                        onChangeDate = { date ->
                                            coordinator.onIntent(
                                                TaskDetailIntent.Domain.SetSchedule(
                                                    dueDate = ScheduleChange.Value(date),
                                                ),
                                            )
                                        },
                                        onChangeTime = { time ->
                                            coordinator.onIntent(
                                                TaskDetailIntent.Domain.SetSchedule(
                                                    dueTime = ScheduleChange.Value(time),
                                                ),
                                            )
                                        },
                                        onClick = { sheets.show(TaskEditorSheet.Date) },
                                        onClear = {
                                            coordinator.onIntent(
                                                TaskDetailIntent.Domain.SetSchedule(
                                                    dueDate = ScheduleChange.Value(null),
                                                ),
                                            )
                                        },
                                    ),
                                // The start date is a field Create has always offered and
                                // the detail always hid: the task can carry it, the row
                                // writes it through the intents that already exist, and
                                // the two surfaces are one editor — so a row on one and
                                // not the other is a difference with no reason behind it.
                                startDate =
                                    DateRowCallbacks(
                                        onChangeDate = {
                                            coordinator.onIntent(TaskDetailIntent.Domain.SetStartDate(it))
                                        },
                                        onChangeTime = {
                                            coordinator.onIntent(TaskDetailIntent.Domain.SetStartTime(it))
                                        },
                                        onClick = { sheets.show(TaskEditorSheet.StartDate) },
                                        onClear = {
                                            coordinator.onIntent(TaskDetailIntent.Domain.SetStartDate(null))
                                        },
                                    ),
                                // The reminder.
                                //
                                // The sheet supplies the offset and the
                                // existing intents do the write — the
                                // reminders slot owns the scheduler and the
                                // capability gate. The row itself only opens
                                // the sheet.
                                reminder =
                                    ReminderRowCallbacks(
                                        onSet = { offset ->
                                            coordinator.onIntent(
                                                TaskDetailIntent.Domain.SetReminder(offset),
                                            )
                                        },
                                        onClear = {
                                            coordinator.onIntent(TaskDetailIntent.Domain.DeleteReminder)
                                        },
                                        onClick = { sheets.show(TaskEditorSheet.Reminder) },
                                    ),
                                // The deadline — the bound by which the work
                                // has to be done. Independent of the due date:
                                // clearing one leaves the other alone.
                                deadline =
                                    DeadlineRowCallbacks(
                                        onClick = { sheets.show(TaskEditorSheet.Deadline) },
                                        onClear = {
                                            coordinator.onIntent(
                                                TaskDetailIntent.Domain.SetSchedule(
                                                    deadline = ScheduleChange.Value(null),
                                                ),
                                            )
                                        },
                                    ),
                                // The schedule — the due date and its time,
                                // the deadline and the `someday` bucket.
                                //
                                // One bundle, because they are one decision
                                // and one write: the sheet that edits them
                                // reports what changed, and the slot applies
                                // it to a single copy of the task.
                                schedule =
                                    ScheduleCallbacks(
                                        onChange = { coordinator.onIntent(it) },
                                    ),
                                // The two ways out of a refused notification
                                // permission. A refusal with no way out is a
                                // dead end, so both are offered where the
                                // platform has them.
                                onRequestNotificationPermission =
                                    if (notificationPermission.hasPermissions) {
                                        null
                                    } else {
                                        { notificationPermission.requestPermissions() }
                                    },
                                onOpenNotificationSettings =
                                    if (canOpenNotificationSettings) {
                                        { notificationSettings.open() }
                                    } else {
                                        null
                                    },
                                project =
                                    RowCallbacks(
                                        onChange = { coordinator.onIntent(TaskDetailIntent.Domain.SetProject(it)) },
                                        onClick = { sheets.show(TaskEditorSheet.Project) },
                                        onClear = {
                                            coordinator.onIntent(
                                                TaskDetailIntent.Domain.SetProject(null),
                                            )
                                        },
                                    ),
                                tags =
                                    RowCallbacks(
                                        onChange = { coordinator.onIntent(TaskDetailIntent.Domain.SetTags(it)) },
                                        onClick = { sheets.show(TaskEditorSheet.Tags) },
                                        onClear = {
                                            coordinator.onIntent(
                                                TaskDetailIntent.Domain.SetTags(emptyList()),
                                            )
                                        },
                                    ),
                                recurrence =
                                    RowCallbacks(
                                        onChange = {
                                            coordinator.onIntent(
                                                TaskDetailIntent.Domain.SetRecurrence(it),
                                            )
                                        },
                                        onClick = { sheets.show(TaskEditorSheet.Recurrence) },
                                        onClear = {
                                            coordinator.onIntent(
                                                TaskDetailIntent.Domain.SetRecurrence(null),
                                            )
                                        },
                                    ),
                                pin =
                                    ToggleCallbacks(
                                        onToggle = { coordinator.onIntent(TaskDetailIntent.Domain.TogglePinned) },
                                    ),
                                estimate =
                                    RowCallbacks(
                                        onChange = {
                                            coordinator.onIntent(
                                                TaskDetailIntent.Domain.SetEstimate(it),
                                            )
                                        },
                                        onClick = { sheets.show(TaskEditorSheet.Estimate) },
                                        onClear = {
                                            coordinator.onIntent(
                                                TaskDetailIntent.Domain.SetEstimate(null),
                                            )
                                        },
                                    ),
                                dependencies =
                                    RowCallbacks(
                                        onChange = {
                                            coordinator.onIntent(
                                                TaskDetailIntent.Domain.SetDependencyRelations(it),
                                            )
                                        },
                                    ),
                                checklist = null,
                                // The bundle that gives the attachments sheet its
                                // behaviour: without it the sheet opens with no way to
                                // add a link or a file. A URL attachment — the kind a
                                // person types — had no way in at all.
                                attachments =
                                    AttachmentsCallbacks(
                                        onOpen = { sheets.show(TaskEditorSheet.Attachments) },
                                        onAddUrl = { url, title ->
                                            attachmentsVm.onIntent(
                                                AttachmentsIntent.AddUrl(ui.task.id, url, title),
                                            )
                                        },
                                        onAttachFile = { pickAttachment() },
                                        onDelete = {
                                            attachmentsVm.onIntent(AttachmentsIntent.Delete(it))
                                        },
                                    ),
                                onTimeEntryAdd = null,
                                onTimeEntrySave = null,
                                // The `+ Ещё` sheet.
                                //
                                // Picking a property puts it on the screen and opens
                                // it. The sheet answers "what may I add to this
                                // task", not "what is this task missing" — it
                                // opens nothing by itself, because a sheet that
                                // appears on top of the one the user just chose
                                // is a sheet the user cannot tell apart from the
                                // first.
                                onMoreParameterSelected = { property ->
                                    revealedProperties = revealedProperties + property
                                    if (property != TaskOptionalProperty.WorkflowState) {
                                        // The state is a row, not a section: it has
                                        // nothing to open.
                                        expandedProperties = expandedProperties + property
                                    }
                                },
                                // The offers the screen makes to the person: the first-run
                                // banner and the pending AI proposals. They have a slot of
                                // their own, so their place on the screen is the editor's
                                // decision and not a side effect of which child sections the
                                // slot below happens to carry — the editor draws them
                                // directly under the title and the description, above the
                                // attribute rows, for every task.
                                //
                                // Null when there is no offer. The editor draws the slot's
                                // group gap whenever the lambda is not null, so an empty
                                // slot is a gap between the description and the first
                                // attribute row on every task with nothing to offer.
                                bannerSections =
                                    if (firstRun is FirstRun.Offer || proposals.isNotEmpty()) {
                                        {
                                            Column(
                                                modifier = Modifier.fillMaxWidth(),
                                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                if (firstRun is FirstRun.Offer) {
                                                    FirstRunSection(
                                                        // Only Ask AI has a handler to give it. The
                                                        // other two chips are not rendered — see
                                                        // FirstRunSection's KDoc.
                                                        onAskAi = { showAiSheet = true },
                                                    )
                                                }
                                                if (proposals.isNotEmpty()) {
                                                    TaskDetailProposalSection(
                                                        proposals = proposals,
                                                        failures = proposalFailures,
                                                        onConfirm = { itemId ->
                                                            coordinator.onIntent(
                                                                TaskDetailIntent.Domain.ConfirmProposalItem(itemId),
                                                            )
                                                        },
                                                        onReject = { itemId, reason ->
                                                            coordinator.onIntent(
                                                                TaskDetailIntent.Domain.RejectProposalItem(
                                                                    itemId,
                                                                    reason,
                                                                ),
                                                            )
                                                        },
                                                        onConfirmAll = { proposalId ->
                                                            coordinator.onIntent(
                                                                TaskDetailIntent.Domain.ConfirmAllProposalItems(
                                                                    proposalId,
                                                                ),
                                                            )
                                                        },
                                                        onDismiss = { proposalId ->
                                                            coordinator.onIntent(
                                                                TaskDetailIntent.Domain.DismissProposal(proposalId),
                                                            )
                                                        },
                                                        onEdit = { itemId, text ->
                                                            coordinator.onIntent(
                                                                TaskDetailIntent.Domain.EditProposalItem(itemId, text),
                                                            )
                                                        },
                                                    )
                                                }
                                            }
                                        }
                                    } else {
                                        null
                                    },
                                // The child sections: the task's own content, drawn after
                                // the attribute rows so the due date, the priority and the
                                // project stay on the first screen. Where they sit is the
                                // editor's business, and the offers above do not travel
                                // with them.
                                extraSections = {
                                    Column(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        if (TaskOptionalProperty.RelatedTasks in visibleProperties) {
                                            RelatedTasksSection(
                                                items = relationItems,
                                                onAdd = { sheets.show(TaskEditorSheet.Dependencies) },
                                                onRemove = { id ->
                                                    coordinator.onIntent(
                                                        TaskDetailIntent.Domain.SetDependencyRelations(
                                                            currentRelations - id,
                                                        ),
                                                    )
                                                },
                                                onOpen = { navigator.openDetail(it) },
                                                expanded =
                                                    TaskOptionalProperty.RelatedTasks in
                                                        expandedProperties,
                                                onToggleExpanded = {
                                                    toggleSection(TaskOptionalProperty.RelatedTasks)
                                                },
                                            )
                                        }
                                        TaskDetailTagsSection(
                                            tags = ui.tags,
                                            onDeleteTag = {
                                                coordinator.onIntent(
                                                    TaskDetailIntent.Domain.RemoveTag(it),
                                                )
                                            },
                                        )
                                        val recurrence = ui.task.recurrence
                                        if (recurrence != null) {
                                            TaskDetailRecurrenceSection(
                                                recurrence = recurrence,
                                                // The rule hangs on the task's
                                                // due date when its base says
                                                // so, and then the sentence
                                                // says when the series starts.
                                                dueDate = ui.task.dueDate,
                                            )
                                        }
                                        TaskDetailChecklistSection(
                                            checklist = ui.checklist,
                                            onToggle = {
                                                coordinator.onIntent(
                                                    TaskDetailIntent.Domain.ToggleChecklistItem(it),
                                                )
                                            },
                                            onDelete = {
                                                coordinator.onIntent(
                                                    TaskDetailIntent.Domain.DeleteChecklistItem(it),
                                                )
                                            },
                                            // The add-row lives in the section itself, so
                                            // a checklist item is created from the task
                                            // screen without a sheet opening.
                                            onAddItem = {
                                                coordinator.onIntent(
                                                    TaskDetailIntent.Domain.AddChecklistItem(it),
                                                )
                                            },
                                            expanded =
                                                TaskOptionalProperty.Checklist in
                                                    expandedProperties,
                                            onToggleExpanded = {
                                                toggleSection(TaskOptionalProperty.Checklist)
                                            },
                                            onMove = { id, direction ->
                                                coordinator.onIntent(
                                                    TaskDetailIntent.Domain.MoveChecklistItem(id, direction),
                                                )
                                            },
                                        )
                                        SubtasksSection(
                                            subtasks = ui.subtasks,
                                            onToggle = {
                                                coordinator.onIntent(
                                                    TaskDetailIntent.Domain.ToggleSubtask(it),
                                                )
                                            },
                                            onDelete = {
                                                coordinator.onIntent(
                                                    TaskDetailIntent.Domain.DeleteSubtask(it),
                                                )
                                            },
                                            onOpen = { navigator.openDetail(it.id) },
                                            onAddSubtask = {
                                                coordinator.onIntent(
                                                    TaskDetailIntent.Domain.AddSubtask(it),
                                                )
                                            },
                                            onMove = { task, direction ->
                                                coordinator.onIntent(
                                                    TaskDetailIntent.Domain.MoveSubtask(task.id, direction),
                                                )
                                            },
                                            expanded =
                                                TaskOptionalProperty.Subtasks in expandedProperties,
                                            onToggleExpanded = {
                                                toggleSection(TaskOptionalProperty.Subtasks)
                                            },
                                        )
                                        // Drawn only when the task has attachments or
                                        // the user has asked for the section. The add-row
                                        // is inside it, so the section is where the
                                        // first file is attached from.
                                        if (TaskOptionalProperty.Attachments in visibleProperties) {
                                            TaskDetailAttachmentsSection(
                                                attachments =
                                                    remember(attachments) {
                                                        attachments.toImmutableList()
                                                    },
                                                onOpenAttachments = {
                                                    sheets.show(TaskEditorSheet.Attachments)
                                                },
                                                onDelete = {
                                                    attachmentsVm.onIntent(
                                                        AttachmentsIntent.Delete(it),
                                                    )
                                                },
                                                onOpen = { id -> navigator.openAttachment(id) },
                                                expanded =
                                                    TaskOptionalProperty.Attachments in
                                                        expandedProperties,
                                                onToggleExpanded = {
                                                    toggleSection(TaskOptionalProperty.Attachments)
                                                },
                                            )
                                        }
                                        if (ui.linkedNotes.isNotEmpty() || ui.linkedTasks.isNotEmpty()) {
                                            LinkedBacklinksCard(
                                                linkedNotes = ui.linkedNotes,
                                                linkedTasks = ui.linkedTasks,
                                                onOpenNote = { navigator.openNote(it) },
                                                onOpenTask = { navigator.openDetail(it) },
                                            )
                                        }
                                        // The series card. Rendered only for a task that
                                        // belongs to one: a task that stands alone has
                                        // nothing to say about other occurrences.
                                        TaskSeriesCard(
                                            members = ui.seriesMembers,
                                            onOpenMember = { navigator.openDetail(it) },
                                            onApplyToAll = {
                                                coordinator.onIntent(
                                                    TaskDetailIntent.Domain.ApplyToAllOccurrences,
                                                )
                                            },
                                            onDetach = {
                                                coordinator.onIntent(TaskDetailIntent.Domain.DetachFromSeries)
                                            },
                                            onDeleteSeries = {
                                                coordinator.onIntent(TaskDetailIntent.Domain.DeleteSeries)
                                            },
                                        )
                                        if (TaskOptionalProperty.TimeTracking in visibleProperties) {
                                            TimeTrackingSection(
                                                state = ui.timeSlotState,
                                                onStart = {
                                                    coordinator.onIntent(TaskDetailIntent.Domain.Start)
                                                },
                                                onStop = {
                                                    coordinator.onIntent(TaskDetailIntent.Domain.Stop)
                                                },
                                                onAddManual = { showTimeEntrySheet = true },
                                                expanded =
                                                    TaskOptionalProperty.TimeTracking in
                                                        expandedProperties,
                                                onToggleExpanded = {
                                                    toggleSection(TaskOptionalProperty.TimeTracking)
                                                },
                                            )
                                        }
                                        if (TaskOptionalProperty.Logbook in visibleProperties) {
                                            LogbookSection(
                                                entries = ui.logbookEntries,
                                                onOpenNote = { navigator.openNote(it) },
                                                onAddNote = { taskId ->
                                                    navigator.openCreateNote(taskId)
                                                },
                                                currentTaskId = ui.task.id,
                                                now = now,
                                                expanded =
                                                    TaskOptionalProperty.Logbook in expandedProperties,
                                                onToggleExpanded = {
                                                    toggleSection(TaskOptionalProperty.Logbook)
                                                },
                                            )
                                        }
                                    }
                                },
                                bottomBar = null,
                                menuItems =
                                    buildDetailMenuItems(isTrashed = ui.task.isTrashed) { intent ->
                                        coordinator.onIntent(intent)
                                    },
                                onAiClick = { showAiSheet = true },
                            ),
                        isCompleted = ui.task.isCompleted,
                        // A finished task says when it finished, in words. The date
                        // comes from the task's own `completedAt` — there is no other
                        // copy of it, and the screen does not invent one.
                        completedLabel =
                            ui.task.completedAt?.let {
                                stringResource(
                                    Res.string.completed_on,
                                    localizedShortDateWithYear(it.toLocalDateTime(timeZone).date),
                                )
                            },
                        barTitle = ui.task.title.ifBlank { null },
                        now = now,
                        // The state the rows open their sheets through. The editor renders
                        // the sheets from the same state, so the row that opens one and the
                        // host that shows it are looking at one thing.
                        sheets = sheets,
                        // The detail lists its attachments under the fields, the way
                        // it lists its checklist items — so no card here. The sheet
                        // is opened from that list instead, and the callbacks the
                        // sheet needs travel with the bundle, not with the card.
                        showAttachmentsRow = false,
                        snackbarHost = { TaggedSnackbarHost(snackbarHostState) },
                    )

                    if (showAiSheet) {
                        TaskAiBottomSheet(
                            task = ui.task,
                            onAction = { action ->
                                coordinator.onIntent(TaskDetailIntent.Domain.RunAiAction(action))
                                showAiSheet = false
                            },
                            onDismiss = { showAiSheet = false },
                        )
                    }

                    if (showTimeEntrySheet) {
                        TimeEntryEditorSheet(
                            taskStartedAtMs = ui.task.createdAt.toEpochMilliseconds(),
                            now = now,
                            onSave = { startedAtMs, endedAtMs, kind, note ->
                                coordinator.onIntent(
                                    TaskDetailIntent.Domain.CreateManual(
                                        startedAtMs = startedAtMs,
                                        endedAtMs = endedAtMs,
                                        kind = kind,
                                        note = note,
                                    ),
                                )
                                showTimeEntrySheet = false
                            },
                            onDismiss = { showTimeEntrySheet = false },
                        )
                    }

                    // A task with an unfinished prerequisite is not closed on the
                    // first request. The dialog is drawn from the state, so it
                    // survives a rotation instead of disappearing under the user's
                    // finger.
                    val pendingBlockedClose = s.pendingBlockedClose
                    if (pendingBlockedClose != null) {
                        BlockedCompletionDialog(
                            taskTitle = pendingBlockedClose.taskTitle,
                            blockerTitles = pendingBlockedClose.blockerTitles,
                            onConfirm = {
                                coordinator.onIntent(
                                    TaskDetailIntent.Domain.ConfirmBlockedClose(pendingBlockedClose.taskId),
                                )
                            },
                            onDismiss = { coordinator.onIntent(TaskDetailIntent.Domain.DismissBlockedClose) },
                        )
                    }
                }
            }
        }
    }
}

// ─── Menu items ─────────────────────────────────────────────────────────────

@Composable
private fun buildDetailMenuItems(
    isTrashed: Boolean,
    onIntent: (TaskDetailIntent.Domain) -> Unit,
): ImmutableList<TaskEditorMenuItem> =
    if (isTrashed) {
        persistentListOf(
            TaskEditorMenuItem(
                label = stringResource(Res.string.menu_restore),
                onClick = { onIntent(TaskDetailIntent.Domain.Unarchive) },
                testTag = TestTags.EditorOverflow.RESTORE,
            ),
        )
    } else {
        persistentListOf(
            TaskEditorMenuItem(
                label = stringResource(Res.string.menu_archive),
                onClick = { onIntent(TaskDetailIntent.Domain.Archive) },
                testTag = TestTags.EditorOverflow.ARCHIVE,
            ),
            TaskEditorMenuItem(
                label = stringResource(Res.string.menu_delete),
                onClick = { onIntent(TaskDetailIntent.Domain.Delete) },
                testTag = TestTags.EditorOverflow.DELETE,
            ),
        )
    }

// ─── Loading / Error ─────────────────────────────────────────────────────────

@Composable
private fun LoadingState() {
    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator()
    }
}

@Composable
private fun ErrorState(
    message: String,
    onRetry: () -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = message,
            color = MaterialTheme.colorScheme.error,
        )
        Spacer(modifier = Modifier.height(8.dp))
        TextButton(onClick = onRetry) {
            Text("Retry")
        }
    }
}
