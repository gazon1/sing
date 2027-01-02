# Maestro TestTag Catalogue

The **Static constants** and **Dynamic functions** tables below are generated from
`shared/src/commonMain/kotlin/com/singularity/todo/core/ui/TestTags.kt`. They sit
between two marker lines (`GENERATED:BEGIN` / `GENERATED:END`, each alone on its
own line) and are verified by
`TestTagsCatalogJvmTest.generated section of TAGS md matches TestTags`.
Regenerate them with:

```bash
./gradlew :shared:jvmTest -PupdateGoldens=true
```

Everything outside the markers is hand-maintained — including the
"Missing testTags" list, which is *not* machine-checked.

Every `id:` used in a Maestro flow must come from this catalogue or a dynamic
function listed below. Do NOT use raw strings in flows: that is enforced by
`TestTagsCatalogJvmTest.no raw testTag strings outside TestTags and test sources`.

Dynamic functions expand at runtime. Example: `TestTags.navTab("Today")` produces
`nav_tab_today`. The slug algorithm (`slug()`) lowercases and replaces runs of
non-alphanumeric characters with `_`.

<!-- GENERATED:BEGIN -->
## Static constants

### Auth

| Constant | Value | Where |
|---|---|---|
| `AUTH_ACCOUNT_EMAIL` | `auth_account_email` | |
| `AUTH_ATTACH_ACCOUNT_BUTTON` | `auth_attach_account_button` | |
| `AUTH_ATTACH_BACK_BUTTON` | `auth_attach_back_button` | |
| `AUTH_ATTACH_DISCARD_BUTTON` | `auth_attach_discard_button` | |
| `AUTH_ATTACH_DISPOSITION_HINT` | `auth_attach_disposition_hint` | |
| `AUTH_ATTACH_EMAIL_INPUT` | `auth_attach_email_input` | |
| `AUTH_ATTACH_KEEP_BUTTON` | `auth_attach_keep_button` | |
| `AUTH_ATTACH_PASSWORD_INPUT` | `auth_attach_password_input` | |
| `AUTH_ATTACH_SUBMIT_BUTTON` | `auth_attach_submit_button` | |
| `AUTH_BACK_BUTTON` | `auth_back_button` | |
| `AUTH_CONFIRMATION_EMAIL` | `auth_confirmation_email` | |
| `AUTH_CONFIRMATION_HEADLINE` | `auth_confirmation_headline` | |
| `AUTH_CONTINUE_OFFLINE_BUTTON` | `auth_continue_offline_button` | |
| `AUTH_EMAIL_INPUT` | `auth_email_input` | |
| `AUTH_ERROR_TEXT` | `auth_error_text` | |
| `AUTH_LOADING` | `auth_loading` | |
| `AUTH_MAGIC_RESEND_BUTTON` | `auth_magic_resend_button` | |
| `AUTH_PASSWORD_INPUT` | `auth_password_input` | |
| `AUTH_RESEND_BUTTON` | `auth_resend_button` | |
| `AUTH_SAVE_SERVER_BUTTON` | `auth_save_server_button` | |
| `AUTH_SERVER_INGRESS_URL_INPUT` | `auth_server_ingress_url_input` | |
| `AUTH_SERVER_KEY_INPUT` | `auth_server_key_input` | |
| `AUTH_SERVER_URL_INPUT` | `auth_server_url_input` | |
| `AUTH_SIGN_IN_BUTTON` | `auth_sign_in_button` | |
| `AUTH_SIGN_OUT_BUTTON` | `auth_sign_out_button` | |
| `AUTH_TOGGLE_MODE_BUTTON` | `auth_toggle_mode_button` | |

### Navigation

| Constant | Value | Where |
|---|---|---|
| `MENU_AI_CHAT` | `menu_aichat` | |
| `MENU_AI_USAGE` | `menu_ai_usage` | |
| `MENU_ALL_PROJECTS` | `menu_all_projects` | |
| `MENU_ARCHIVE` | `menu_archive` | |
| `MENU_ATTACH_ACCOUNT` | `menu_attach_account` | |
| `MENU_CALENDAR` | `menu_calendar` | |
| `MENU_NOTES` | `menu_notes` | |
| `MENU_POMODORO` | `menu_pomodoro` | |
| `MENU_PROFILES` | `menu_profiles` | |
| `MENU_PROJECTS_COLLAPSE` | `menu_projects_collapse` | |
| `MENU_PROJECTS_EXPAND` | `menu_projects_expand` | |
| `MENU_PROJECTS_HEADER` | `menu_projects_header` | |
| `MENU_PROJECTS_SECTION` | `menu_projects_section` | |
| `MENU_PROPOSALS` | `menu_proposals` | |
| `MENU_QUICK_SEARCH` | `menu_quick_search` | |
| `MENU_RECAPS` | `menu_recaps` | |
| `MENU_SEARCH` | `menu_search` | |
| `MENU_SETTINGS` | `menu_settings` | |
| `MENU_SHEET` | `menu_sheet` | |
| `MENU_STATISTICS` | `menu_statistics` | |
| `NAV_MENU_BUTTON` | `nav_menu_button` | |
| `TOP_BAR_BACK_BUTTON` | `top_bar_back_button` | |

### Tasks

| Constant | Value | Where |
|---|---|---|
| `CHECKLIST_ADD_BUTTON` | `checklist_add_button` | |
| `CHECKLIST_ADD_INPUT` | `checklist_add_input` | |
| `CHECKLIST_EMPTY_HINT` | `checklist_empty_hint` | |
| `CHECKLIST_INLINE_ADD_BUTTON` | `checklist_inline_add_button` | |
| `CHECKLIST_INLINE_ADD_INPUT` | `checklist_inline_add_input` | |
| `CHECKLIST_SHEET` | `checklist_sheet` | |
| `CHECKLIST_SHOW_ALL` | `checklist_show_all` | |
| `FIRST_RUN_SECTION` | `first_run_section` | |
| `LOGBOOK_ADD_NOTE_BUTTON` | `logbook_add_note_button` | |
| `LOGBOOK_EMPTY` | `logbook_empty` | |
| `LOGBOOK_EMPTY_HINT` | `logbook_empty_hint` | |
| `LOGBOOK_SECTION` | `logbook_section` | |
| `PRIORITY_OPTION_HIGH` | `priority_option_high` | |
| `PRIORITY_OPTION_LOW` | `priority_option_low` | |
| `PRIORITY_OPTION_MEDIUM` | `priority_option_medium` | |
| `PRIORITY_OPTION_NONE` | `priority_option_none` | |
| `PRIORITY_OPTION_URGENT` | `priority_option_urgent` | |
| `RECURRENCE_ENDS_NEVER` | `recurrence_ends_never` | |
| `RECURRENCE_ENDS_ON_DATE` | `recurrence_ends_on_date` | |
| `RECURRENCE_END_DATE_VALUE` | `recurrence_end_date_value` | |
| `RECURRENCE_OPTION_DAILY` | `recurrence_option_daily` | |
| `RECURRENCE_OPTION_DAY_OF_MONTH` | `recurrence_option_day_of_month` | |
| `RECURRENCE_OPTION_MONTHLY` | `recurrence_option_monthly` | |
| `RECURRENCE_OPTION_NONE` | `recurrence_option_none` | |
| `RECURRENCE_OPTION_SPECIFIC_WEEKDAYS` | `recurrence_option_specific_weekdays` | |
| `RECURRENCE_OPTION_WEEKLY` | `recurrence_option_weekly` | |
| `RECURRENCE_OPTION_YEARLY` | `recurrence_option_yearly` | |
| `RECURRENCE_OPTION_YEARLY_ON_DATE` | `recurrence_option_yearly_on_date` | |
| `RECURRENCE_PICKER_PREVIEW` | `recurrence_picker_preview` | |
| `SHEET_CONFIRM` | `sheet_confirm` | |
| `SUBTASKS_EMPTY_HINT` | `subtasks_empty_hint` | |
| `SUBTASKS_SECTION` | `subtasks_section` | |
| `SUBTASKS_SHOW_ALL` | `subtasks_show_all` | |
| `SUBTASK_ADD_BUTTON` | `subtask_add_button` | |
| `SUBTASK_ADD_INPUT` | `subtask_add_input` | |
| `TASKS_FAB` | `tasks_fab` | |
| `TASKS_LIST` | `tasks_list` | |
| `TASK_CARD_ACTION_DELETE` | `task_card_action_delete` | |
| `TASK_CARD_ACTION_PIN` | `task_card_action_pin` | |
| `TASK_CARD_DELETE_BUTTON` | `task_card_delete_button` | |
| `TASK_CARD_PIN_BUTTON` | `task_card_pin_button` | |
| `TASK_CHECKLIST_SECTION` | `task_checklist_section` | |
| `TASK_CONTEXT_MENU_ARCHIVE` | `task_action_archive` | |
| `TASK_CONTEXT_MENU_COMPLETE` | `task_action_mark_as_completed` | |
| `TASK_CONTEXT_MENU_OPEN` | `task_action_open` | |
| `TASK_CONTEXT_MENU_PIN` | `task_action_pin` | |
| `TASK_CONTEXT_MENU_SHEET` | `task_context_menu_sheet` | |
| `TASK_CREATE_DISCARD_PANEL` | `task_create_discard_panel` | |
| `TASK_CREATE_DISCARD_RETRY` | `task_create_discard_retry` | |
| `TASK_DETAIL_ADD_RELATED_TASK` | `task_detail_add_related_task` | |
| `TASK_DETAIL_BAR_TITLE` | `task_detail_bar_title` | |
| `TASK_DETAIL_COMPLETED_LABEL` | `task_detail_completed_label` | |
| `TASK_DETAIL_PROPOSALS_SECTION` | `task_detail_proposals_section` | |
| `TASK_DETAIL_RELATED_TASKS_SECTION` | `task_detail_related_tasks_section` | |
| `TASK_DETAIL_SAVED_INDICATOR` | `task_detail_saved_indicator` | |
| `TASK_DETAIL_SECTION_ICON` | `task_detail_section_icon` | |
| `TASK_EDITOR_AI_BUTTON` | `task_editor_ai_button` | |
| `TASK_EDITOR_ATTACHMENTS_ROW` | `task_editor_attachments_row` | |
| `TASK_EDITOR_CHECKLIST_ROW` | `task_editor_checklist_row` | |
| `TASK_EDITOR_DEADLINE_ROW` | `task_editor_deadline_row` | |
| `TASK_EDITOR_DEADLINE_ROW_LABEL` | `task_editor_deadline_row_label` | |
| `TASK_EDITOR_DEADLINE_ROW_PLACEHOLDER` | `task_editor_deadline_row_placeholder` | |
| `TASK_EDITOR_DESCRIPTION_INPUT` | `task_editor_description_input` | |
| `TASK_EDITOR_DUE_DATE_ROW_LABEL` | `task_editor_due_date_row_label` | |
| `TASK_EDITOR_DUE_DATE_ROW_PLACEHOLDER` | `task_editor_due_date_row_placeholder` | |
| `TASK_EDITOR_DUE_DATE_ROW_SOMEDAY` | `task_editor_due_date_row_someday` | |
| `TASK_EDITOR_DUE_ROW` | `task_editor_due_row` | |
| `TASK_EDITOR_ESTIMATE_ROW` | `task_editor_estimate_row` | |
| `TASK_EDITOR_MORE_MENU` | `task_editor_more_menu` | |
| `TASK_EDITOR_MORE_PARAMETERS_ROW` | `task_editor_more_parameters_row` | |
| `TASK_EDITOR_MORE_PARAMETERS_SHEET` | `task_editor_more_parameters_sheet` | |
| `TASK_EDITOR_PIN_ROW` | `task_editor_pin_row` | |
| `TASK_EDITOR_PRIORITY_ROW` | `task_editor_priority_row` | |
| `TASK_EDITOR_PROJECT_ROW` | `task_editor_project_row` | |
| `TASK_EDITOR_RECURRENCE_LABEL` | `task_editor_recurrence_label` | |
| `TASK_EDITOR_RECURRENCE_ROW` | `task_editor_recurrence_row` | |
| `TASK_EDITOR_REMINDER_ROW` | `task_editor_reminder_row` | |
| `TASK_EDITOR_REMINDER_ROW_LABEL` | `task_editor_reminder_row_label` | |
| `TASK_EDITOR_REMINDER_ROW_PLACEHOLDER` | `task_editor_reminder_row_placeholder` | |
| `TASK_EDITOR_SAVE` | `task_editor_save` | |
| `TASK_EDITOR_SAVING` | `task_editor_saving` | |
| `TASK_EDITOR_START_DATE_ROW` | `task_editor_start_date_row` | |
| `TASK_EDITOR_TAGS_ROW` | `task_editor_tags_row` | |
| `TASK_EDITOR_TITLE_ERROR` | `task_editor_title_error` | |
| `TASK_EDITOR_TITLE_INPUT` | `task_editor_title_input` | |
| `TASK_EDITOR_WORKFLOW_STATE_ROW` | `task_editor_workflow_state_row` | |
| `TASK_RECURRENCE_TEXT` | `task_recurrence_text` | |
| `TASK_REMINDER_CANCEL` | `task_reminder_cancel` | |
| `TASK_REMINDER_CLEAR` | `task_reminder_clear` | |
| `TASK_REMINDER_CONFIRM` | `task_reminder_confirm` | |
| `TASK_REMINDER_NEEDS_DUE_DATE` | `task_reminder_needs_due_date` | |
| `TASK_REMINDER_NOTICE` | `task_reminder_notice` | |
| `TASK_REMINDER_OPTION_15_MIN` | `task_reminder_option_15_min` | |
| `TASK_REMINDER_OPTION_1_DAY` | `task_reminder_option_1_day` | |
| `TASK_REMINDER_OPTION_1_HOUR` | `task_reminder_option_1_hour` | |
| `TASK_REMINDER_PERMISSION_ACTION` | `task_reminder_permission_action` | |
| `TASK_REMINDER_SETTINGS_ACTION` | `task_reminder_settings_action` | |
| `TASK_REMINDER_SHEET` | `task_reminder_sheet` | |
| `TASK_REMINDER_UNKNOWN_OFFSET` | `task_reminder_unknown_offset` | |
| `TASK_SCHEDULING_ADD_TIME` | `task_scheduling_add_time` | |
| `TASK_SCHEDULING_CANCEL` | `task_scheduling_cancel` | |
| `TASK_SCHEDULING_CLEAR` | `task_scheduling_clear` | |
| `TASK_SCHEDULING_CLEAR_TIME` | `task_scheduling_clear_time` | |
| `TASK_SCHEDULING_CONFIRM` | `task_scheduling_confirm` | |
| `TASK_SCHEDULING_DATE_ROW` | `task_scheduling_date_row` | |
| `TASK_SCHEDULING_DEADLINE_ROW` | `task_scheduling_deadline_row` | |
| `TASK_SCHEDULING_MONTH_TITLE` | `task_scheduling_month_title` | |
| `TASK_SCHEDULING_NEXT_MONTH` | `task_scheduling_next_month` | |
| `TASK_SCHEDULING_PREV_MONTH` | `task_scheduling_prev_month` | |
| `TASK_SCHEDULING_SHEET` | `task_scheduling_sheet` | |
| `TASK_SCHEDULING_SOMEDAY_CHIP` | `task_scheduling_someday_chip` | |
| `TASK_SCHEDULING_TIME_INPUT` | `task_scheduling_time_input` | |
| `TASK_SCHEDULING_TIME_ROW` | `task_scheduling_time_row` | |
| `TASK_SCHEDULING_TODAY_CHIP` | `task_scheduling_today_chip` | |
| `TASK_SCHEDULING_TOMORROW_CHIP` | `task_scheduling_tomorrow_chip` | |
| `TimeTracking.ERROR` | `time_tracking_error` | |
| `TimeTracking.SECTION` | `time_tracking_section` | |
| `TimeTracking.START` | `time_tracking_start` | |
| `TimeTracking.STOP` | `time_tracking_stop` | |

### Agenda

| Constant | Value | Where |
|---|---|---|
| `AGENDA_GREETING` | `agenda_greeting` | |
| `AGENDA_GROUPING_DAY` | `agenda_grouping_day` | |
| `AGENDA_GROUPING_MONTH` | `agenda_grouping_month` | |
| `AGENDA_GROUPING_WEEK` | `agenda_grouping_week` | |
| `AGENDA_MERGE_SERIES_BUTTON` | `agenda_merge_series_button` | |
| `AGENDA_MULTI_DATE_BUTTON` | `agenda_multi_date_button` | |
| `AGENDA_OVERFLOW_BUTTON` | `agenda_overflow_button` | |
| `AGENDA_REGEX_PATTERN_INPUT` | `agenda_regex_pattern_input` | |
| `AGENDA_SAVED_VIEWS_BUTTON` | `agenda_saved_views_button` | |
| `AGENDA_SAVE_CURRENT_BUTTON` | `agenda_save_current_button` | |
| `AGENDA_TAG_MATCH_ALL` | `agenda_tag_match_all` | |
| `SAVED_AGENDA_ADD_SECTION_CONFIRM` | `saved_agenda_add_section_confirm` | |
| `SAVED_AGENDA_COPY_TO_PROFILE_SHEET` | `saved_agenda_copy_to_profile_sheet` | |
| `SAVED_AGENDA_CREATE_FAB` | `saved_agenda_create_fab` | |
| `SAVED_AGENDA_DELETE_BUTTON` | `saved_agenda_delete_button` | |
| `SAVED_AGENDA_EMPTY_TITLE` | `saved_agenda_empty_title` | |
| `SAVED_AGENDA_LIST_BACK` | `saved_agenda_list_back` | |
| `SAVED_AGENDA_MENU_COPY_TO_PROFILE` | `saved_agenda_menu_copy_to_profile` | |
| `SAVED_AGENDA_MENU_DELETE` | `saved_agenda_menu_delete` | |
| `SAVED_AGENDA_MENU_EDIT` | `saved_agenda_menu_edit` | |
| `SAVED_AGENDA_NAME_INPUT` | `saved_agenda_name_input` | |
| `SAVED_AGENDA_OVERFLOW_BUTTON` | `saved_agenda_overflow_button` | |
| `SAVED_AGENDA_SAVE_BUTTON` | `saved_agenda_save_button` | |

### Pomodoro

| Constant | Value | Where |
|---|---|---|
| `Pomodoro.CYCLE_LABEL` | `pomodoro_cycle_label` | |
| `Pomodoro.FOCUS_CHIP` | `pomodoro_focus_chip` | |
| `Pomodoro.PAUSE_BUTTON` | `pomodoro_pause_button` | |
| `Pomodoro.PHASE_LABEL` | `pomodoro_phase_label` | |
| `Pomodoro.PLAY_BUTTON` | `pomodoro_play_button` | |
| `Pomodoro.SKIP_BUTTON` | `pomodoro_skip_button` | |
| `Pomodoro.STOP_BUTTON` | `pomodoro_stop_button` | |
| `Pomodoro.TASKS_UNSUPPORTED` | `pomodoro_tasks_unsupported` | |
| `Pomodoro.TIMER_LABEL` | `pomodoro_timer_label` | |

### Tags

| Constant | Value | Where |
|---|---|---|
| `TAGS_FAB` | `tags_fab` | |
| `TAGS_LIST` | `tags_list` | |
| `TAGS_LIST_EMPTY` | `tags_list_empty` | |
| `TAGS_PICKER_CLEAR` | `tags_picker_clear` | |
| `TAGS_PICKER_EMPTY` | `tags_picker_empty` | |
| `TAGS_PICKER_NO_RESULTS` | `tags_picker_no_results` | |
| `TAGS_PICKER_SEARCH` | `tags_picker_search` | |

### Notes

| Constant | Value | Where |
|---|---|---|
| `NOTES_BACKLINKS_BUTTON` | `notes_backlinks_button` | |
| `NOTES_DELETE_SELECTED_BUTTON` | `notes_delete_selected_button` | |
| `NOTES_LIST` | `notes_list` | |
| `NOTES_LIST_EMPTY` | `notes_list_empty` | |
| `NOTES_QUICK_ADD_INPUT` | `notes_quick_add_input` | |
| `NOTES_SEARCH_INPUT` | `notes_search_input` | |
| `NOTE_EDITOR_BACK` | `note_editor_back` | |
| `NOTE_EDITOR_BODY` | `note_editor_body` | |
| `NOTE_EDITOR_FIND` | `note_editor_find` | |
| `NOTE_EDITOR_FIND_CLOSE` | `note_editor_find_close` | |
| `NOTE_EDITOR_FIND_COUNT` | `note_editor_find_count` | |
| `NOTE_EDITOR_FIND_FIELD` | `note_editor_find_field` | |
| `NOTE_EDITOR_FIND_NEXT` | `note_editor_find_next` | |
| `NOTE_EDITOR_FIND_PREVIOUS` | `note_editor_find_previous` | |
| `NOTE_EDITOR_NOTIFICATION_HOST` | `note_editor_notification_host` | |
| `NOTE_EDITOR_SAVE` | `note_editor_save` | |
| `NOTE_EDITOR_SAVED_INDICATOR` | `note_editor_saved_indicator` | |
| `NOTE_EDITOR_TITLE_INPUT` | `note_editor_title_input` | |

### Search

| Constant | Value | Where |
|---|---|---|
| `SEARCH_CLEAR_BUTTON` | `search_clear_button` | |
| `SEARCH_CLEAR_FILTERS_BUTTON` | `search_clear_filters_button` | |
| `SEARCH_CLEAR_QUERY_BUTTON` | `search_clear_query_button` | |
| `SEARCH_EMPTY_PLACEHOLDER` | `search_empty_placeholder` | |
| `SEARCH_EMPTY_RESULTS` | `search_empty_results` | |
| `SEARCH_INPUT` | `search_input` | |
| `SEARCH_LOADING` | `search_loading` | |
| `SEARCH_MODE_CONTAINS` | `search_mode_contains` | |
| `SEARCH_MODE_CONTAINS_NOTE` | `search_mode_contains_note` | |
| `SEARCH_MODE_WORD` | `search_mode_word` | |
| `SavedSearches.NO_MATCH` | `saved_search_no_match` | |
| `SavedSearches.RENAME_DIALOG_CONFIRM` | `search_rename_dialog_confirm` | |
| `SavedSearches.RENAME_DIALOG_NAME` | `search_rename_dialog_name` | |
| `SavedSearches.SAVE_CHIP` | `search_save_chip` | |
| `SavedSearches.SAVE_DIALOG_CANCEL` | `search_save_dialog_cancel` | |
| `SavedSearches.SAVE_DIALOG_CONFIRM` | `search_save_dialog_confirm` | |
| `SavedSearches.SAVE_DIALOG_NAME` | `search_save_dialog_name` | |
| `SavedSearches.SEARCH_MENU_DELETE` | `search_menu_delete` | |
| `SavedSearches.SEARCH_MENU_RENAME` | `search_menu_rename` | |
| `SavedSearches.SEARCH_MENU_RENAME_BUTTON` | `search_menu_rename_button` | |

### Projects

| Constant | Value | Where |
|---|---|---|
| `PROJECT_DETAIL_CHILDREN_CHIP` | `project_detail_children_chip` | |
| `PROJECT_DETAIL_DESCRIPTION_INPUT` | `project_detail_description_input` | |
| `PROJECT_DETAIL_EMPTY` | `project_detail_empty` | |
| `PROJECT_DETAIL_NAME_INPUT` | `project_detail_name_input` | |
| `PROJECT_DETAIL_OVERFLOW` | `project_detail_overflow` | |
| `PROJECT_DETAIL_QUICK_ADD` | `project_detail_quick_add` | |
| `PROJECT_DETAIL_TASKS_HEADER` | `project_detail_tasks_header` | |
| `PROJECT_EDITOR_BACK` | `project_editor_back` | |
| `PROJECT_EDITOR_DESCRIPTION_INPUT` | `project_editor_description_input` | |
| `PROJECT_EDITOR_NAME_INPUT` | `project_editor_name_input` | |
| `PROJECT_EDITOR_NOTIFICATION_HOST` | `project_editor_notification_host` | |
| `PROJECT_EDITOR_SAVE` | `project_editor_save` | |
| `PROJECT_ICON_CUSTOM_ADD` | `project_icon_custom_add` | |
| `PROJECT_ICON_CUSTOM_FIELD` | `project_icon_custom_field` | |
| `PROJECT_ICON_FALLBACK` | `project_icon_fallback` | |
| `PROJECT_ICON_NO_MATCHES` | `project_icon_no_matches` | |
| `PROJECT_ICON_RECENT_SECTION` | `project_icon_recent_section` | |
| `PROJECT_ICON_SEARCH` | `project_icon_search` | |
| `PROJECT_PICKER_DISMISS` | `project_picker_dismiss` | |
| `PROJECT_PICKER_EMPTY` | `project_picker_empty` | |
| `PROJECT_PICKER_INBOX` | `project_picker_inbox` | |
| `PROJECT_PICKER_LIST` | `project_picker_list` | |
| `PROJECT_PICKER_NONE` | `project_picker_none` | |
| `PROJECT_PICKER_NO_MATCHES` | `project_picker_no_matches` | |
| `PROJECT_PICKER_SEARCH` | `project_picker_search` | |

### Settings

| Constant | Value | Where |
|---|---|---|
| `Settings.ACTION_ROW` | `settings_action_row` | |
| `Settings.DARK_THEME_SWITCH` | `settings_dark_theme_switch` | |
| `Settings.FONT_SIZE_SLIDER` | `settings_font_size_slider` | |
| `Settings.LINK_PREVIEWS_SWITCH` | `settings_link_previews_switch` | |
| `Settings.NAV_RAIL_SCROLL` | `settings_nav_rail_scroll` | |
| `Settings.NOTIFICATIONS_ENABLED_SWITCH` | `settings_notifications_enabled_switch` | |
| `Settings.NOTIFICATIONS_SOUND_SWITCH` | `settings_notifications_sound_switch` | |
| `Settings.NOTIFICATIONS_VIBRATION_SWITCH` | `settings_notifications_vibration_switch` | |
| `Settings.TAB_DROPDOWN` | `settings_tab_dropdown` | |
| `Settings.VALUE_ROW` | `settings_value_row` | |

### Onboarding

| Constant | Value | Where |
|---|---|---|
| `Onboarding.REPLAY_TUTORIAL_ROW` | `onboarding_replay_row` | |
| `Onboarding.SPOTLIGHT_CARD` | `onboarding_spotlight_card` | |
| `Onboarding.SPOTLIGHT_NEXT` | `onboarding_spotlight_next` | |
| `Onboarding.SPOTLIGHT_SKIP` | `onboarding_spotlight_skip` | |

### Sync

| Constant | Value | Where |
|---|---|---|
| `Sync.ATTACHMENTS_SWITCH` | `sync_attachments_switch` | |
| `Sync.AUTO_SYNC_SWITCH` | `sync_auto_sync_switch` | |
| `Sync.DEVICES_ERROR` | `sync_devices_error` | |
| `Sync.DEVICES_LEGACY_NOTICE` | `sync_devices_legacy_notice` | |
| `Sync.DEVICES_RETRY` | `sync_devices_retry` | |
| `Sync.DEVICES_SECTION` | `sync_devices_section` | |
| `Sync.DEVICES_STALE_NOTICE` | `sync_devices_stale_notice` | |
| `Sync.DEVICES_UPDATE_WARNING` | `sync_devices_update_warning` | |
| `Sync.INTERVAL_ROW` | `sync_interval_row` | |
| `Sync.SYNC_NOW_ROW` | `sync_now_row` | |
| `Sync.TAB_SLUG` | `sync` | |
| `Sync.TEST_CONNECTION_ROW` | `sync_test_connection_row` | |

### Dialog

| Constant | Value | Where |
|---|---|---|
| `DatePicker.CANCEL` | `dialog_date_picker_cancel` | |
| `DatePicker.CLEAR` | `dialog_date_picker_clear` | |
| `DatePicker.OK` | `dialog_date_picker_ok` | |
| `DatePicker.SHEET` | `dialog_date_picker_sheet` | |
| `DatePicker.TODAY` | `dialog_date_picker_today` | |
| `Dialog.CONFIRM` | `dialog_confirm` | |
| `Dialog.DISMISS` | `dialog_dismiss` | |

### Editor Overflow menu

| Constant | Value | Where |
|---|---|---|
| `EditorOverflow.ARCHIVE` | `overflow_archive` | |
| `EditorOverflow.DELETE` | `overflow_delete` | |
| `EditorOverflow.PIN` | `overflow_pin` | |
| `EditorOverflow.RESTORE` | `overflow_restore` | |
| `EditorOverflow.UNPIN` | `overflow_unpin` | |

### Snackbar / transient UI

| Constant | Value | Where |
|---|---|---|
| `ARCHIVE_NOTIFICATION_HOST` | `archive_notification_host` | |
| `CHAT_NOTIFICATION_HOST` | `chat_notification_host` | |
| `PROJECTS_NOTIFICATION_HOST` | `projects_notification_host` | |
| `REFRESH_NOTIFICATION_HOST` | `refresh_notification_host` | |
| `SNACKBAR_ACTION` | `snackbar_action` | |
| `SNACKBAR_MESSAGE` | `snackbar_message` | |

### Backup

| Constant | Value | Where |
|---|---|---|
| `BACKUP_AUTHORIZE_SCHEDULED_BUTTON` | `backup_authorize_scheduled_button` | |
| `BACKUP_CREATE_BUTTON` | `backup_create_button` | |
| `BACKUP_EXPORT_SETTINGS` | `backup_export_settings` | |
| `BACKUP_IMPORT_SETTINGS` | `backup_import_settings` | |
| `BACKUP_LOAD_REMOTE_BUTTON` | `backup_load_remote_button` | |
| `BACKUP_PASSWORD_CONFIRM` | `backup_password_confirm` | |
| `BACKUP_PASSWORD_FIELD` | `backup_password_field` | |
| `BACKUP_PUSH_BUTTON` | `backup_push` | |
| `BACKUP_RESTORE_BUTTON` | `backup_restore_button` | |
| `BACKUP_RESTORE_FROM_CLOUD_PREFIX` | `backup_restore_from_cloud_` | |
| `BACKUP_RESTORE_ITEM_PREFIX` | `backup_restore_item_` | |
| `BACKUP_RESTORE_MODE_CONFIRM` | `backup_restore_mode_confirm` | |
| `BACKUP_RESTORE_MODE_KEEP` | `backup_restore_mode_keep` | |
| `BACKUP_RESTORE_MODE_REPLACE` | `backup_restore_mode_replace` | |
| `BACKUP_RESTORE_REPORT` | `backup_restore_report` | |
| `BACKUP_TOP_BAR_BACK` | `backup_top_bar_back` | |

### Profile

| Constant | Value | Where |
|---|---|---|
| `PROFILE_CREATE_BUTTON` | `profile_create_button` | |
| `PROFILE_CREATE_NAME_INPUT` | `profile_create_name_input` | |
| `PROFILE_ITEM_PREFIX` | `profile_item_` | |

### AI

| Constant | Value | Where |
|---|---|---|
| `ACP_AGENT_CHIP_PREFIX` | `acp_agent_chip_` | |
| `ACP_AGENT_COMMAND` | `acp_agent_command` | |
| `ACP_AGENT_LIST` | `acp_agent_list` | |
| `ACP_BACK_BUTTON` | `acp_back_button` | |
| `ACP_CANCEL_BUTTON` | `acp_cancel_button` | |
| `ACP_CONNECTING` | `acp_connecting` | |
| `ACP_CONNECTION_ERROR` | `acp_connection_error` | |
| `ACP_CONNECTION_STATUS` | `acp_connection_status` | |
| `ACP_CONNECT_BUTTON` | `acp_connect_button` | |
| `ACP_DISCONNECT_BUTTON` | `acp_disconnect_button` | |
| `ACP_MESSAGES` | `acp_messages` | |
| `ACP_NOTIFICATION_HOST` | `acp_notification_host` | |
| `ACP_NO_TOOL_ACCESS_WARNING` | `acp_no_tool_access_warning` | |
| `ACP_PERMISSION_ALLOW` | `acp_permission_allow` | |
| `ACP_PERMISSION_DENY` | `acp_permission_deny` | |
| `ACP_PERMISSION_SHEET` | `acp_permission_sheet` | |
| `ACP_SCREEN` | `acp_screen` | |
| `ACP_TURN_CANCELLED` | `acp_turn_cancelled` | |
| `ACP_TURN_FAILED` | `acp_turn_failed` | |
| `AGENT_PLAN_CARD` | `agent_plan_card` | |

### Calendar

| Constant | Value | Where |
|---|---|---|
| `CALENDAR_ALL_DAY_CELL` | `calendar_all_day_cell` | |
| `CALENDAR_ALL_DAY_MARKER` | `calendar_all_day_marker` | |
| `CALENDAR_CONTROLS` | `calendar_controls` | |
| `CALENDAR_DAY_CELL` | `calendar_day_cell` | |
| `CALENDAR_HOUR_GRID` | `calendar_hour_grid` | |
| `CALENDAR_MINI_CLOSE` | `calendar_mini_close` | |
| `CALENDAR_MINI_PANEL` | `calendar_mini_panel` | |
| `CALENDAR_MINI_SCRIM` | `calendar_mini_scrim` | |
| `CALENDAR_MINI_SCROLL` | `calendar_mini_scroll` | |
| `CALENDAR_MINI_TOGGLE` | `calendar_mini_toggle` | |
| `CALENDAR_MONTH_GRID` | `calendar_month_grid` | |
| `CALENDAR_MONTH_TITLE` | `calendar_month_title` | |
| `CALENDAR_NOW_LINE` | `calendar_now_line` | |
| `CALENDAR_TODAY` | `calendar_today` | |
| `CALENDAR_VIEW_MODE_TRIGGER` | `calendar_view_mode_trigger` | |
| `CALENDAR_WEEKDAY_MON` | `calendar_weekday_mon` | |
| `CALENDAR_WEEKDAY_SUN` | `calendar_weekday_sun` | |

### Calendar sync

| Constant | Value | Where |
|---|---|---|
| `CalendarSync.GOOGLE_CLIENT_ID_INPUT` | `calendar_sync_google_client_id_input` | |
| `CalendarSync.GOOGLE_CLIENT_ID_SAVE` | `calendar_sync_google_client_id_save` | |
| `CalendarSync.GOOGLE_CONNECT_BUTTON` | `calendar_sync_google_connect_button` | |
| `CalendarSync.GOOGLE_DISCONNECT_BUTTON` | `calendar_sync_google_disconnect_button` | |
| `CalendarSync.GOOGLE_IMPORT_SWITCH` | `calendar_sync_google_import_switch` | |
| `CalendarSync.GOOGLE_IMPORT_WINDOW` | `calendar_sync_google_import_window` | |
| `CalendarSync.GOOGLE_LIST_ERROR` | `calendar_sync_google_list_error` | |
| `CalendarSync.GOOGLE_RENEW_WARNING` | `calendar_sync_google_renew_warning` | |
| `CalendarSync.GOOGLE_SYNC_NEEDS_CALENDAR` | `calendar_sync_google_sync_needs_calendar` | |
| `CalendarSync.GOOGLE_SYNC_NOW_BUTTON` | `calendar_sync_google_sync_now_button` | |
| `CalendarSync.GOOGLE_SYNC_OUTCOME` | `calendar_sync_google_sync_outcome` | |
| `CalendarSync.SYSTEM_CALENDAR_APP_SECTION` | `calendar_sync_system_calendar_app_section` | |
| `CalendarSync.SYSTEM_ENABLE_SWITCH` | `calendar_sync_system_enable_switch` | |
| `CalendarSync.SYSTEM_SYNC_NOW_BUTTON` | `calendar_sync_system_sync_now_button` | |
| `CalendarSync.SYSTEM_UNAVAILABLE` | `calendar_sync_system_unavailable` | |

### Search filters

| Constant | Value | Where |
|---|---|---|
| `SearchFilter.APPLY_BUTTON` | `search_filter_apply_button` | |
| `SearchFilter.CANCEL_BUTTON` | `search_filter_cancel_button` | |
| `SearchFilter.HAS_DESCRIPTION_SWITCH` | `search_filter_has_description_switch` | |
| `SearchFilter.PINNED_SWITCH` | `search_filter_pinned_switch` | |

### Statistics

| Constant | Value | Where |
|---|---|---|
| `HEALTH_BUCKET_BLOCKED` | `health_bucket_blocked` | |
| `HEALTH_BUCKET_OVERDUE` | `health_bucket_overdue` | |
| `HEALTH_BUCKET_STAGNANT` | `health_bucket_stagnant` | |

### Other

| Constant | Value | Where |
|---|---|---|
| `ARCHIVE_BULK_ACTION` | `archive_bulk_action` | |
| `ARCHIVE_EMPTY` | `archive_empty` | |
| `ARCHIVE_OVERFLOW` | `archive_overflow` | |
| `ATTACHMENTS_ADD_FILE_ROW` | `attachments_add_file_row` | |
| `ATTACHMENTS_ADD_URL_BUTTON` | `attachments_add_url_button` | |
| `ATTACHMENTS_PICK_FILE_BUTTON` | `attachments_pick_file_button` | |
| `ATTACHMENTS_SECTION` | `attachments_section` | |
| `ATTACHMENTS_TITLE_INPUT` | `attachments_title_input` | |
| `ATTACHMENTS_URL_INPUT` | `attachments_url_input` | |
| `ATTENTION_NUDGES_MORE` | `attention_nudges_more` | |
| `Annotation.END_INPUT` | `annotation_end_input` | |
| `Annotation.NOTE_INPUT` | `annotation_note_input` | |
| `Annotation.QUOTE_INPUT` | `annotation_quote_input` | |
| `Annotation.START_INPUT` | `annotation_start_input` | |
| `CHAT_INPUT` | `chat_input` | |
| `CHAT_MESSAGES` | `chat_messages` | |
| `COMMAND_PALETTE` | `command_palette` | |
| `COMMAND_PALETTE_EMPTY` | `command_palette_empty` | |
| `COMMAND_PALETTE_SEARCH` | `command_palette_search` | |
| `Calendar.CANCEL_SELECTION` | `calendar_cancel_selection` | |
| `Calendar.CREATE_ON_SELECTED` | `calendar_create_on_selected` | |
| `Calendar.SELECTION_BAR` | `calendar_selection_bar` | |
| `DESKTOP_DRAWER` | `desktop_drawer` | |
| `EDITOR_SHEET_CLOSE` | `editor_sheet_close` | |
| `INTERNAL_LINK_PICKER_QUERY` | `internal_link_picker_query` | |
| `LINK_PREVIEW` | `link_preview` | |
| `LINK_PREVIEW_DESCRIPTION` | `link_preview_description` | |
| `LINK_PREVIEW_HIDE` | `link_preview_hide` | |
| `LINK_PREVIEW_IMAGE` | `link_preview_image` | |
| `LINK_PREVIEW_LOADING` | `link_preview_loading` | |
| `LINK_PREVIEW_SITE` | `link_preview_site` | |
| `LINK_PREVIEW_TITLE` | `link_preview_title` | |
| `LOADING_INDICATOR` | `loading_indicator` | |
| `MultiDatePicker.CANCEL` | `multi_date_picker_cancel` | |
| `MultiDatePicker.CLEAR` | `multi_date_picker_clear` | |
| `MultiDatePicker.COUNTER` | `multi_date_picker_counter` | |
| `MultiDatePicker.MONTH_TITLE` | `multi_date_picker_month_title` | |
| `MultiDatePicker.NEXT_MONTH` | `multi_date_picker_next_month` | |
| `MultiDatePicker.OK` | `multi_date_picker_ok` | |
| `MultiDatePicker.PREV_MONTH` | `multi_date_picker_prev_month` | |
| `PROJECTS_CREATE_BUTTON` | `projects_create_button` | |
| `PROJECTS_LIST_EMPTY` | `projects_list_empty` | |
| `PROJECTS_SEARCH_INPUT` | `projects_search_input` | |
| `PROPOSALS_EMPTY` | `proposals_empty` | |
| `QUICK_NOTE_CAPTURE_ERROR` | `quick_note_capture_error` | |
| `QUICK_NOTE_CAPTURE_INPUT` | `quick_note_capture_input` | |
| `REFRESH_INDICATOR` | `refresh_indicator` | |
| `RELATED_TASK_PICKER_ADD` | `related_task_picker_add` | |
| `RELATED_TASK_PICKER_CLEAR` | `related_task_picker_clear` | |
| `RELATED_TASK_PICKER_SEARCH` | `related_task_picker_search` | |
| `RESULT_DIALOG` | `result_dialog` | |
| `RESULT_DIALOG_CONFIRM` | `result_dialog_confirm` | |
| `SHELL_BACK_BUTTON` | `shell_back_button` | |
| `SHELL_BAR_TITLE` | `shell_bar_title` | |
| `SHELL_SEARCH_BUTTON` | `shell_search_button` | |
| `STATISTICS_OPEN_SAVED_VIEWS` | `statistics_open_saved_views` | |
| `STATISTICS_TAB_HEALTH` | `statistics_tab_health` | |
| `STATISTICS_TAB_TASKS` | `statistics_tab_tasks` | |
| `STATISTICS_TAB_TIME` | `statistics_tab_time` | |
| `TaskSeries.APPLY_TO_ALL` | `task_series_apply_to_all` | |
| `TaskSeries.DELETE` | `task_series_delete` | |
| `TaskSeries.DETACH` | `task_series_detach` | |
| `TaskSeries.MARKER` | `task_series_marker` | |
| `TaskSeries.MEMBER` | `task_series_member` | |
| `WORKFLOW_STATE_OPTION_IN_PROGRESS` | `workflow_state_option_in_progress` | |
| `WORKFLOW_STATE_OPTION_NEXT_UP` | `workflow_state_option_next_up` | |
| `WORKFLOW_STATE_OPTION_OPEN` | `workflow_state_option_open` | |

## Dynamic functions

Use `TestTags.<function>(<input>)` in Kotlin. In a Maestro flow, hard-code
the expanded form (the `id:` Maestro accepts does not call functions — flows
use the expanded string directly).

| Function | Input example | Expanded id | Used for |
|---|---|---|---|
| `navTab("Today")` | `"Today"` | `nav_tab_today` | Bottom nav tabs |
| `Settings.accentSwatch("Blue")` | `"Blue"` | `settings_accent_swatch_blue` | Accent colour swatches in Settings |
| `Settings.content("Interface")` | `"Interface"` | `settings_content_interface` | Settings tab content area |
| `Settings.reminderOffsetRadioRow("At due time")` | `"At due time"` | `reminder_offset_radio_at_due_time` | Reminder-offset radio rows in notification settings |
| `Settings.themeModeButton("Dark")` | `"Dark"` | `settings_theme_mode_dark` | Theme-mode radio buttons |
| `Settings.workingDaySwitch("MONDAY")` | `"MONDAY"` | `settings_working_day_monday` | Working-day toggles in the work schedule section |
| `settingsGroup("Appearance")` | `"Appearance"` | `settings_group_appearance` | Settings section headings |
| `settingsTab("Interface")` | `"Interface"` | `settings_tab_interface` | Settings rows in the rail and the narrow sheet |
| `menuProjectExpander("p1")` | `"p1"` | `menu_project_expander_p1` | The expander of a project in the menu's tree |
| `menuProjectNode("p1")` | `"p1"` | `menu_project_node_p1` | A project in the menu's project tree |
| `checklistItem("Item")` | `"Item"` | `checklist_item_item` | Checklist item rows |
| `checklistItemCheckbox("Item")` | `"Item"` | `checklist_item_checkbox_item` | Checklist item checkboxes |
| `checklistItemDelete("Item")` | `"Item"` | `checklist_item_delete_item` | Checklist item delete buttons |
| `checklistItemMoveDown("Item")` | `"Item"` | `checklist_item_move_down_item` | Checklist item move-down halves |
| `checklistItemMoveUp("Item")` | `"Item"` | `checklist_item_move_up_item` | Checklist item move-up halves |
| `dependencyItem("Dep task")` | `"Dep task"` | `dependency_item_dep_task` | Rows in the dependency picker |
| `dependencyVerb("blocks")` | `"blocks"` | `dependency_verb_blocks` | Kind-of-relation chips on one dependency row |
| `logbookNoteByTitle("Logbook note")` | `"Logbook note"` | `logbook_note_by_title_logbook_note` | Note rows in a task's logbook |
| `moreParameterRow("Attachments")` | `"Attachments"` | `task_editor_more_parameter_attachments` | Rows in the task detail's `+ Ещё` sheet |
| `relatedTaskCandidate("01ABC...")` | `"01ABC..."` | `related_task_candidate_01abc` | Candidate rows in the related-task picker |
| `relatedTaskItem("01ABC...")` | `"01ABC..."` | `related_task_item_01abc` | Rows in the related-tasks section |
| `relatedTaskRemove("01ABC...")` | `"01ABC..."` | `related_task_remove_01abc` | Remove buttons for related tasks |
| `subtaskCheckbox("Child task one")` | `"Child task one"` | `subtask_checkbox_child_task_one` | Subtask checkboxes |
| `subtaskDelete("Child task one")` | `"Child task one"` | `subtask_delete_child_task_one` | Subtask delete buttons |
| `subtaskItem("Child task one")` | `"Child task one"` | `subtask_item_child_task_one` | Subtask list rows |
| `subtaskMoveDown("Child task")` | `"Child task"` | `subtask_move_down_child_task` | Subtask move-down halves |
| `subtaskMoveUp("Child task")` | `"Child task"` | `subtask_move_up_child_task` | Subtask move-up halves |
| `taskCheckbox("Buy milk")` | `"Buy milk"` | `task_checkbox_buy_milk` | Task checkboxes |
| `taskItem("Buy milk")` | `"Buy milk"` | `task_item_buy_milk` | Task list rows |
| `noteAction("edit")` | `"edit"` | `note_action_edit` | Note editor action buttons |
| `noteFilterChip("pinned")` | `"pinned"` | `note_filter_chip_pinned` | Note list filter chips |
| `noteItem("01BXFF...")` | `"01BXFF..."` | `note_item_01bxff` | Note cards (desktop unit tests) |
| `noteItemByTitle("Meeting notes")` | `"Meeting notes"` | `note_item_by_title_meeting_notes` | Note cards (automation) |
| `agendaSection("Today")` | `"Today"` | `agenda_section_today` | Agenda section headers |
| `agendaSectionTemplate("ByTag")` | `"ByTag"` | `agenda_section_template_bytag` | Section *types* in the add-section sheet, named by their kind |
| `agendaSectionToggle("Overdue")` | `"Overdue"` | `agenda_section_toggle_overdue` | The expand/collapse affordance of an agenda section header |
| `agendaSectionViewAll("Overdue")` | `"Overdue"` | `agenda_section_view_all_overdue` | The "View all" action of an agenda section header |
| `agendaSelectorOption("work")` | `"work"` | `agenda_selector_option_work` | Values in the section parameter picker |
| `savedAgendaCard("Work")` | `"Work"` | `saved_agenda_card_work` | Saved agenda cards |
| `projectCard("Project Alpha")` | `"Project Alpha"` | `project_card_project_alpha` | Project cards |
| `projectChildRow("p-1")` | `"p-1"` | `project_child_row_p_1` | Sub-project rows in the sheet a project's screen opens |
| `projectPickerRow("p-1")` | `"p-1"` | `project_picker_row_p_1` | Project rows in the task editor's picker |
| `pomodoroTaskChip("Buy milk")` | `"Buy milk"` | `pomodoro_task_chip_buy_milk` | Pomodoro focus-task chips |
| `Sync.deviceDelete("device-1")` | `"device-1"` | `sync_device_delete_device_1` | Remove button on one registered device |
| `Sync.deviceRow("device-1")` | `"device-1"` | `sync_device_row_device_1` | Device rows in the Sync settings Devices section |
| `Sync.deviceStatus("device-1")` | `"device-1"` | `sync_device_status_device_1` | Compatibility/activity status of one registered device |
| `Dialog.title("discard")` | `"discard"` | `dialog_title_discard` | Dialog title |
| `taskAction("Archive")` | `"Archive"` | `task_action_archive` | Long-press action rows |
| `backupRestoreFromCloud("singularity_backup_1.zip")` | `"singularity_backup_1.zip"` | `backup_restore_from_cloud_singularity_backup_1_zip` | The Restore button of one archive in the cloud |
| `backupRestoreItem("singularity_backup_1.zip")` | `"singularity_backup_1.zip"` | `backup_restore_item_singularity_backup_1_zip` | The Restore button of one archive in the list of local backups |
| `profileItem("Personal")` | `"Personal"` | `profile_item_personal` | Profile list items |
| `acpAgentChip("gemini-cli")` | `"gemini-cli"` | `acp_agent_chip_gemini_cli` | The chip that selects one agent of the registry |
| `genUi("whatsnew")` | `"whatsnew"` | `genui_whatsnew` | GenUI surfaces |
| `calendarViewMode("month")` | `"month"` | `calendar_view_mode_month` | Calendar view-mode tabs (month / day / 4_days) |
| `CalendarSync.googleCalendarRow("primary-cal")` | `"primary-cal"` | `calendar_sync_google_calendar_primary_cal` | One row per writable Google calendar |
| `CalendarSync.providerSegment("Google Calendar")` | `"Google Calendar"` | `calendar_sync_provider_google_calendar` | Provider segments in the panel |
| `attentionNudge("task:t1")` | `"task:t1"` | `attention_nudge_task_t1` | Attention items on the Statistics Health tab |
| `attentionNudgeDismiss("task:t1")` | `"task:t1"` | `attention_nudge_dismiss_task_t1` | The button that sets an attention item aside |
| `commandPaletteRow("task.toggleComplete")` | `"task.toggleComplete"` | `command_palette_row_task_togglecomplete` | Command palette rows, one per command |
<!-- GENERATED:END -->

## Agenda top-bar overflow (rows that live in a menu)

`AGENDA_SAVE_CURRENT_BUTTON` and `AGENDA_MULTI_DATE_BUTTON` are rows of the agenda
bar's overflow menu, not buttons on the bar. A flow that wants one of them opens
the menu first:

```yaml
- tapOn:
    id: agenda_overflow_button
- extendedWaitUntil:
    visible:
      id: agenda_save_current_button
    timeout: 5000
- tapOn:
    id: agenda_save_current_button
```

The menu is a popup window of its own, which is why the rows carry their own ids
(`mapTestTagsAsResourceIds` on the `DropdownMenu`) — the bar's own
`testTagsAsResourceId` does not reach them.

## Raw-string tags (NOT via TestTags.kt)

**Empty, and enforced to stay that way.**
`TestTagsCatalogJvmTest.no raw testTag strings outside TestTags and test sources`
scans every production source set for `Modifier.testTag("literal")` and fails on
any hit. A raw string is invisible to `TestTagsCatalog`, so the generated tables
above would silently go stale.

The three notification-host tags that used to be listed here
(`projects_notification_host`, `chat_notification_host`, `archive_notification_host`)
are now `TestTags` constants.

## Missing testTags (known gaps — do NOT use for new flows)

These elements exist in the UI but have no stable testTag. When adding a flow
that needs one of these, add the testTag first (PR-0 phase for that screen).

This list is hand-maintained and is **not** checked by the golden test — only the
two generated tables are. Treat a stale entry here as a bug and fix it in the
same change that adds or removes a tag.

- Task editor: due-time row, reminder row, checklist section, checklist add
  input, checklist add button, attachments section, add attachment button,
  delete button, error message
- Note editor: delete button, markdown toolbar
- Project detail: top bar
- Settings tabs: all 11 have `settingsTab(<name>)`, lower-case. The rail is a
  scrollable 80dp column, so a flow must swipe it directly — `scrollUntilVisible`
  swipes the content pane, not the rail.
- Search: none — `SEARCH_INPUT` exists
- AI Chat: chat input, send button
- Calendar: today button, prev/next, mini-calendar toggle. The day cells *do* have
  a tag — `calendarDay("2026-09-15")` expands to `calendar_day_2026_09_15` — but it
  is a Kotlin function, so a Maestro flow must hard-code the expanded form. The
  month header (`calendar_month_title`), the day cells of the day grid
  (`calendar_day_cell`) and the selected view mode
  (`calendarViewModeSelected("day")` expands to `calendar_view_mode_selected_day`)
  are tagged as well; the mode's *label* is still the app's wording, so a flow
  asserts the tag and not the word.
- Sync: auto-switch, interval slider, sync-now button
- Profile: delete button
- Statistics: last-7-days chart
- Archive: archive-all button, restore button per row

Closed since this list was first written (tags now in `TestTags.kt`):

- Task editor due row and priority row → `TASK_EDITOR_DUE_ROW` /
  `TASK_EDITOR_PRIORITY_ROW`
- Priority picker rows → `PRIORITY_OPTION_*`
- Dialog buttons → `Dialog.CONFIRM` / `Dialog.DISMISS` / `Dialog.title(...)`
- Date-picker sheet buttons → `DatePicker.OK` / `CANCEL` / `CLEAR`
- Backup actions → `BACKUP_CREATE_BUTTON` / `BACKUP_RESTORE_BUTTON` /
  `BACKUP_EXPORT_SETTINGS` / `BACKUP_IMPORT_SETTINGS`
- Tags FAB → `TAGS_FAB`; profile creation → `PROFILE_CREATE_BUTTON`; profile rows
  → `profileItem(name)`
- Editor overflow items → `EditorOverflow.ARCHIVE` / `DELETE` / `RESTORE` / `PIN`
  / `UNPIN`

## slug() behaviour

```kotlin
"Buy milk"     → "buy_milk"
"Profile & sync" → "profile_sync"
"Café run"     → "caf_runn"      // accent dropped by isLetterOrDigit
"Today"        → "today"
"Задача"       → "задача"        // Cyrillic preserved
```

Flows should always use ASCII titles (`Buy milk`, `Project Alpha`) so the
expanded tag is deterministic.
