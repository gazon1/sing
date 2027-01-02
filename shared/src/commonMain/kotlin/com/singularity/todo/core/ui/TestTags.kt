package com.singularity.todo.core.ui

import com.singularity.todo.core.reminders.ReminderOffset
import kotlinx.datetime.DayOfWeek

// The one flat namespace for every automation tag is the point of this object: a
// tag must be findable from a Compose call site, a unit test, and a Maestro flow
// without any of them learning a sub-object path. Splitting it to satisfy the
// function-count rule would break every existing call site and flow for no gain.

/**
 * Test tag constants for UI test identification.
 *
 * Usage in Composable:
 *   Text("Hello", modifier = Modifier.testTag(TestTags.AUTH_EMAIL_INPUT))
 *
 * Usage in test:
 *   composeRule.onNodeWithTag(TestTags.AUTH_EMAIL_INPUT).performTextInput("user@example.com")
 *
 * Dynamic tags (containing `${}`) are provided as functions, not constants,
 * and every one of them routes its input through [slug] so that a user-entered
 * title ("Buy milk", "Café run", "Profile & sync") can never produce a tag that
 * a UI-automation selector cannot address.
 *
 * ## Adding a tag: regenerate the catalog
 *
 * `TestTagsCatalogJvmTest` fails when `Maestro/TAGS.md` disagrees with this
 * object, so a new constant is not usable until the catalog is rewritten:
 *
 * ```
 * ./gradlew :shared:jvmTest -PupdateGoldens=true --tests "*TestTagsCatalogJvmTest*"
 * ```
 *
 * then re-run without `-PupdateGoldens` — that second run must pass on a clean
 * checkout, which is what proves the file was actually written rather than the
 * test being skipped. Budget a couple of minutes; the cost is easy to forget and
 * the failure message points at the generated section rather than at the step
 * that fixes it.
 *
 * ### The check
 *
 * ```
 * ./gw :shared:jvmTest --tests "*TestTagsCatalogJvmTest*"
 * ```
 *
 * The JVM test is the check: it parses this object and the generated section of
 * `Maestro/TAGS.md` and says whether they still agree. The script that made
 * the same comparison without a JVM is gone (#3350) — the golden test owns the
 * catalogue now, and it owns it in the lane that runs the tests.
 *
 * The object is one object on purpose: a tag is a name the whole app agrees
 * on — the UI, the tests and the Maestro flows. Splitting it would change
 * every call site and rewrite the flows to match, so the size is accepted
 * rather than paid for.
 */
@Suppress("TooManyFunctions", "LargeClass")
object TestTags {
    // ─── Global ──────────────────────────────────────────────────────────────

    /**
     * The spinner a screen shows while it has nothing to display yet.
     *
     * Untagged until a real bug needed it: `AuthGuard` renders [LoadingIndicator]
     * for the whole of session restore, and with no tag on it a launch stuck on
     * that branch could not be asserted on — a UI test could only check that
     * something eventually appeared, never that the spinner had gone. A test that
     * cannot name the failure cannot catch its return.
     */
    const val LOADING_INDICATOR = "loading_indicator"

    // ─── Auth ────────────────────────────────────────────────────────────────
    const val AUTH_EMAIL_INPUT = "auth_email_input"
    const val AUTH_PASSWORD_INPUT = "auth_password_input"
    const val AUTH_SIGN_IN_BUTTON = "auth_sign_in_button"
    const val AUTH_SIGN_OUT_BUTTON = "auth_sign_out_button"

    /** The signed-in account's e-mail on the account settings screen. */
    const val AUTH_ACCOUNT_EMAIL = "auth_account_email"
    const val AUTH_TOGGLE_MODE_BUTTON = "auth_toggle_mode_button"
    const val AUTH_CONTINUE_OFFLINE_BUTTON = "auth_continue_offline_button"
    const val AUTH_ERROR_TEXT = "auth_error_text"
    const val AUTH_LOADING = "auth_loading"
    const val AUTH_CONFIRMATION_HEADLINE = "auth_confirmation_headline"
    const val AUTH_CONFIRMATION_EMAIL = "auth_confirmation_email"
    const val AUTH_RESEND_BUTTON = "auth_resend_button"
    const val AUTH_BACK_BUTTON = "auth_back_button"
    const val AUTH_SERVER_URL_INPUT = "auth_server_url_input"
    const val AUTH_SERVER_KEY_INPUT = "auth_server_key_input"
    const val AUTH_SERVER_INGRESS_URL_INPUT = "auth_server_ingress_url_input"
    const val AUTH_SAVE_SERVER_BUTTON = "auth_save_server_button"

    // ─── Attach Account (local session → signed-in) ─────────────────────────
    const val AUTH_ATTACH_ACCOUNT_BUTTON = "auth_attach_account_button"
    const val AUTH_ATTACH_EMAIL_INPUT = "auth_attach_email_input"
    const val AUTH_ATTACH_PASSWORD_INPUT = "auth_attach_password_input"
    const val AUTH_ATTACH_SUBMIT_BUTTON = "auth_attach_submit_button"
    const val AUTH_ATTACH_BACK_BUTTON = "auth_attach_back_button"

    /** "Move to account" — claims the offline rows rather than erasing them. */
    const val AUTH_ATTACH_KEEP_BUTTON = "auth_attach_keep_button"

    /** "Delete" — erases the offline rows, leaving the account empty. */
    const val AUTH_ATTACH_DISCARD_BUTTON = "auth_attach_discard_button"

    /** The sentence explaining what the currently selected disposition will do. */
    const val AUTH_ATTACH_DISPOSITION_HINT = "auth_attach_disposition_hint"

    // ─── Magic Link Confirm ────────────────────────────────────────────────
    const val AUTH_MAGIC_RESEND_BUTTON = "auth_magic_resend_button"

    // ─── Navigation ──────────────────────────────────────────────────────────
    const val NAV_MENU_BUTTON = "nav_menu_button"

    /**
     * The back arrow of the desktop shell's own top bar.
     *
     * It is not [TOP_BAR_BACK_BUTTON]: that one belongs to the shared
     * `BackTopAppBar` a screen draws inside itself, and a screen can be open
     * underneath the shell's arrow — two arrows, two meanings, two ids.
     */
    const val SHELL_BACK_BUTTON = "shell_back_button"

    /**
     * Global search action in the shell app bar (Android + Desktop).
     */
    const val SHELL_SEARCH_BUTTON = "shell_search_button"

    /**
     * The title the shell bar shows.
     *
     * The shell's own destination name when no screen owns the bar, and the
     * screen's own title when one does — a screen that publishes its title puts
     * the tag on the text it published, because the shell draws that text
     * inside its own bar.
     *
     * Only the screens that publish a title this way carry the tag. The
     * calendar publishes its month under [CALENDAR_MONTH_TITLE] and the
     * settings screen publishes an untagged title, so on those two screens the
     * tag is absent: a flow that wants the bar's title there has to match the
     * text.
     *
     * A tag rather than the text itself: the project's name is on the detail
     * screen twice (in the bar and in the hero), and a flow that asserted on
     * the words alone could not say which one it saw.
     */
    const val SHELL_BAR_TITLE = "shell_bar_title"

    /**
     * The desktop shell's drawer sheet.
     *
     * The sheet is the thing that slides in, so it is the thing to ask about
     * when a flow needs to know whether the drawer is open — not one of its
     * entries, which scroll out of view.
     */
    const val DESKTOP_DRAWER = "desktop_drawer"

    /**
     * Back arrow of the shared `BackTopAppBar`. Maestro cannot select on
     * contentDescription, and several screens route back through this component
     * with their own dirty-state confirmation, so the arrow needs a stable id.
     */
    const val TOP_BAR_BACK_BUTTON = "top_bar_back_button"
    const val MENU_SHEET = "menu_sheet"

    /** Dynamic tag of the form `settings_tab_<slug>`. */
    fun settingsTab(name: String) = "settings_tab_${slug(name)}"

    /** Dynamic tag of the form `settings_group_<slug>` — a settings section heading. */
    fun settingsGroup(name: String) = "settings_group_${slug(name)}"

    /** Dynamic tag of the form `nav_tab_<slug>`. */
    fun navTab(title: String) = "nav_tab_${slug(title)}"

    /** Dynamic: menu_<slug> — keyed by stable menu-item id. */
    @Suppress("UnusedParameter")
    fun menuItem(id: String) = id

    // ─── Menu bottom sheet items ───────────────────────────────────────────────
    // Stable ids for MenuBottomSheet items. These are not derived from labels
    // (that was the bug — label-based tags break on non-English locales).
    // Each id must appear in a Maestro flow or in LEGACY_RAW in check-tags.sh.
    const val MENU_SETTINGS = "menu_settings"
    const val MENU_PROFILES = "menu_profiles"
    const val MENU_QUICK_SEARCH = "menu_quick_search"
    const val MENU_STATISTICS = "menu_statistics"
    const val MENU_RECAPS = "menu_recaps"
    const val MENU_NOTES = "menu_notes"
    const val MENU_AI_CHAT = "menu_aichat"
    const val MENU_SEARCH = "menu_search"
    const val MENU_ARCHIVE = "menu_archive"

    /** The Calendar's entry in the menu — it left the tab bar for the menu. */
    const val MENU_CALENDAR = "menu_calendar"

    /** The proposals' entry in the menu. */
    const val MENU_PROPOSALS = "menu_proposals"

    /** The Pomodoro entry in the menu. */
    const val MENU_POMODORO = "menu_pomodoro"

    /** The AI usage entry in the menu. */
    const val MENU_AI_USAGE = "menu_ai_usage"

    /** Empty state of the proposals screen. */
    const val PROPOSALS_EMPTY = "proposals_empty"

    /** The stack of pending AI proposals on the task detail. */
    const val TASK_DETAIL_PROPOSALS_SECTION = "task_detail_proposals_section"

    /** The "connect an account" entry in the menu. */
    const val MENU_ATTACH_ACCOUNT = "menu_attach_account"

    /** The Projects section of the menu — the tree and the way to the full list. */
    const val MENU_PROJECTS_SECTION = "menu_projects_section"

    /** The heading of the menu's Projects section. */
    const val MENU_PROJECTS_HEADER = "menu_projects_header"

    /**
     * The button that unfolds the menu's Projects section.
     *
     * The button carries the tag of the action it offers, and the tag of the
     * other action belongs to the button in the other state: a control that
     * says "expand" is not the control that says "collapse", and a test that
     * has to know which one is on the screen should not have to guess.
     */
    const val MENU_PROJECTS_EXPAND = "menu_projects_expand"

    /** The button that folds the menu's Projects section away. */
    const val MENU_PROJECTS_COLLAPSE = "menu_projects_collapse"

    /** The entry at the end of the Projects section: the full project list. */
    const val MENU_ALL_PROJECTS = "menu_all_projects"

    /**
     * A project in the menu's tree, by the project's id.
     *
     * The id, not the name: a renamed project must stay reachable by the tag it
     * was first given.
     */
    fun menuProjectNode(projectId: String) = "menu_project_node_${slug(projectId)}"

    /** The expander of a project in the menu's tree, by the project's id. */
    fun menuProjectExpander(projectId: String) = "menu_project_expander_${slug(projectId)}"

    // ─── Tasks ───────────────────────────────────────────────────────────────
    const val TASKS_LIST = "tasks_list"
    const val TASKS_FAB = "tasks_fab"

    /** Root container of the long-press context-menu sheet on a task row. */
    const val TASK_CONTEXT_MENU_SHEET = "task_context_menu_sheet"

    /**
     * Stable action IDs for the [TaskContextMenuSheet] long-press action rows.
     * These are constant regardless of the task's current state (completed/pinned),
     * unlike [taskAction] which derives from the displayed label and changes when
     * the label does ("Mark as completed" → "Mark as uncompleted").
     */
    const val TASK_CONTEXT_MENU_OPEN = "task_action_open"
    const val TASK_CONTEXT_MENU_COMPLETE = "task_action_mark_as_completed"
    const val TASK_CONTEXT_MENU_PIN = "task_action_pin"
    const val TASK_CONTEXT_MENU_ARCHIVE = "task_action_archive"

    /**
     * Trailing icon buttons of a task card — the pointer-layout presentation only.
     * A touch layout draws neither, and offers the same actions from the menu below.
     */
    const val TASK_CARD_PIN_BUTTON = "task_card_pin_button"
    const val TASK_CARD_DELETE_BUTTON = "task_card_delete_button"

    /** Rows of the touch layout's long-press menu on a task card. */
    const val TASK_CARD_ACTION_PIN = "task_card_action_pin"
    const val TASK_CARD_ACTION_DELETE = "task_card_action_delete"

    /** Dynamic tag of the form `task_item_<slug>`. */
    fun taskItem(title: String) = "task_item_${slug(title)}"

    /** Dynamic tag of the form `task_checkbox_<slug>`. */
    fun taskCheckbox(title: String) = "task_checkbox_${slug(title)}"

    // ─── Task Editor ─────────────────────────────────────────────────────────
    const val TASK_EDITOR_TITLE_INPUT = "task_editor_title_input"

    /**
     * The validation message drawn under the title field.
     *
     * A tag rather than a text match: the same words appear in a snackbar when
     * something fails to persist, and a flow that asserted on the words alone
     * could not tell "the field is telling me what is missing" from "a toast
     * just went past".
     */
    const val TASK_EDITOR_TITLE_ERROR = "task_editor_title_error"
    const val TASK_EDITOR_DESCRIPTION_INPUT = "task_editor_description_input"

    const val TASK_EDITOR_SAVE = "task_editor_save"

    /**
     * The panel the create editor shows while the discarded draft is being deleted.
     *
     * The editor is not on screen in that state: the person threw the draft away,
     * and an editor that still takes edits would put the thrown-away text back
     * into the store (#3380).
     */
    const val TASK_CREATE_DISCARD_PANEL = "task_create_discard_panel"

    /** The button that runs the discard cleanup again after it failed. */
    const val TASK_CREATE_DISCARD_RETRY = "task_create_discard_retry"

    /** The in-button spinner the save bar shows while a save is in flight. */
    const val TASK_EDITOR_SAVING = "task_editor_saving"
    const val TASK_EDITOR_MORE_MENU = "task_editor_more_menu"
    const val TASK_EDITOR_AI_BUTTON = "task_editor_ai_button"

    /**
     * The "Saved" pill of the task detail.
     *
     * The detail stores its inline title and description edits silently, so this is the
     * only thing on the screen that says a debounced write landed.
     */
    const val TASK_DETAIL_SAVED_INDICATOR = "task_detail_saved_indicator"

    /** The line under the hero that says when a completed task was completed. */
    const val TASK_DETAIL_COMPLETED_LABEL = "task_detail_completed_label"

    /** The link preview card. */
    const val LINK_PREVIEW = "link_preview"

    /** The site name line of the link preview card. */
    const val LINK_PREVIEW_SITE = "link_preview_site"

    /** The page title line of the link preview card. */
    const val LINK_PREVIEW_TITLE = "link_preview_title"

    /** The page description line of the link preview card. */
    const val LINK_PREVIEW_DESCRIPTION = "link_preview_description"

    /** The preview picture, drawn only when one was stored. */
    const val LINK_PREVIEW_IMAGE = "link_preview_image"

    /** The control that dismisses the preview without touching the text. */
    const val LINK_PREVIEW_HIDE = "link_preview_hide"

    /** The thin progress line shown while a preview is being read. */
    const val LINK_PREVIEW_LOADING = "link_preview_loading"

    /** The bar's copy of the task title, shown once the hero has scrolled away. */
    const val TASK_DETAIL_BAR_TITLE = "task_detail_bar_title"

    /** Confirm (✓) button in task-editor sheet hosts (recurrence picker, etc.). */
    const val SHEET_CONFIRM = "sheet_confirm"

    /** Due-date row in the task editor attribute list. */
    const val TASK_EDITOR_DUE_ROW = "task_editor_due_row"

    /**
     * The label inside the due-date row, when the task carries a date.
     *
     * The tag names the *state*, not the copy: the row reads a different string
     * when the task is undated, deferred or dated, and a flow that asserted the
     * copy would break on every locale and on every rewording. The empty and
     * the deferred states have tags of their own.
     */
    const val TASK_EDITOR_DUE_DATE_ROW_LABEL = "task_editor_due_date_row_label"

    /** The label inside the due-date row while the task carries no date. */
    const val TASK_EDITOR_DUE_DATE_ROW_PLACEHOLDER = "task_editor_due_date_row_placeholder"

    /** The label inside the due-date row while the task sits in the «Когда-нибудь» bucket. */
    const val TASK_EDITOR_DUE_DATE_ROW_SOMEDAY = "task_editor_due_date_row_someday"

    /** Priority row in the task editor attribute list. */
    const val TASK_EDITOR_PRIORITY_ROW = "task_editor_priority_row"

    /**
     * Related-tasks section in task detail.
     */
    const val TASK_DETAIL_RELATED_TASKS_SECTION = "task_detail_related_tasks_section"

    /** "Add related task" action in task detail related-tasks section. */
    const val TASK_DETAIL_ADD_RELATED_TASK = "task_detail_add_related_task"

    /** Dynamic tag for one related-task row in task detail. */
    fun relatedTaskItem(taskId: String) = "related_task_item_${slug(taskId)}"

    /** Dynamic tag for removing one related task in task detail. */
    fun relatedTaskRemove(taskId: String) = "related_task_remove_${slug(taskId)}"

    /** Search field in the related-task picker. */
    const val RELATED_TASK_PICKER_SEARCH = "related_task_picker_search"

    /** Clear-query action in the related-task picker. */
    const val RELATED_TASK_PICKER_CLEAR = "related_task_picker_clear"

    /** Confirm/add action in the related-task picker. */
    const val RELATED_TASK_PICKER_ADD = "related_task_picker_add"

    /** Dynamic tag for one candidate row in the related-task picker. */
    fun relatedTaskCandidate(taskId: String) = "related_task_candidate_${slug(taskId)}"

    // The × button of a task editor's sheet.
    //
    // The sheet's × has the content description "Close", and so does the calendar
    // panel's — the calendar is composed behind the editor, so a test that means "the
    // sheet's close" finds two buttons and refuses to choose.
    const val EDITOR_SHEET_CLOSE = "editor_sheet_close"

    /** Checklist row in the task editor attribute list. */
    const val TASK_EDITOR_CHECKLIST_ROW = "task_editor_checklist_row"

    /** Attachments row in the task editor attribute list. */
    const val TASK_EDITOR_ATTACHMENTS_ROW = "task_editor_attachments_row"

    /** Start-date row in the task editor attribute list. */
    const val TASK_EDITOR_START_DATE_ROW = "task_editor_start_date_row"

    /** Project row in the task editor attribute list. */
    const val TASK_EDITOR_PROJECT_ROW = "task_editor_project_row"

    /** Tags row in the task editor attribute list. */
    const val TASK_EDITOR_TAGS_ROW = "task_editor_tags_row"

    /** Recurrence row in the task editor attribute list. */
    const val TASK_EDITOR_RECURRENCE_ROW = "task_editor_recurrence_row"

    /** Pin toggle row in the task editor attribute list. */
    const val TASK_EDITOR_PIN_ROW = "task_editor_pin_row"

    /** Estimate row in the task editor attribute list. */
    const val TASK_EDITOR_ESTIMATE_ROW = "task_editor_estimate_row"

    /** "Repeats" label text inside the recurrence row of the task editor. */
    const val TASK_EDITOR_RECURRENCE_LABEL = "task_editor_recurrence_label"

    /** Dynamic tag of one selectable task row in the dependency picker. */
    fun dependencyItem(taskId: String) = "dependency_item_${slug(taskId)}"

    /**
     * Dynamic tag of the verb chip on a selected dependency row.
     *
     * [verb] is the wire name of the verb (`BLOCKS`, `FOLLOWS_UP`), not its label:
     * the label is user-facing copy and a tag built from it would break in another
     * locale.
     */
    fun dependencyVerb(
        taskId: String,
        verb: String,
    ) = "dependency_verb_${slug(taskId)}_${verb.lowercase()}"

    /** Workflow-state row in the task editor attribute list. */
    const val TASK_EDITOR_WORKFLOW_STATE_ROW = "task_editor_workflow_state_row"

    // ─── Task Detail · optional properties ───────────────────────────────────
    //
    // The `+ Ещё` row and the sheet it opens. The row is the way in to the
    // properties that are not on the screen: a section with nothing in it is not
    // drawn, and the row says which sections could be added.

    /** The `+ Ещё` row — the way in to the properties that are not on the screen. */
    const val TASK_EDITOR_MORE_PARAMETERS_ROW = "task_editor_more_parameters_row"

    /** The sheet the `+ Ещё` row opens. */
    const val TASK_EDITOR_MORE_PARAMETERS_SHEET = "task_editor_more_parameters_sheet"

    /**
     * Dynamic tag of one property in the `+ Ещё` sheet.
     *
     * Keyed by the property's own name, not by its label: the label is copy that
     * a translation can change, and a flow that selects on copy breaks in every
     * locale but the one it was written in.
     */
    fun moreParameterRow(name: String) = "task_editor_more_parameter_${slug(name)}"

    /** The attachments section of the task detail — its header, the toggle. */
    const val ATTACHMENTS_SECTION = "attachments_section"

    // ─── Task Detail · planning ───────────────────────────────────────────────
    //
    // The planning rows of the task detail. Each of them is always there — a
    // row that appears only once something is set is a row nobody finds — so
    // they need tags of their own.

    /** The reminder row of the task detail. */
    const val TASK_EDITOR_REMINDER_ROW = "task_editor_reminder_row"

    /** The label inside the reminder row — the offset, or "Уведомления выключены". */
    const val TASK_EDITOR_REMINDER_ROW_LABEL = "task_editor_reminder_row_label"

    /** The label inside the reminder row while the task carries no reminder. */
    const val TASK_EDITOR_REMINDER_ROW_PLACEHOLDER = "task_editor_reminder_row_placeholder"

    /** The deadline row of the task detail. */
    const val TASK_EDITOR_DEADLINE_ROW = "task_editor_deadline_row"

    /** The label inside the deadline row — the date, with "Просрочен" when it passed. */
    const val TASK_EDITOR_DEADLINE_ROW_LABEL = "task_editor_deadline_row_label"

    /** The label inside the deadline row while the task carries no deadline. */
    const val TASK_EDITOR_DEADLINE_ROW_PLACEHOLDER = "task_editor_deadline_row_placeholder"

    /** The planning sheet itself. */
    const val TASK_SCHEDULING_SHEET = "task_scheduling_sheet"

    /** The sheet's «Дата» fact row. */
    const val TASK_SCHEDULING_DATE_ROW = "task_scheduling_date_row"

    /** The sheet's «Время» fact row. */
    const val TASK_SCHEDULING_TIME_ROW = "task_scheduling_time_row"

    /** The sheet's «Крайний срок» fact row. */
    const val TASK_SCHEDULING_DEADLINE_ROW = "task_scheduling_deadline_row"

    /** The «Сегодня» preset. */
    const val TASK_SCHEDULING_TODAY_CHIP = "task_scheduling_today_chip"

    /** The «Завтра» preset. */
    const val TASK_SCHEDULING_TOMORROW_CHIP = "task_scheduling_tomorrow_chip"

    /** The «Когда-нибудь» preset. */
    const val TASK_SCHEDULING_SOMEDAY_CHIP = "task_scheduling_someday_chip"

    /** The month title of the sheet's calendar. */
    const val TASK_SCHEDULING_MONTH_TITLE = "task_scheduling_month_title"

    /** The button that pages to the previous month. */
    const val TASK_SCHEDULING_PREV_MONTH = "task_scheduling_prev_month"

    /** The button that pages to the next month. */
    const val TASK_SCHEDULING_NEXT_MONTH = "task_scheduling_next_month"

    /**
     * A day cell of the sheet's calendar, tagged by ISO local date.
     *
     * Format: `task_scheduling_day_2026_09_15`.
     */
    fun taskSchedulingDay(isoDate: String) = "task_scheduling_day_${isoDate.replace("-", "_")}"

    /** The time input of the sheet. */
    const val TASK_SCHEDULING_TIME_INPUT = "task_scheduling_time_input"

    /** The button that adds a time to a dated task. */
    const val TASK_SCHEDULING_ADD_TIME = "task_scheduling_add_time"

    /** The button that takes the time away again, leaving the date. */
    const val TASK_SCHEDULING_CLEAR_TIME = "task_scheduling_clear_time"

    /** The sheet's «Очистить» — clears the focused fact. */
    const val TASK_SCHEDULING_CLEAR = "task_scheduling_clear"

    /** The sheet's «Отмена» — writes nothing at all. */
    const val TASK_SCHEDULING_CANCEL = "task_scheduling_cancel"

    /** The sheet's «Сохранить» — the only thing that writes. */
    const val TASK_SCHEDULING_CONFIRM = "task_scheduling_confirm"

    /** The reminder sheet itself. */
    const val TASK_REMINDER_SHEET = "task_reminder_sheet"

    /** The notice that says the notifications are off. */
    const val TASK_REMINDER_NOTICE = "task_reminder_notice"

    /** The action that asks the system for the notification permission. */
    const val TASK_REMINDER_PERMISSION_ACTION = "task_reminder_permission_action"

    /** The action that opens the app's notification settings. */
    const val TASK_REMINDER_SETTINGS_ACTION = "task_reminder_settings_action"

    /** The action that takes the reminder away. */
    const val TASK_REMINDER_CLEAR = "task_reminder_clear"

    /** The action that writes the chosen offset. */
    const val TASK_REMINDER_CONFIRM = "task_reminder_confirm"

    /** The action that leaves the sheet without writing anything. */
    const val TASK_REMINDER_CANCEL = "task_reminder_cancel"

    /**
     * One option of the reminder sheet.
     *
     * The options are named by the offset's wire name (`FIFTEEN_MIN`), not by
     * its label: the label is user-facing copy and the app translates it.
     */
    const val TASK_REMINDER_OPTION_15_MIN = "task_reminder_option_15_min"

    /** The «За час» option of the reminder sheet. */
    const val TASK_REMINDER_OPTION_1_HOUR = "task_reminder_option_1_hour"

    /** The «За день» option of the reminder sheet. */
    const val TASK_REMINDER_OPTION_1_DAY = "task_reminder_option_1_day"

    /** The notice that says the reminder needs a due date first. */
    const val TASK_REMINDER_NEEDS_DUE_DATE = "task_reminder_needs_due_date"

    /** The notice that says the reminder's offset is not one this build knows. */
    const val TASK_REMINDER_UNKNOWN_OFFSET = "task_reminder_unknown_offset"

    const val WORKFLOW_STATE_OPTION_OPEN = "workflow_state_option_open"
    const val WORKFLOW_STATE_OPTION_NEXT_UP = "workflow_state_option_next_up"
    const val WORKFLOW_STATE_OPTION_IN_PROGRESS = "workflow_state_option_in_progress"

    /**
     * First-run suggestion card in the task detail view.
     *
     * Shown for tasks < 5 min old that have no description, checklist items, or
     * completed subtasks. Contains "Write note", "Add checklist", and "Ask AI" chips.
     */
    const val FIRST_RUN_SECTION = "first_run_section"

    /**
     * The leading icon of a task-detail section or chip.
     *
     * Every one of them is drawn the same way — one size, one tint — and this tag
     * is what lets a test measure that they really are the same: the sections of
     * the detail are drawn by different components, and a size that differs by one
     * of them is invisible in the source and obvious on the screen.
     */
    const val TASK_DETAIL_SECTION_ICON = "task_detail_section_icon"

    /**
     * The checklist bottom sheet (TaskEditorSheetHost with title "Checklist").
     *
     * Used in Maestro flows to wait for the sheet to appear before interacting
     * with checklist items inside it.
     */
    const val CHECKLIST_SHEET = "checklist_sheet"

    /** Text input field in the checklist editor sheet (placeholder: "Add item..."). */
    const val CHECKLIST_ADD_INPUT = "checklist_add_input"

    /** "Add" button in the checklist editor sheet — submits the current input. */
    const val CHECKLIST_ADD_BUTTON = "checklist_add_button"

    /**
     * The checklist section of the task detail screen.
     *
     * The section is always rendered, empty list or not: it carries the add-row,
     * so a task without checklist items is still a task the user can add one to.
     */
    const val TASK_CHECKLIST_SECTION = "task_checklist_section"

    /**
     * The recurrence sentence in the task detail screen.
     *
     * The row used to print the rule's own `toString()`, so the tag is on the
     * sentence that replaced it: a test that says "the row does not show
     * `Interval(`" needs to look at the text.
     */
    const val TASK_RECURRENCE_TEXT = "task_recurrence_text"

    /**
     * The line the checklist section shows when it has no items.
     *
     * The section itself stays on screen — it carries the add-row — so the empty
     * state has to say what it is rather than leave a count over nothing.
     */
    const val CHECKLIST_EMPTY_HINT = "checklist_empty_hint"

    /**
     * Text input of the inline add-row in the task detail's checklist section.
     *
     * Separate from [CHECKLIST_ADD_INPUT], which belongs to the checklist sheet:
     * two inputs with one id would leave a flow unable to say which one it typed
     * into, and the sheet is a window of its own on desktop.
     */
    const val CHECKLIST_INLINE_ADD_INPUT = "checklist_inline_add_input"

    /** Add/submit button of the inline add-row in the checklist section. */
    const val CHECKLIST_INLINE_ADD_BUTTON = "checklist_inline_add_button"

    /** Expands a long checklist to show every item. */
    const val CHECKLIST_SHOW_ALL = "checklist_show_all"

    /**
     * Dynamic tags of the reorder halves of a checklist row — move one step up
     * and one step down, in the row's own namespace.
     */
    @Suppress("UnusedParameter")
    fun checklistItemMoveUp(
        id: String,
        title: String,
    ) = "checklist_item_move_up_${slug(title)}"

    /** @see checklistItemMoveUp */
    @Suppress("UnusedParameter")
    fun checklistItemMoveDown(
        id: String,
        title: String,
    ) = "checklist_item_move_down_${slug(title)}"

    /**
     * Dynamic tag of the form `subtask_move_up_<slug>` — move a subtask one
     * step up in its parent's list.
     */
    fun subtaskMoveUp(title: String) = "subtask_move_up_${slug(title)}"

    /** @see subtaskMoveUp */
    fun subtaskMoveDown(title: String) = "subtask_move_down_${slug(title)}"

    /**
     * Dynamic tag of the form `checklist_item_<slug>` — one per checklist item row.
     * Derived from the item's id and title, slugified the same way as [taskItem].
     */
    @Suppress("UnusedParameter")
    fun checklistItem(
        id: String,
        title: String,
    ) = "checklist_item_${slug(title)}"

    /**
     * Dynamic tag of the form `checklist_item_checkbox_<slug>` — the toggle/checkbox
     * for each checklist item row.
     */
    @Suppress("UnusedParameter")
    fun checklistItemCheckbox(
        id: String,
        title: String,
    ) = "checklist_item_checkbox_${slug(title)}"

    /**
     * Dynamic tag of the form `checklist_item_delete_<slug>` — the delete (×) button
     * for each checklist item row.
     */
    @Suppress("UnusedParameter")
    fun checklistItemDelete(
        id: String,
        title: String,
    ) = "checklist_item_delete_${slug(title)}"

    // ─── Subtasks ─────────────────────────────────────────────────────────────

    /** The subtasks section container in the task detail view. */
    const val SUBTASKS_SECTION = "subtasks_section"

    /** The line the subtasks section shows when it has no subtasks. */
    const val SUBTASKS_EMPTY_HINT = "subtasks_empty_hint"

    /** Text input for entering a new subtask title in the subtasks section. */
    const val SUBTASK_ADD_INPUT = "subtask_add_input"

    /** Add/submit button for the subtask input row. */
    const val SUBTASK_ADD_BUTTON = "subtask_add_button"

    /** Expands a long subtasks list to show every item. */
    const val SUBTASKS_SHOW_ALL = "subtasks_show_all"

    /**
     * Dynamic tag of the form `subtask_item_<slug>` — one per subtask row.
     * Derived from the subtask's title, slugified the same way as [taskItem].
     */
    fun subtaskItem(title: String) = "subtask_item_${slug(title)}"

    /**
     * Dynamic tag of the form `subtask_checkbox_<slug>` — the toggle/checkbox
     * for each subtask row.
     */
    fun subtaskCheckbox(title: String) = "subtask_checkbox_${slug(title)}"

    /**
     * Dynamic tag of the form `subtask_delete_<slug>` — the delete (×) button
     * for each subtask row.
     */
    fun subtaskDelete(title: String) = "subtask_delete_${slug(title)}"

    /**
     * Priority options in the priority picker dialog — one per [TaskPriority].
     *
     * The enum has five values including `Urgent`, and the sheet renders
     * `TaskPriority.entries`, so all five are addressable here. A tag per option
     * keeps a flow from selecting on `meta.label`, which is translated copy.
     */
    const val PRIORITY_OPTION_HIGH = "priority_option_high"
    const val PRIORITY_OPTION_MEDIUM = "priority_option_medium"
    const val PRIORITY_OPTION_LOW = "priority_option_low"
    const val PRIORITY_OPTION_NONE = "priority_option_none"
    const val PRIORITY_OPTION_URGENT = "priority_option_urgent"

    /**
     * Frequency options in the recurrence picker — one per option the sheet
     * renders.
     *
     * The recurrence sheet's options are `selectable` rows showing a bare
     * label ("Daily", "Weekly", …) and, unlike the priority sheet, carried no
     * tag at all. That left any test of scenario `TASK-REC-01` selecting on
     * translated copy, which breaks in every locale but the one it was written
     * in — the same reason the priority options are keyed on the enum. Tags are
     * added together with the test that consumes them, never as ballast.
     */
    const val RECURRENCE_OPTION_DAILY = "recurrence_option_daily"
    const val RECURRENCE_OPTION_WEEKLY = "recurrence_option_weekly"
    const val RECURRENCE_OPTION_MONTHLY = "recurrence_option_monthly"
    const val RECURRENCE_OPTION_YEARLY = "recurrence_option_yearly"
    const val RECURRENCE_OPTION_SPECIFIC_WEEKDAYS = "recurrence_option_specific_weekdays"
    const val RECURRENCE_OPTION_DAY_OF_MONTH = "recurrence_option_day_of_month"
    const val RECURRENCE_OPTION_YEARLY_ON_DATE = "recurrence_option_yearly_on_date"
    const val RECURRENCE_OPTION_NONE = "recurrence_option_none"

    // ── Recurrence end date ───────────────────────────────────────────────────
    const val RECURRENCE_ENDS_NEVER = "recurrence_ends_never"
    const val RECURRENCE_ENDS_ON_DATE = "recurrence_ends_on_date"
    const val RECURRENCE_END_DATE_VALUE = "recurrence_end_date_value"

    /**
     * The rule, as a sentence, in the recurrence picker's preview.
     *
     * The preview is the sentence the task detail row wears, so the tag is what
     * lets a test read both and say whether they agree — and the picker's own
     * copy is what it is on, not a sentence the test renders for itself.
     */
    const val RECURRENCE_PICKER_PREVIEW = "recurrence_picker_preview"

    // ─── Agenda ────────────────────────────────────────────────────────────
    const val AGENDA_SAVED_VIEWS_BUTTON = "agenda_saved_views_button"

    /**
     * The top-bar button that opens the date picker for a task on several days.
     *
     * It is a row of the top bar's overflow menu, so it exists in the tree only
     * while the menu is open.
     */
    const val AGENDA_MULTI_DATE_BUTTON = "agenda_multi_date_button"

    /**
     * The top bar's overflow button (⋮).
     *
     * It opens the menu that holds the agenda's infrequent actions. It is the
     * trigger the user can always see — the actions it holds are not on the bar.
     */
    const val AGENDA_OVERFLOW_BUTTON = "agenda_overflow_button"

    /**
     * The button of the selection bar that merges the two series the selection
     * spans. It is there only when the selection does span two.
     */
    const val AGENDA_MERGE_SERIES_BUTTON = "agenda_merge_series_button"

    /**
     * The agenda's "save the current view" action.
     *
     * It is a row of the top bar's overflow menu, so it exists in the tree only
     * while the menu is open.
     */
    const val AGENDA_SAVE_CURRENT_BUTTON = "agenda_save_current_button"

    /**
     * The agenda's time-of-day greeting.
     *
     * It lives in the screen body, not in the bar's title slot: on Android the shared
     * bar wrapper draws no bar of its own and drops a screen's title slot, so a
     * greeting drawn there was never seen on Android at all — only on desktop.
     */
    const val AGENDA_GREETING = "agenda_greeting"

    /** The day option of the future feed's grouping control. */
    const val AGENDA_GROUPING_DAY = "agenda_grouping_day"

    /** The week option of the future feed's grouping control. */
    const val AGENDA_GROUPING_WEEK = "agenda_grouping_week"

    /** The month option of the future feed's grouping control. */
    const val AGENDA_GROUPING_MONTH = "agenda_grouping_month"

    const val SAVED_AGENDA_LIST_BACK = "saved_agenda_list_back"
    const val SAVED_AGENDA_CREATE_FAB = "saved_agenda_create_fab"
    const val SAVED_AGENDA_NAME_INPUT = "saved_agenda_name_input"
    const val SAVED_AGENDA_SAVE_BUTTON = "saved_agenda_save_button"
    const val SAVED_AGENDA_DELETE_BUTTON = "saved_agenda_delete_button"

    /** Confirm button of the second "add section" step, after values are chosen. */
    const val SAVED_AGENDA_ADD_SECTION_CONFIRM = "saved_agenda_add_section_confirm"

    /** A section *type* in the "add section" template list, by label. */
    fun agendaSectionTemplate(label: String) = "agenda_section_template_${slug(label)}"

    /** One selectable value in the section parameter picker, by id. */
    fun agendaSelectorOption(id: String) = "agenda_selector_option_${slug(id)}"

    /**
     * The "match all of these tags" checkbox in the tag section's parameter
     * picker — the switch between "any of" and "all of", which the engine has
     * always supported and the editor did not.
     */
    const val AGENDA_TAG_MATCH_ALL = "agenda_tag_match_all"

    /** The free-text pattern input in the ByRegexp section template picker. */
    const val AGENDA_REGEX_PATTERN_INPUT = "agenda_regex_pattern_input"

    /** Overflow menu button (⋮) on a saved-agenda card. */
    const val SAVED_AGENDA_OVERFLOW_BUTTON = "saved_agenda_overflow_button"

    /** "Edit" in a saved-agenda card overflow menu. */
    const val SAVED_AGENDA_MENU_EDIT = "saved_agenda_menu_edit"

    /** "Copy to profile" in a saved-agenda card overflow menu. */
    const val SAVED_AGENDA_MENU_COPY_TO_PROFILE = "saved_agenda_menu_copy_to_profile"

    /** "Copy to profile" sheet title (ListPickerSheet). */
    const val SAVED_AGENDA_COPY_TO_PROFILE_SHEET = "saved_agenda_copy_to_profile_sheet"

    /** "Delete" in a saved-agenda card overflow menu. */
    const val SAVED_AGENDA_MENU_DELETE = "saved_agenda_menu_delete"

    /** Empty-state title of the saved agenda list ("No saved views yet"). */
    const val SAVED_AGENDA_EMPTY_TITLE = "saved_agenda_empty_title"

    /** Dynamic tag of the form `saved_agenda_card_<slug>`. */
    fun savedAgendaCard(name: String) = "saved_agenda_card_${slug(name)}"

    /** Agenda section header, e.g. "Today", "No Date". */
    fun agendaSection(name: String) = "agenda_section_${slug(name)}"

    /** Expand/collapse affordance of an agenda section header. */
    fun agendaSectionToggle(name: String) = "agenda_section_toggle_${slug(name)}"

    /** "View all" action of an agenda section header (e.g. full overdue list). */
    fun agendaSectionViewAll(name: String) = "agenda_section_view_all_${slug(name)}"

    // ─── Pomodoro ───────────────────────────────────────────────────────────

    object Pomodoro {
        const val PHASE_LABEL = "pomodoro_phase_label"
        const val TIMER_LABEL = "pomodoro_timer_label"
        const val CYCLE_LABEL = "pomodoro_cycle_label"
        const val STOP_BUTTON = "pomodoro_stop_button"
        const val SKIP_BUTTON = "pomodoro_skip_button"

        /** Play icon — shown when the timer is paused. */
        const val PLAY_BUTTON = "pomodoro_play_button"

        /** Pause icon — shown when the timer is running. */
        const val PAUSE_BUTTON = "pomodoro_pause_button"

        /**
         * Shown instead of the task chips when the platform cannot supply an Inbox
         * (Desktop). Distinguishes "no tasks here" from "this platform has no Inbox".
         */
        const val TASKS_UNSUPPORTED = "pomodoro_tasks_unsupported"

        /**
         * The focused-task label. Its **text** varies (`"Focus: Buy milk"`), so
         * select it by id — `[tag]` — instead of a locale-sensitive `visible:`.
         */
        const val FOCUS_CHIP = "pomodoro_focus_chip"
    }

    /** Dynamic tag of the form `pomodoro_task_chip_<slug>`. */
    fun pomodoroTaskChip(title: String) = "pomodoro_task_chip_${slug(title)}"

    // ─── Calendar view mode tabs (Month / Day / 4 days) ───────────────────

    /**
     * Calendar view-mode selector tabs in the agenda screen's top bar.
     * Use: `TestTags.calendarViewMode("month")`, `TestTags.calendarViewMode("day")`,
     * `TestTags.calendarViewMode("4_days")`.
     */
    fun calendarViewMode(mode: String) = "calendar_view_mode_${slug(mode)}"

    // ─── Tags ───────────────────────────────────────────────────────────────
    const val TAGS_LIST = "tags_list"
    const val TAGS_FAB = "tags_fab"

    /** Dynamic tag of the form `tag_rename_<slug>` — the pencil on a tag card. */
    fun tagRename(tagName: String) = "tag_rename_${slug(tagName)}"

    /** Dynamic tag of the form `tag_open_<slug>` — tapping a tag card opens its agenda. */
    fun tagOpen(tagName: String) = "tag_open_${slug(tagName)}"

    /**
     * Dynamic tag of the form `tag_color_swatch_<hex>` — one colour of the tag dialog's
     * palette. The colour is an ARGB int, not a word a person typed, so it is written
     * as hex rather than through [slug].
     */
    fun tagColorSwatch(color: Int) = "tag_color_swatch_${color.toUInt().toString(16)}"

    /**
     * Dynamic tag of the form `tag_color_selected_<hex>` — the check mark on the swatch
     * that is picked. The mark is there for exactly one colour at a time, so the tag
     * says which colour is picked.
     */
    fun tagColorSelected(color: Int) = "tag_color_selected_${color.toUInt().toString(16)}"

    /** Search field in the tags picker sheet. */
    const val TAGS_PICKER_SEARCH = "tags_picker_search"

    /** Clear-query action in the tags picker sheet. */
    const val TAGS_PICKER_CLEAR = "tags_picker_clear"

    /** "No tags yet" empty text in the tags picker sheet. */
    const val TAGS_PICKER_EMPTY = "tags_picker_empty"

    /** The message shown when the tags picker's query matches no tag. */
    const val TAGS_PICKER_NO_RESULTS = "tags_picker_no_results"

    /** "No tags yet" empty state title on the tags list screen. */
    const val TAGS_LIST_EMPTY = "tags_list_empty"

    // ─── Notes ───────────────────────────────────────────────────────────────
    const val NOTES_LIST = "notes_list"
    const val NOTES_DELETE_SELECTED_BUTTON = "notes_delete_selected_button"
    const val NOTES_QUICK_ADD_INPUT = "notes_quick_add_input"

    /**
     * The quick capture of a note on a surface that is not the notes list —
     * the task lists, the project list and the tag list.
     *
     * A separate tag from [NOTES_QUICK_ADD_INPUT]: the two rows live on different
     * screens, and a test that types into one of them must not type into the other.
     */
    const val QUICK_NOTE_CAPTURE_INPUT = "quick_note_capture_input"

    /** The message the quick capture shows when the note could not be created. */
    const val QUICK_NOTE_CAPTURE_ERROR = "quick_note_capture_error"

    /**
     * The search field of the notes list.
     *
     * The quick-add row has a tag and this one did not, which left the notes screen
     * with exactly one addressable field — and the keyboard traversal over the screen
     * could not say where it had arrived. The two fields sit next to each other, so
     * a traversal that cannot name the second one cannot say whether the Tab key
     * crossed from one to the other.
     */
    const val NOTES_SEARCH_INPUT = "notes_search_input"

    /**
     * Dynamic tag of the form `note_item_<slug>`, keyed by note id.
     */
    fun noteItem(id: String) = "note_item_${slug(id)}"

    /**
     * Dynamic tag of the form `note_item_by_title_<slug>`, keyed by the visible title.
     */
    fun noteItemByTitle(title: String) = "note_item_by_title_${slug(title)}"

    /** Dynamic tag of the form `note_filter_chip_<slug>`. */
    fun noteFilterChip(name: String) = "note_filter_chip_${slug(name)}"

    /** Dynamic tag of the form `note_action_<slug>`. */
    fun noteAction(name: String) = "note_action_${slug(name)}"

    // ─── Note Editor ────────────────────────────────────────────────────────
    const val NOTE_EDITOR_TITLE_INPUT = "note_editor_title_input"
    const val NOTE_EDITOR_BODY = "note_editor_body"
    const val NOTE_EDITOR_SAVE = "note_editor_save"
    const val NOTE_EDITOR_BACK = "note_editor_back"
    const val NOTE_EDITOR_NOTIFICATION_HOST = "note_editor_notification_host"

    /** The button that opens the find bar of the note editor. */
    const val NOTE_EDITOR_FIND = "note_editor_find"

    /** The query field of the find bar. */
    const val NOTE_EDITOR_FIND_FIELD = "note_editor_find_field"

    /** The count of the matches, in the find bar. */
    const val NOTE_EDITOR_FIND_COUNT = "note_editor_find_count"

    /** The button that moves to the previous match. */
    const val NOTE_EDITOR_FIND_PREVIOUS = "note_editor_find_previous"

    /** The button that moves to the next match. */
    const val NOTE_EDITOR_FIND_NEXT = "note_editor_find_next"

    /** The button that closes the find bar. */
    const val NOTE_EDITOR_FIND_CLOSE = "note_editor_find_close"

    /**
     * The "Saved" pill of the note editor.
     *
     * It appears *after* the write completed, so an automation that waits for it
     * knows the note is on disk — without it, leaving the editor right after the
     * save races the write, and the row may never appear.
     */
    const val NOTE_EDITOR_SAVED_INDICATOR = "note_editor_saved_indicator"

    /**
     * The query field of the internal-link picker sheet.
     *
     * The picker is opened from the note editor's formatting bar, and the editor
     * has a title field of its own with a text action — so the picker's field
     * needs a tag to be addressed at all.
     */
    const val INTERNAL_LINK_PICKER_QUERY = "internal_link_picker_query"

    // ─── Note Preview ────────────────────────────────────────────────────────
    const val NOTES_BACKLINKS_BUTTON = "notes_backlinks_button"

    // ─── Search ─────────────────────────────────────────────────────────────
    const val SEARCH_INPUT = "search_input"

    /** The "Word" segment of the search mode switch — the word-prefix rule. */
    const val SEARCH_MODE_WORD = "search_mode_word"

    /** The "Contains" segment of the search mode switch — the term occurs anywhere. */
    const val SEARCH_MODE_CONTAINS = "search_mode_contains"

    /** The caption that says what the contains mode costs. */
    const val SEARCH_MODE_CONTAINS_NOTE = "search_mode_contains_note"

    /** "Enter a search query" placeholder in the search screen (shown when query is blank). */
    const val SEARCH_EMPTY_PLACEHOLDER = "search_empty_placeholder"

    /** "No results found" empty state in the search screen (shown when query has no matches). */
    const val SEARCH_EMPTY_RESULTS = "search_empty_results"

    /** The "Clear" button of the search field — one tap empties the query. */
    const val SEARCH_CLEAR_BUTTON = "search_clear_button"

    /**
     * The "Clear query" action of the no-results state.
     *
     * It is the field's own clear, reached from the empty state: the field's
     * trailing button and this one ask the same field to empty itself.
     */
    const val SEARCH_CLEAR_QUERY_BUTTON = "search_clear_query_button"

    /**
     * The "Clear filters" action of the no-results state.
     *
     * It is offered only when the structured constraints are the reason the
     * result set is empty.
     */
    const val SEARCH_CLEAR_FILTERS_BUTTON = "search_clear_filters_button"

    /** The progress indicator of the search screen, shown while the query is running. */
    const val SEARCH_LOADING = "search_loading"

    /**
     * The shared result/error dialog raised by `NotificationHost`.
     *
     * Assert the dialog is present rather than matching its copy: the messages are
     * user-facing strings that change with the feature (and are translated on this
     * device), so a flow matching the text either rots or silently stops matching.
     */
    const val RESULT_DIALOG = "result_dialog"

    /**
     * The button that closes the shared result/error dialog.
     *
     * The label is "OK" — which reads "ОК" on this project's Russian device — so a
     * flow that matched the words would wait forever. The dialog can be raised by
     * an event the screen presents, so the flow has to be able to close it again.
     */
    const val RESULT_DIALOG_CONFIRM = "result_dialog_confirm"

    /** "Archive is empty" empty state title on the archive list screen. */
    const val ARCHIVE_EMPTY = "archive_empty"

    /** The overflow button in the archive screen's top bar. */
    const val ARCHIVE_OVERFLOW = "archive_overflow"

    /** The bulk "archive completed tasks" item in the archive overflow menu. */
    const val ARCHIVE_BULK_ACTION = "archive_bulk_action"

    /** "No notes yet" empty state title on the notes list screen. */
    const val NOTES_LIST_EMPTY = "notes_list_empty"

    // ─── Projects ───────────────────────────────────────────────────────────

    /** Quick-add task field on the project detail screen. */
    const val PROJECT_DETAIL_QUICK_ADD = "project_detail_quick_add"

    /**
     * The overflow button in the project detail's top bar.
     *
     * The project screen has two "More" buttons — this one in the top bar, and
     * the body's action bar at the bottom — and they open different menus. A
     * contentDescription cannot tell them apart, so the top one carries a tag.
     */
    const val PROJECT_DETAIL_OVERFLOW = "project_detail_overflow"

    /** "No projects yet" empty text in the project picker sheet. */
    const val PROJECT_PICKER_EMPTY = "project_picker_empty"

    /** "No projects match …" empty text in the project picker sheet while searching. */
    const val PROJECT_PICKER_NO_MATCHES = "project_picker_no_matches"

    /** The name filter in the task editor's project picker sheet. */
    const val PROJECT_PICKER_SEARCH = "project_picker_search"

    /** The picker's "No project" row. */
    const val PROJECT_PICKER_NONE = "project_picker_none"

    /** The picker's "Inbox" system-destination row, when an inbox project exists. */
    const val PROJECT_PICKER_INBOX = "project_picker_inbox"

    /** Dynamic tag of a project row in the task editor's picker: `project_picker_row_<slug>`. */
    fun projectPickerRow(projectId: String) = "project_picker_row_${slug(projectId)}"

    /**
     * The hierarchy list in the task editor's project picker.
     *
     * The search field also carries a scroll action (a text field scrolls its own
     * content), so "the picker's scrollable" has to name the list rather than the
     * first node that can scroll.
     */
    const val PROJECT_PICKER_LIST = "project_picker_list"

    /**
     * The folder a project without a stored icon is drawn with.
     *
     * The fallback is a `Folder` Material glyph, and no accessible name can
     * distinguish one vector from another — so the tag is what lets a test say
     * "the fallback was drawn", rather than "some icon was".
     */
    const val PROJECT_ICON_FALLBACK = "project_icon_fallback"

    /**
     * The dismiss control on the project editor's icon and parent picker sheets.
     *
     * Both sheets are modal, and both could only be closed by picking a value or
     * by tapping the scrim — so "cancel without changing anything" had no name a
     * test or a screen reader could address. This tag names the control that
     * dismisses a picker without picking.
     */
    const val PROJECT_PICKER_DISMISS = "project_picker_dismiss"

    /**
     * The "Recent" heading of the project icon picker.
     *
     * The section only exists while there is a history, so the tag is also how
     * a test says "no history, no section" — the absence of the node is the
     * assertion, and an empty heading would be the defect.
     */
    const val PROJECT_ICON_RECENT_SECTION = "project_icon_recent_section"

    /** The shortcode search field of the project icon picker. */
    const val PROJECT_ICON_SEARCH = "project_icon_search"

    /** The "no emoji match" state of the project icon picker's search. */
    const val PROJECT_ICON_NO_MATCHES = "project_icon_no_matches"

    /**
     * The free-text field of the project icon picker.
     *
     * The field takes text that is not in the catalog, so a test has to be able
     * to type into it — and to say "the custom entry was empty" without reading
     * the field's label.
     */
    const val PROJECT_ICON_CUSTOM_FIELD = "project_icon_custom_field"

    /** The button that turns the custom field's text into the picked icon. */
    const val PROJECT_ICON_CUSTOM_ADD = "project_icon_custom_add"

    /** "No projects yet" empty state title on the projects list screen. */
    const val PROJECTS_LIST_EMPTY = "projects_list_empty"

    /** The name filter on the projects list screen (placeholder: "Search projects"). */
    const val PROJECTS_SEARCH_INPUT = "projects_search_input"

    /** The create-project `+` action in the projects list's own bar. */
    const val PROJECTS_CREATE_BUTTON = "projects_create_button"

    const val PROJECT_EDITOR_NAME_INPUT = "project_editor_name_input"
    const val PROJECT_EDITOR_DESCRIPTION_INPUT = "project_editor_description_input"
    const val PROJECT_EDITOR_SAVE = "project_editor_save"
    const val PROJECT_EDITOR_BACK = "project_editor_back"
    const val PROJECT_EDITOR_NOTIFICATION_HOST = "project_editor_notification_host"

    /** Dynamic tag of the form `project_card_<slug>`. */
    fun projectCard(name: String) = "project_card_${slug(name)}"

    /** The name field in the project detail hero. */
    const val PROJECT_DETAIL_NAME_INPUT = "project_detail_name_input"

    /** The description field in the project detail hero. */
    const val PROJECT_DETAIL_DESCRIPTION_INPUT = "project_detail_description_input"

    /**
     * The chip on the project detail screen that says how many sub-projects the
     * project has.
     *
     * On Android the menu lists the root projects only, so this chip is the way
     * into a nested project (ADR `2026-11-12-android-menu-roots-only.md`).
     */
    const val PROJECT_DETAIL_CHILDREN_CHIP = "project_detail_children_chip"

    /**
     * A sub-project row in the sheet that lists a project's children.
     *
     * By the project's id, not by its name: two children may share a name, and a
     * renamed child must stay reachable by the tag it was first given.
     */
    fun projectChildRow(projectId: String) = "project_child_row_${slug(projectId)}"

    /** "Tasks" section header on the project detail screen. */
    const val PROJECT_DETAIL_TASKS_HEADER = "project_detail_tasks_header"

    /** "No tasks yet" empty state title on the project detail screen. */
    const val PROJECT_DETAIL_EMPTY = "project_detail_empty"

    // ─── Settings ──────────────────────────────────────────────────────────

    object Settings {
        /** The Dark Theme toggle row's outer Row (clickable, semantic Role.Switch). */
        const val DARK_THEME_SWITCH = "settings_dark_theme_switch"

        /** The NavRail scroll container — allows Maestro to scroll clipped tabs into view. */
        const val NAV_RAIL_SCROLL = "settings_nav_rail_scroll"

        /** The tab selector shown on narrow screens (below 600dp) instead of the nav rail. */
        const val TAB_DROPDOWN = "settings_tab_dropdown"

        /** The accent-color swatch picker — one per [SingularityAccents]. */
        fun accentSwatch(accentName: String) = "settings_accent_swatch_${slug(accentName)}"

        /** Font-size slider in the interface settings screen. */
        const val FONT_SIZE_SLIDER = "settings_font_size_slider"

        /** Theme-mode segmented button (System / Light / Dark) in interface settings. */
        fun themeModeButton(modeName: String) = "settings_theme_mode_${slug(modeName)}"

        /** Master switch for notifications at all. */
        const val NOTIFICATIONS_ENABLED_SWITCH = "settings_notifications_enabled_switch"

        /** Per-event sound toggle. Rendered only while notifications are enabled. */
        const val NOTIFICATIONS_SOUND_SWITCH = "settings_notifications_sound_switch"

        /** The task-title link preview switch in the tasks settings section. */
        const val LINK_PREVIEWS_SWITCH = "settings_link_previews_switch"

        /** Per-event vibration toggle. Rendered only while notifications are enabled. */
        const val NOTIFICATIONS_VIBRATION_SWITCH = "settings_notifications_vibration_switch"

        /**
         * Dynamic tag for a reminder-offset radio row. Uses the locale-aware label as input.
         *
         * The reminder-defaults UI left the app, but the generator stays: it is the
         * published namespace for these ids, and `scripts/ci/validate-maestro-selectors.py`
         * warns about an id whose generator is gone. A flow written against it must be
         * answered "unknown id" only when the feature itself is gone for good.
         */
        fun reminderOffsetRadioRow(offset: ReminderOffset): String = "reminder_offset_radio_${slug(offset.label)}"

        /**
         * Toggle for one day of the working week, on the work schedule screen.
         *
         * One tag per day, built from the day's slug: `settings_working_day_monday`,
         * `settings_working_day_sunday`. The section renders the whole week, so
         * a test that wants "Saturday is off" says which Saturday it means
         * instead of asserting on a switch that used to be the only one.
         */
        fun workingDaySwitch(day: DayOfWeek): String = "settings_working_day_${slug(day.name.lowercase())}"

        /** Default tag for a [com.singularity.todo.core.ui.components.SettingsValueRow]. */
        const val VALUE_ROW = "settings_value_row"

        /** Default tag for a [com.singularity.todo.core.ui.components.SettingsActionRow]. */
        const val ACTION_ROW = "settings_action_row"

        /**
         * Content-visible marker for a Settings tab's main content area.
         * Use after tapping `settings_tab_<slug>` to assert the tab rendered.
         */
        fun content(tab: String) = "settings_content_${slug(tab)}"
    }

    // ─── Search ───────────────────────────────────────────────────────────────

    /**
     * Facet toggles inside `SimpleFilterSheet`.
     *
     * Named per sheet rather than per facet because the sheet is a `ModalBottomSheet`,
     * and Compose Multiplatform renders those into a separate semantics root on
     * desktop — so these exist for the Android/Maestro tier, where the sheet's
     * controls are addressable.
     */
    object SearchFilter {
        const val HAS_DESCRIPTION_SWITCH = "search_filter_has_description_switch"
        const val PINNED_SWITCH = "search_filter_pinned_switch"

        /** Confirm button of the filter sheet — commits the pending filter. */
        const val APPLY_BUTTON = "search_filter_apply_button"

        /** Cancel button of the filter sheet — discards the pending filter. */
        const val CANCEL_BUTTON = "search_filter_cancel_button"
    }

    /**
     * Saved searches row — the per-chip selector and the long-press menu's items.
     *
     * The menu is a `DropdownMenu`, a popup: desktop composes it in two windows while
     * it animates, so a single-node selector refuses to choose and a press goes
     * through `clickTagFirst`. The chip needs its own selector because a long press is
     * the only way the menu opens, and the chip's label is the user's saved name.
     */
    object SavedSearches {
        const val SEARCH_MENU_RENAME = "search_menu_rename"
        const val SEARCH_MENU_DELETE = "search_menu_delete"

        /**
         * The "Rename" button inside [SEARCH_MENU_RENAME]'s row.
         *
         * The menu row itself does nothing when pressed — the inline text field and
         * this button are what commit the rename — so a press addressed by the row's
         * tag would animate the menu and change nothing. This is the press that
         * actually opens the rename dialog, and the label alone is ambiguous: the row
         * draws the word "Rename" twice.
         */
        const val SEARCH_MENU_RENAME_BUTTON = "search_menu_rename_button"

        /**
         * The chip for one saved search, addressed by the name the chip draws.
         *
         * The chip is the only control the rename flow starts from — a long press
         * opens the menu that offers it — and without a selector the desktop harness
         * has nothing to press. The name is the address because it is what the chip
         * shows and what a test controls, the way `taskItem` addresses a row by its
         * title; two saved searches sharing a name share a tag, which a test that
         * seeds its own fixture never sees.
         */
        fun chip(name: String) = "saved_search_chip_${slug(name)}"

        /**
         * The row's own answer when the typed query hides every saved search.
         *
         * The row is the screen's suggestion surface, so the state where it has
         * nothing to offer is shown in the row rather than by removing it: a row
         * that vanished while the user typed would move the results under the
         * finger, and a panel over the results would be a second surface.
         */
        const val NO_MATCH = "saved_search_no_match"

        /** Confirm button of the rename dialog — the marker that the dialog is up. */
        const val RENAME_DIALOG_CONFIRM = "search_rename_dialog_confirm"

        /**
         * Name field of the rename dialog — the text the person is editing.
         *
         * The save dialog's field has a tag of its own, and so does this one: a
         * test that wants to say what the person typed has to be able to say
         * *which* field they typed into, and the screen's own search field is
         * on the screen at the same time.
         */
        const val RENAME_DIALOG_NAME = "search_rename_dialog_name"

        const val SAVE_CHIP = "search_save_chip"
        const val SAVE_DIALOG_CONFIRM = "search_save_dialog_confirm"

        /**
         * Cancel button of the save dialog — the way out that saves nothing.
         *
         * The dialog's other two controls are addressed by their own tags, and
         * without one for this button the dialog had a control that a test could
         * not name: the traversal over the dialog could then only be said to
         * reach *something*, and not to reach the button the person would press
         * to walk away from it.
         */
        const val SAVE_DIALOG_CANCEL = "search_save_dialog_cancel"

        /**
         * The name field of the save dialog.
         *
         * The field opens pre-filled with the current query, so a flow that only
         * types appends to it: the saved name, and the chip id derived from that
         * name, carry the query as a prefix. Emptying it needs the field to be
         * addressable, and a `text:` selector on its label is not the same node
         * as the input.
         */
        const val SAVE_DIALOG_NAME = "search_save_dialog_name"
    }

    // ─── Calendar sync ───────────────────────────────────────────────────────

    /**
     * Settings → Calendar, the one screen that configures *both* calendar providers.
     *
     * The panel had no tags at all before this object existed, which made every
     * user-visible behaviour on it unverifiable from automation — a screen can be
     * complete, tested at the ViewModel level, and still have no carrier at all.
     * These are the selectors `CAL-SYNC-*` scenarios are written against.
     */
    object CalendarSync {
        /**
         * Provider segment in the `SingleChoiceSegmentedButtonRow` ("System calendar" /
         * "Google Calendar"). Segmented buttons render their own unlabelled internals,
         * so the tag goes on the button carrying the provider's user-visible label.
         */
        fun providerSegment(label: String) = "calendar_sync_provider_${slug(label)}"

        /** The connect button in the not-yet-connected Google account section. */
        const val GOOGLE_CONNECT_BUTTON = "calendar_sync_google_connect_button"

        /**
         * The Google Cloud client id field.
         *
         * The field is what the user pastes the id into, and the save button writes what
         * the field holds — so a test that wants to know whether the id reached the
         * ViewModel needs to address the field.
         */
        const val GOOGLE_CLIENT_ID_INPUT = "calendar_sync_google_client_id_input"

        /**
         * The button that writes the client id into the secure store.
         *
         * The button is below the field and the panel scrolls, so a test needs a tag
         * to scroll it into view rather than clicking a coordinate.
         */
        const val GOOGLE_CLIENT_ID_SAVE = "calendar_sync_google_client_id_save"

        /** The disconnect button once an account is connected. */
        const val GOOGLE_DISCONNECT_BUTTON = "calendar_sync_google_disconnect_button"

        /**
         * Warning shown when the grant carries no refresh token.
         *
         * Worth its own tag: it is the difference between "sync stopped" and "this
         * connection can never renew", and a test that only checked for the
         * disconnect button would pass with the warning missing.
         */
        const val GOOGLE_RENEW_WARNING = "calendar_sync_google_renew_warning"

        /** Why the calendar *list* could not be read (distinct from a failed pass). */
        const val GOOGLE_LIST_ERROR = "calendar_sync_google_list_error"

        /** Outcome line of the last Google pass: "Sync failed: …" or "Last synced …". */
        const val GOOGLE_SYNC_OUTCOME = "calendar_sync_google_sync_outcome"

        /** The manual pass button, present only once a calendar is selected. */
        const val GOOGLE_SYNC_NOW_BUTTON = "calendar_sync_google_sync_now_button"

        /** The prompt shown when no calendar has been chosen yet. */
        const val GOOGLE_SYNC_NEEDS_CALENDAR = "calendar_sync_google_sync_needs_calendar"

        /** Dynamic: `calendar_sync_google_calendar_<slug>` — one row per writable calendar. */
        fun googleCalendarRow(id: String) = "calendar_sync_google_calendar_${slug(id)}"

        /** The import-events toggle, and the window sentence describing what it imports. */
        const val GOOGLE_IMPORT_SWITCH = "calendar_sync_google_import_switch"
        const val GOOGLE_IMPORT_WINDOW = "calendar_sync_google_import_window"

        /** System-calendar half: the platform gate desktop hits. */
        const val SYSTEM_UNAVAILABLE = "calendar_sync_system_unavailable"
        const val SYSTEM_ENABLE_SWITCH = "calendar_sync_system_enable_switch"
        const val SYSTEM_SYNC_NOW_BUTTON = "calendar_sync_system_sync_now_button"

        /**
         * The calendar-app picker — the first block below the enable switch that is
         * rendered only while the system sync is enabled.
         *
         * Worth its own tag because the enable switch itself carries no state a test
         * can read: the row is a clickable button and the switch inside it has no
         * change callback, so neither exposes a checked state to the accessibility
         * tree. This block is what makes "the state followed the switch" observable
         * from a Maestro flow.
         */
        const val SYSTEM_CALENDAR_APP_SECTION = "calendar_sync_system_calendar_app_section"
    }

    // ─── Attachment annotations ─────────────────────────────────────────────

    object Annotation {
        /** The start offset field of the annotation form. */
        const val START_INPUT = "annotation_start_input"

        /** The end offset field of the annotation form. */
        const val END_INPUT = "annotation_end_input"

        /** The quoted words field of the annotation form. */
        const val QUOTE_INPUT = "annotation_quote_input"

        /** The note field of the annotation form. */
        const val NOTE_INPUT = "annotation_note_input"
    }

    // ─── Onboarding ──────────────────────────────────────────────────────────

    object Onboarding {
        /** The spotlight explanation card. */
        const val SPOTLIGHT_CARD = "onboarding_spotlight_card"

        /** "Next" / "Got it" on the spotlight card. */
        const val SPOTLIGHT_NEXT = "onboarding_spotlight_next"

        /** "Skip" on the spotlight card. */
        const val SPOTLIGHT_SKIP = "onboarding_spotlight_skip"

        /** Settings row that replays the tour on demand. */
        const val REPLAY_TUTORIAL_ROW = "onboarding_replay_row"
    }

    // ─── Sync ───────────────────────────────────────────────────────────────

    object Sync {
        /** Tab slug for the sync settings tab, used with [Settings.content]. */
        const val TAB_SLUG = "sync"

        const val AUTO_SYNC_SWITCH = "sync_auto_sync_switch"
        const val INTERVAL_ROW = "sync_interval_row"
        const val ATTACHMENTS_SWITCH = "sync_attachments_switch"
        const val TEST_CONNECTION_ROW = "sync_test_connection_row"
        const val SYNC_NOW_ROW = "sync_now_row"
        const val DEVICES_SECTION = "sync_devices_section"
        const val DEVICES_UPDATE_WARNING = "sync_devices_update_warning"
        const val DEVICES_LEGACY_NOTICE = "sync_devices_legacy_notice"
        const val DEVICES_ERROR = "sync_devices_error"
        const val DEVICES_STALE_NOTICE = "sync_devices_stale_notice"
        const val DEVICES_RETRY = "sync_devices_retry"

        fun deviceRow(deviceId: String) = "sync_device_row_${slug(deviceId)}"

        fun deviceStatus(deviceId: String) = "sync_device_status_${slug(deviceId)}"

        fun deviceDelete(deviceId: String) = "sync_device_delete_${slug(deviceId)}"
    }

    // ─── Refresh ─────────────────────────────────────────────────────────────

    /**
     * The pull-to-refresh indicator.
     *
     * One tag for every screen that offers the gesture: the indicator is the
     * same node everywhere, so a flow that pulls one screen down asserts on
     * the same thing it would assert on for any other.
     */
    const val REFRESH_INDICATOR = "refresh_indicator"

    /**
     * The host that shows the refresh report.
     *
     * The tag is on the host rather than on the report's text, because the
     * text is user-facing copy that changes with the feature and is
     * translated on this device — a flow that matched the words would rot.
     */
    const val REFRESH_NOTIFICATION_HOST = "refresh_notification_host"

    // ─── Dialog ──────────────────────────────────────────────────────────────

    /**
     * Dialog buttons shared across `ConfirmActionDialog`, `TaskEditorDiscardDialog`,
     * and other AlertDialog-based components.
     */
    object Dialog {
        /** Positive / destructive confirmation ("Delete", "Discard", "OK"). */
        const val CONFIRM = "dialog_confirm"

        /** Cancel / dismiss ("Cancel", "Keep editing"). */
        const val DISMISS = "dialog_dismiss"

        /** The title of a dialog (e.g. "Discard changes?", "Delete view?"). */
        fun title(key: String) = "dialog_title_${slug(key)}"
    }

    /**
     * App-owned date-picker sheet buttons (the Material3 DatePicker has no testTags
     * on its internal day cells or navigation controls).
     */
    object DatePicker {
        const val OK = "dialog_date_picker_ok"
        const val CANCEL = "dialog_date_picker_cancel"
        const val CLEAR = "dialog_date_picker_clear"

        /**
         * The sheet's "Today" chip — the app's own shortcut to the current date.
         *
         * The Material3 day grid offers no handle a test can hold: a day cell
         * carries only the library's date description, and the grid composes the
         * cells that fit on screen, so a flow that reads a day out of that
         * description depends on the device's language and on the screen's
         * height. The chip is app-owned and always on top of the sheet, so a flow
         * that wants "today" taps this and gets the same date the grid would give.
         */
        const val TODAY = "dialog_date_picker_today"

        /**
         * The sheet body itself, as opposed to its action row.
         *
         * The OK/CANCEL/CLEAR tags sit at the bottom of a scrolling column and can
         * be below the fold on a phone, so they prove nothing about whether the
         * picker opened. This tag marks the body, which is what a flow wants to
         * assert first. (The "Select date" heading is Material3's own and carries
         * no app testTag.)
         */
        const val SHEET = "dialog_date_picker_sheet"
    }

    /**
     * The multi-date picker sheet — the one that lets the user pick several days
     * for one piece of work.
     *
     * Its day cells are tagged by ISO local date, the same way the calendar's
     * month grid is, so a flow that knows a date can address the day without
     * knowing the grid's position.
     */
    object MultiDatePicker {
        const val OK = "multi_date_picker_ok"
        const val CANCEL = "multi_date_picker_cancel"
        const val CLEAR = "multi_date_picker_clear"

        /** The month title ("Октябрь 2026"). */
        const val MONTH_TITLE = "multi_date_picker_month_title"

        /** The counter of the selected days ("Выбрано: 3"). */
        const val COUNTER = "multi_date_picker_counter"

        /** The button that pages to the previous month. */
        const val PREV_MONTH = "multi_date_picker_prev_month"

        /** The button that pages to the next month. */
        const val NEXT_MONTH = "multi_date_picker_next_month"

        /**
         * A day cell, tagged by ISO local date.
         * Format: `multi_date_picker_day_2026_09_15`.
         */
        fun day(isoDate: String) = "multi_date_picker_day_${isoDate.replace("-", "_")}"
    }

    /**
     * The series card on the task detail screen.
     *
     * The card is what tells the user that the task on screen is one occurrence
     * of a series, and its two buttons are the only way to reach the other
     * occurrences' shared settings or to archive the whole series.
     */
    object TaskSeries {
        /** The row of one occurrence. Tapping it opens that occurrence. */
        const val MEMBER = "task_series_member"

        /** Copies the time and the pin of this occurrence to the others. */
        const val APPLY_TO_ALL = "task_series_apply_to_all"

        /** Archives every occurrence of the series. */
        const val DELETE = "task_series_delete"

        /** The button that takes this occurrence out of the series. */
        const val DETACH = "task_series_detach"

        /** The mark that says the row is one date of a series. */
        const val MARKER = "task_series_marker"
    }

    // ─── Editor Overflow menu ─────────────────────────────────────────────

    /**
     * Actions in the task detail / task editor overflow menu (three-dot menu).
     * These are distinct from [TaskContextMenuSheet] which is the long-press bottom sheet.
     */
    object EditorOverflow {
        const val ARCHIVE = "overflow_archive"
        const val DELETE = "overflow_delete"
        const val RESTORE = "overflow_restore"
        const val PIN = "overflow_pin"
        const val UNPIN = "overflow_unpin"
    }

    // ─── Time tracking ─────────────────────────────────────────────────────

    /**
     * Start/stop chip of the time-tracking section on the task detail screen.
     *
     * These two were added, removed and are now back, and the round trip is the
     * point worth keeping in mind. They were added for a desktop carrier that a
     * reachability probe then ruled out, and removed as "tags for a control
     * nothing can reach". The ruling-out turned out to be wrong: the section was
     * absent on desktop because the two platform graphs had diverged onto
     * different screens, not because the feature was Android-only. So the tags
     * were not pre-paid debt — they were the one thing that *would* have caught
     * it, sitting unused while a whole feature was missing from a platform.
     *
     * They carry distinct values because the chip swaps between the two states;
     * one shared tag would make "the chip is still Start after a click" the only
     * thing a test could assert.
     */
    object TimeTracking {
        const val START = "time_tracking_start"
        const val STOP = "time_tracking_stop"

        /**
         * The header of the time-tracking section — the toggle that opens and
         * closes it.
         *
         * The tag is on the header and not on the card: the header is the only
         * target of the section, so a flow that wants to open it has to be able
         * to address the thing that opens it.
         */
        const val SECTION = "time_tracking_section"

        /**
         * The refusal text, rendered in place of the chip when a write failed.
         *
         * Tagged because "the click was refused and said so" is the only thing a
         * desktop carrier can assert for `TASK-TIME-01` under the anonymous
         * harness session — `startEntry` cannot succeed there, and until the
         * failure was a state the test could see, a click that did nothing and a
         * click that was never wired were the same observation.
         */
        const val ERROR = "time_tracking_error"
    }

    // ─── Task logbook ─────────────────────────────────────────────────────

    /**
     * The logbook section on the task detail screen — the notes attached to the task,
     * together with its time entries.
     *
     * Tagged as a whole, not only its rows: a flow has to be able to wait for the
     * section to be on screen before it can address anything inside it.
     */
    const val LOGBOOK_SECTION = "logbook_section"

    /**
     * The logbook's empty state — the card that says the task has no notes yet.
     *
     * Tagged because "the logbook is empty" is the state a note has to *not* change:
     * a note that only exists after the user saves anything is what this tag makes
     * observable.
     */
    const val LOGBOOK_EMPTY = "logbook_empty"

    /** The line the logbook shows when it has neither notes nor time entries. */
    const val LOGBOOK_EMPTY_HINT = "logbook_empty_hint"

    /** The "+" button that opens the note editor with the task already attached. */
    const val LOGBOOK_ADD_NOTE_BUTTON = "logbook_add_note_button"

    /**
     * Dynamic tag of the form `logbook_note_by_title_<slug>` — a note row in the
     * logbook of a task, keyed by the visible title.
     *
     * Keyed by the title because the row's id is a generated ULID that a flow never
     * learns; the title is what the user sees.
     */
    fun logbookNoteByTitle(title: String) = "logbook_note_by_title_${slug(title)}"

    // ─── Long-press context menu sheet ─────────────────────────────────────

    /**
     * Dynamic tag of the form `task_action_<slug>` — a row in the long-press
     * bottom sheet ([TaskContextMenuSheet]).
     *
     * Actions are sourced from the [TaskAction] domain enum so that the sheet
     * and the editor overflow menu share a single identifier namespace.
     */
    fun taskAction(action: String) = "task_action_${slug(action)}"

    // ─── Snackbar / transient UI ───────────────────────────────────────────

    /**
     * The action button of a transient snackbar ("Undo", and whatever a feature
     * puts in [Notification.Undo.actionLabel]).
     *
     * The button used to be reachable only by its label, and the label is
     * translated — `tasks/06-delete-undo.yaml` waited for `text: "Undo"` and
     * could not pass on this project's Russian-locale device. A flow must never
     * have to know what a user sees in order to tap a button.
     *
     * Applied by [TaggedSnackbarHost] rather than by `NotificationHost`, because
     * Material3's own `SnackbarHost` renders the action internally and gives no
     * slot to tag it.
     */
    const val SNACKBAR_ACTION = "snackbar_action"

    /**
     * The snackbar's message.
     *
     * The copy is the translator's, so a flow that waits for "Backup created"
     * waits forever on a Russian device. This tag says "a snackbar was shown"
     * without saying what it said — the same reason [SNACKBAR_ACTION] exists.
     *
     * Applied by [TaggedSnackbarHost].
     */
    const val SNACKBAR_MESSAGE = "snackbar_message"

    // ─── Notification hosts ─────────────────────────────────────────────────
    //
    // These tag the invisible container a screen parks transient ResultDialogs in.
    // They are not clickable and carry no visible text; the tag exists so a test
    // can assert a dialog was (or was not) shown without matching its copy.

    const val PROJECTS_NOTIFICATION_HOST = "projects_notification_host"
    const val CHAT_NOTIFICATION_HOST = "chat_notification_host"
    const val ARCHIVE_NOTIFICATION_HOST = "archive_notification_host"

    // ─── Agent activity ─────────────────────────────────────────────────────
    //
    // The cards that show what an agent did. Shared by the built-in chat and the
    // external-agent screen, so a tag here names a thing both screens draw.

    const val AGENT_PLAN_CARD = "agent_plan_card"

    // ─── External agent ─────────────────────────────────────────────────────
    //
    // The screen that hosts a third-party agent. The command tag matters more
    // than it looks: the command is what the application is about to run, and a
    // test that asserts it is on screen is a test that the reader can see it too.

    const val ACP_SCREEN = "acp_screen"
    const val ACP_MESSAGES = "acp_messages"
    const val ACP_AGENT_LIST = "acp_agent_list"
    const val ACP_AGENT_COMMAND = "acp_agent_command"
    const val ACP_BACK_BUTTON = "acp_back_button"
    const val ACP_CONNECT_BUTTON = "acp_connect_button"
    const val ACP_DISCONNECT_BUTTON = "acp_disconnect_button"
    const val ACP_CONNECTING = "acp_connecting"
    const val ACP_CONNECTION_STATUS = "acp_connection_status"
    const val ACP_CONNECTION_ERROR = "acp_connection_error"
    const val ACP_NO_TOOL_ACCESS_WARNING = "acp_no_tool_access_warning"
    const val ACP_PERMISSION_SHEET = "acp_permission_sheet"
    const val ACP_PERMISSION_ALLOW = "acp_permission_allow"
    const val ACP_PERMISSION_DENY = "acp_permission_deny"
    const val ACP_CANCEL_BUTTON = "acp_cancel_button"
    const val ACP_TURN_FAILED = "acp_turn_failed"
    const val ACP_TURN_CANCELLED = "acp_turn_cancelled"
    const val ACP_NOTIFICATION_HOST = "acp_notification_host"

    const val ACP_AGENT_CHIP_PREFIX = "acp_agent_chip_"

    /** The chip that selects one agent of the registry. */
    fun acpAgentChip(agentId: String) = "${ACP_AGENT_CHIP_PREFIX}${slug(agentId)}"

    // ─── Backup ─────────────────────────────────────────────────────────────
    const val BACKUP_TOP_BAR_BACK = "backup_top_bar_back"
    const val BACKUP_CREATE_BUTTON = "backup_create_button"
    const val BACKUP_RESTORE_BUTTON = "backup_restore_button"
    const val BACKUP_EXPORT_SETTINGS = "backup_export_settings"
    const val BACKUP_IMPORT_SETTINGS = "backup_import_settings"

    /** The button that asks the cloud for its archives. */
    const val BACKUP_LOAD_REMOTE_BUTTON = "backup_load_remote_button"

    /**
     * The button that lets this device push backups without a person.
     *
     * It opens the password dialog, and a dialog that nothing can reach is a
     * dialog nobody tests.
     */
    const val BACKUP_AUTHORIZE_SCHEDULED_BUTTON = "backup_authorize_scheduled_button"

    /** The prefix of the "Restore" button of one archive in the cloud. */
    const val BACKUP_RESTORE_FROM_CLOUD_PREFIX = "backup_restore_from_cloud_"

    /** The restore button of the archive with this [ref]. */
    fun backupRestoreFromCloud(ref: String) = "${BACKUP_RESTORE_FROM_CLOUD_PREFIX}${slug(ref)}"

    /** The field the archive's password is typed into. */
    const val BACKUP_PASSWORD_FIELD = "backup_password_field"

    /** The button that hands the typed password over. */
    const val BACKUP_PASSWORD_CONFIRM = "backup_password_confirm"

    /**
     * The button that pushes one archive to the cloud.
     *
     * It opens the password dialog, and a dialog that nothing can reach is a
     * dialog nobody tests. The tag is the same for every archive on purpose: the
     * flow needs *a* push button to open the dialog, not a specific archive —
     * and a per-archive tag would have to name a file whose name carries the
     * moment it was made.
     */
    const val BACKUP_PUSH_BUTTON = "backup_push"

    /**
     * The two modes of a restore, and the button that confirms the choice.
     *
     * The mode is the choice the person makes about the rows the account
     * already holds, and it is a dialog of its own: a flow that cannot reach
     * the choice cannot test it.
     */
    const val BACKUP_RESTORE_MODE_REPLACE = "backup_restore_mode_replace"

    const val BACKUP_RESTORE_MODE_KEEP = "backup_restore_mode_keep"

    const val BACKUP_RESTORE_MODE_CONFIRM = "backup_restore_mode_confirm"

    /** The card that says what the last restore did. */
    const val BACKUP_RESTORE_REPORT = "backup_restore_report"

    /** The restore action of one archive in the list. */
    const val BACKUP_RESTORE_ITEM_PREFIX = "backup_restore_item_"

    fun backupRestoreItem(id: String) = "${BACKUP_RESTORE_ITEM_PREFIX}${slug(id)}"

    // ─── Profile ────────────────────────────────────────────────────────────
    const val PROFILE_CREATE_BUTTON = "profile_create_button"
    const val PROFILE_CREATE_NAME_INPUT = "profile_create_name_input"
    const val PROFILE_ITEM_PREFIX = "profile_item_"

    fun profileItem(name: String) = "${PROFILE_ITEM_PREFIX}${slug(name)}"

    // ─── AI ─────────────────────────────────────────────────────────────────
    fun genUi(name: String) = "genui_${slug(name)}"

    /** The message field of the AI chat screen. */
    const val CHAT_INPUT = "chat_input"

    /**
     * The message list of the AI chat screen.
     *
     * A list, not a message: the follow-the-tail policy is a property of the scroll
     * container, so a test about it has to address the container itself. Which messages
     * are on screen is asked of their text, not of this tag.
     */
    const val CHAT_MESSAGES = "chat_messages"

    // ─── Calendar ──────────────────────────────────────────────────────────

    /**
     * A day cell in the calendar month grid, tagged by ISO local date.
     * Format: `calendar_day_2026_09_15`.
     */
    fun calendarDay(isoDate: String) = "calendar_day_${isoDate.replace("-", "_")}"

    /**
     * A weekday column header in the calendar month grid (Mon, Tue, …, Sun).
     * Static constants for the variants used in Maestro flows.
     */
    const val CALENDAR_WEEKDAY_MON = "calendar_weekday_mon"
    const val CALENDAR_WEEKDAY_SUN = "calendar_weekday_sun"

    fun calendarWeekdayHeader(label: String) = "calendar_weekday_${label.lowercase()}"

    /** The clickable trigger Row that opens the CalendarViewMode dropdown. */
    const val CALENDAR_VIEW_MODE_TRIGGER = "calendar_view_mode_trigger"

    /**
     * The view-mode the calendar is in, as a tag on the label of the trigger.
     *
     * The trigger shows the current mode as the app's own string ("Day",
     * "Week"), so a flow that asserted that string asserted the app's copy.
     * The dropdown items cannot stand in for it either: they exist only while
     * the dropdown is expanded, so they never say which mode is selected.
     */
    fun calendarViewModeSelected(mode: String) = "calendar_view_mode_selected_${mode.lowercase()}"

    /**
     * The title of the period the calendar is showing ("October 2026").
     *
     * The wording of the title is the app's — it may be reworded, translated or
     * reformatted without the calendar being wrong. Tagging the node lets a
     * flow assert that the calendar named the period at all, without pinning
     * the app to a sentence.
     */
    const val CALENDAR_MONTH_TITLE = "calendar_month_title"

    /**
     * The bar's control strip: the view-mode trigger, the mini-calendar toggle,
     * the month pager and "Today".
     *
     * One tag on the strip so a layout test can say where the strip sits — that
     * it ends at the bar's right edge on a wide window, and that it stays inside
     * the window at a phone width — without addressing the individual controls.
     * The strip does not scroll: it is laid out at the size of its controls and
     * the bar around it is what gives way, so "where it sits" is a claim about
     * the bar's layout and not about any one button. No Maestro flow uses this
     * tag today; it exists for [CalendarTopBarNarrowTest] and is in the
     * catalogue so a flow that needs it can be written against a documented id.
     */
    const val CALENDAR_CONTROLS = "calendar_controls"

    /**
     * The control that brings the calendar back to today's period.
     *
     * The label is the app's word ("Today"); a test that measured the label's
     * node by its words would pin the app to that word, and the tag lets a
     * layout test measure the control that the word used to be — the one that
     * wrapped one letter per line at 360 dp. No flow taps it today; a flow that
     * does should use this id rather than the word.
     */
    const val CALENDAR_TODAY = "calendar_today"

    /**
     * A day cell of the calendar's day grid — the cell that holds one day.
     *
     * The month grid names its cells by date ([calendarDay]); the day grid has
     * no such naming, so the cell itself is what a flow can address. The day a
     * cell holds is tagged by date on the number inside it.
     */
    const val CALENDAR_DAY_CELL = "calendar_day_cell"

    /**
     * A task marker in a compact cell — the status-coloured dot used where a
     * title chip cannot show a readable title. A layout test measures this node's
     * bounds against the day column to prove the marker does not spill into the
     * neighbouring day.
     */
    const val CALENDAR_ALL_DAY_MARKER = "calendar_all_day_marker"

    /**
     * One day's all-day cell in the time grid. A layout test measures it: the
     * single-day view caps its height and scrolls, so the node's bounds are the
     * only place that says the cap held.
     */
    const val CALENDAR_ALL_DAY_CELL = "calendar_all_day_cell"

    /**
     * The now-line of the time grid — the line that says where "now" is.
     *
     * A test measures it: the line's position is the current hour and minute,
     * and its colour is the palette's dedicated now-indicator role. Both are
     * claims about pixels, so the node has to be addressable.
     */
    const val CALENDAR_NOW_LINE = "calendar_now_line"

    /**
     * The hour grid of the time grid — the scrolling column of hour rows.
     *
     * A layout test measures the rows against it: the current-hour scroll
     * puts a row at the top of this column, and that is the only place a
     * "scrolled to 09:00" claim can be checked.
     */
    const val CALENDAR_HOUR_GRID = "calendar_hour_grid"

    /**
     * One hour row of the time grid, tagged by the hour it stands for.
     *
     * Format: `calendar_hour_09`.
     */
    fun calendarHourRow(hour: Int) = "calendar_hour_${hour.toString().padStart(2, '0')}"

    /**
     * One day column of an hour row, tagged by the hour it stands for and by
     * its index among the days of that row.
     *
     * Format: `calendar_hour_column_09_00`.
     *
     * A layout test measures it: the now-line is drawn over the day columns,
     * and the only way to say that the line did not take their width is to
     * measure the columns of the hour the line is in against the columns of
     * the hours around it.
     */
    fun calendarHourColumn(
        hour: Int,
        column: Int,
    ) = "calendar_hour_column_${hour.toString().padStart(2, '0')}_${column.toString().padStart(2, '0')}"

    /**
     * The month grid — the whole grid, header and days.
     *
     * A layout test measures the selection bar against it: the bar belongs
     * under the grid, not beside it.
     */
    const val CALENDAR_MONTH_GRID = "calendar_month_grid"

    /**
     * The mini calendar's close control.
     *
     * The panel's only way out besides picking a date, so a layout test
     * measures that it is still a full-size target after the panel became
     * width-aware.
     */
    const val CALENDAR_MINI_CLOSE = "calendar_mini_close"

    /**
     * The control that opens the mini calendar.
     *
     * The panel is the one thing the calendar bar opens that is not a
     * navigation, so it needs a handle of its own: a flow that wants to
     * look at the panel has to be able to open it without naming the icon.
     */
    const val CALENDAR_MINI_TOGGLE = "calendar_mini_toggle"

    /**
     * The layer between the calendar and the mini calendar on a narrow window.
     *
     * It is what says "the panel is over the calendar", and a tap on it
     * closes the panel.
     */
    const val CALENDAR_MINI_SCRIM = "calendar_mini_scrim"

    /**
     * The mini calendar's panel — the box the day cells live in.
     *
     * A test that asks whether a cell escapes the panel needs the panel's
     * own bounds, and the window's bounds cannot say it: a cell may be
     * inside the window and outside the panel.
     */
    const val CALENDAR_MINI_PANEL = "calendar_mini_panel"

    /**
     * The scrollable matrix of the mini calendar — the weekday labels and the
     * date grid in one scrolling column.
     *
     * On a window too narrow for seven 48 dp columns the matrix is wider
     * than the panel, and this is what it is scrolled with. A test that has
     * to reach the last date of a week scrolls this node and not the panel:
     * the panel is the frame, the matrix is the thing that moves.
     */
    const val CALENDAR_MINI_SCROLL = "calendar_mini_scroll"

    /**
     * A weekday label of the mini calendar — Mo, Tu, … — by its label.
     *
     * Its own id, apart from the month grid's [calendarWeekdayHeader]: the two
     * grids are on screen at the same time when the panel is open, and a tag
     * both of them carry addresses two nodes and says nothing.
     */
    fun calendarMiniWeekday(label: String) = "calendar_mini_weekday_${label.lowercase()}"

    /**
     * A day cell of the mini calendar, tagged by ISO local date.
     *
     * A different grid from the month grid's [calendarDay], so it has its own
     * id: a test that addresses "the date" means the one in the panel.
     */
    fun calendarMiniDay(isoDate: String) = "calendar_mini_day_${isoDate.replace("-", "_")}"

    /**
     * The bar that appears while the calendar picks days for one task.
     *
     * Its two buttons are the only way out of the selection mode: one creates
     * the task on the picked days, the other drops the picking.
     */
    object Calendar {
        /** The bar itself. */
        const val SELECTION_BAR = "calendar_selection_bar"

        /** Creates one task on the picked days. */
        const val CREATE_ON_SELECTED = "calendar_create_on_selected"

        /** Drops the picking and leaves the mode. */
        const val CANCEL_SELECTION = "calendar_cancel_selection"
    }

    // ─── Attachments (URL sheet) ──────────────────────────────────────────────
    //
    // Used in Maestro/flows/attachments/ — the URL attachment bottom sheet
    // that appears when adding a URL to a task.

    const val ATTACHMENTS_ADD_URL_BUTTON = "attachments_add_url_button"

    /**
     * The row in the task detail that opens the attachments sheet.
     *
     * The sheet's own file-picker button used to carry this id, which made the id
     * name two different things: the thing that opens the manager and the thing
     * inside the manager that picks a file. Only the row is reachable from the
     * task, so only the row keeps the id the flows look for.
     */
    const val ATTACHMENTS_ADD_FILE_ROW = "attachments_add_file_row"

    /** The sheet's file-picker button — inside the sheet, not on the task. */
    const val ATTACHMENTS_PICK_FILE_BUTTON = "attachments_pick_file_button"
    const val ATTACHMENTS_URL_INPUT = "attachments_url_input"
    const val ATTACHMENTS_TITLE_INPUT = "attachments_title_input"

    // ─── Statistics / Health drill-down ──────────────────────────────────

    /**
     * Health bucket card in the Statistics Health tab.
     * The health tab shows OVERDUE, BLOCKED, and STAGNANT as clickable StatCards
     * that drill down into the corresponding agenda view.
     */
    const val HEALTH_BUCKET_OVERDUE = "health_bucket_overdue"
    const val HEALTH_BUCKET_BLOCKED = "health_bucket_blocked"
    const val HEALTH_BUCKET_STAGNANT = "health_bucket_stagnant"

    /** Icon button in the Statistics screen header that opens the Saved Views agenda list. */
    const val STATISTICS_OPEN_SAVED_VIEWS = "statistics_open_saved_views"

    /**
     * Tabs of the Statistics screen.
     *
     * The health bucket cards live on the Health tab, and the screen opens on
     * Tasks — so a flow that opens Statistics and waits for a bucket without
     * selecting the tab waits for something that is on the next tab. The tabs
     * carry stable ids for that reason; a text selector would be a different
     * thing to break in every language the app ships.
     */
    const val STATISTICS_TAB_TASKS = "statistics_tab_tasks"
    const val STATISTICS_TAB_TIME = "statistics_tab_time"
    const val STATISTICS_TAB_HEALTH = "statistics_tab_health"

    /**
     * One attention item on the Statistics Health tab.
     *
     * The item's key is its identity — `task:<id>` or `project:<id>` — so the tag
     * names the item rather than its position, which is what a test needs when it
     * asserts that a *particular* item is gone.
     */
    fun attentionNudge(key: String) = "attention_nudge_${slug(key)}"

    /** The button that sets one attention item aside for now. */
    fun attentionNudgeDismiss(key: String) = "attention_nudge_dismiss_${slug(key)}"

    /** The line that says how many attention items the list did not show. */
    const val ATTENTION_NUDGES_MORE = "attention_nudges_more"

    // ─── The command palette (Desktop) ───────────────────────────────────────

    /** The palette itself — the overlay that draws over the screen. */
    const val COMMAND_PALETTE = "command_palette"

    /** The field the palette searches in. */
    const val COMMAND_PALETTE_SEARCH = "command_palette_search"

    /** The palette's empty state — no command matches the query. */
    const val COMMAND_PALETTE_EMPTY = "command_palette_empty"

    /**
     * One row of the palette.
     *
     * The tag names the *command*, not its position: the rows move as the query
     * changes, and a test that asserts on the third row would be asserting on
     * the ranking rather than on the command.
     */
    fun commandPaletteRow(commandId: String) = "command_palette_row_${slug(commandId)}"
}

/**
 * Normalizes a dynamic tag fragment so it is usable both as a Compose
 * `Modifier.testTag` and as an external UI-automation selector (Maestro `id:`,
 * UIAutomator `resource-id`).
 *
 * Rules: lowercase, collapse every run of non-alphanumeric characters into a
 * single `_`, trim separators from both ends. `isLetterOrDigit` is
 * Unicode-aware, so non-Latin titles stay addressable rather than collapsing to
 * an empty tag.
 *
 * ASCII-only test *data* remains the project default — see
 * `.agents/skills/singularity-todo-maestro-flows/SKILL.md`. This function is the
 * safety net, not an invitation to type Cyrillic into flows.
 */
internal fun slug(input: String): String =
    buildString {
        var pendingSeparator = false
        input.trim().lowercase().forEach { char ->
            if (char.isLetterOrDigit()) {
                if (pendingSeparator && isNotEmpty()) {
                    append('_')
                }
                append(char)
                pendingSeparator = false
            } else {
                pendingSeparator = true
            }
        }
        // Trim leading and trailing separators (runs of non-alphanumeric chars at either end).
        while (isNotEmpty() && last().let { !it.isLetterOrDigit() }) {
            deleteCharAt(lastIndex)
        }
        while (isNotEmpty() && first().let { !it.isLetterOrDigit() }) {
            deleteCharAt(0)
        }
        if (isEmpty()) append("untitled")
    }
