package com.singularity.todo.core.ui

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The copy the four screens own is said by the bundle, in every language.
 *
 * The notes list, the note preview, the saved-agenda editor, the profile
 * switcher and the login screen each owned a handful of hardcoded English
 * sentences. A screen that owns copy must own it in the bundle: the words a
 * user reads are the bundle's words, and the bundle is the only place that
 * knows what they are in Russian.
 *
 * The test is a claim about the **bundle** — the composable can only be as
 * translated as the resources behind it — so it reads the bundle the way the
 * production code reads it, and it names the English wording so a change to
 * the English sentence has to be a change to this test too.
 */
@Tag("fast")
class ScreenCopyBundleTest {
    @Test
    fun theNotesListCopyIsInTheBundle() {
        assertCopy(
            "notes_selected_count" to "%1\$d selected",
            "notes_exit_selection" to "Exit selection",
            "notes_delete_selected" to "Delete selected",
            "notes_title" to "Notes",
            "notes_sort" to "Sort",
            "notes_search" to "Search notes",
            "notes_clear_search" to "Clear search",
            "notes_quick_add" to "Quick add note...",
            "notes_create_note" to "Create note",
            "notes_filter_all" to "All",
            "notes_filter_pinned" to "Pinned",
            "notes_filter_archived" to "Archived",
            "notes_sort_updated_desc" to "Recently updated",
            "notes_sort_updated_asc" to "Oldest updated",
            "notes_title_asc" to "Title A–Z",
            "notes_title_desc" to "Title Z–A",
        )
    }

    @Test
    fun theNotePreviewCopyIsInTheBundle() {
        assertCopy(
            "note_title" to "Note",
            "note_edit" to "Edit",
            "note_delete" to "Delete",
            "note_delete_title" to "Delete note?",
            "note_not_found" to "Note not found",
        )
    }

    @Test
    fun theSavedAgendaCopyIsInTheBundle() {
        assertCopy(
            "saved_agenda_delete_view" to "Delete view?",
            "action_cannot_be_undone" to "This action cannot be undone.",
            "saved_agenda_add_section" to "Add section",
            "saved_agenda_by_text_pattern" to "By text pattern",
            "saved_agenda_pattern" to "Pattern",
            "saved_agenda_pattern_placeholder" to "e.g. meeting|review",
            "saved_agenda_by_date_range" to "By date range",
            "saved_agenda_from" to "From: %1\$s",
            "saved_agenda_to" to "To: %1\$s",
        )
    }

    @Test
    fun theProfileCopyIsInTheBundle() {
        assertCopy(
            "profile_profiles" to "Profiles",
            "profile_new" to "New",
            "profile_new_profile" to "New Profile",
            "profile_name" to "Name",
            "profile_emoji" to "Emoji",
            "profile_default" to "Default",
            "profile_active" to "Active",
            "profile_delete_title" to "Delete profile?",
            "action_delete" to "Delete",
            "action_create" to "Create",
            "profile_color" to "Colour %1\$s",
            "profile_color_blue" to "Blue",
            "profile_color_green" to "Green",
            "profile_color_red" to "Red",
            "profile_color_orange" to "Orange",
            "profile_color_purple" to "Purple",
            "profile_color_cyan" to "Cyan",
            "profile_color_pink" to "Pink",
            "profile_color_grey" to "Grey",
            "profile_color_custom" to "Custom",
        )
    }

    @Test
    fun theLoginCopyIsInTheBundle() {
        assertCopy(
            "auth_sign_in" to "Sign In",
            "auth_sign_up" to "Sign Up",
            "auth_toggle_have_account" to "Already have an account? Sign In",
            "auth_toggle_no_account" to "Don't have an account? Sign Up",
            "auth_continue_offline" to "Continue Offline",
            "auth_continue_without_account" to "Continue without an account",
            "auth_connect_server" to "Connect your server",
            "auth_project_url" to "Project URL",
            "auth_anon_key_publishable" to "Anon key (publishable)",
            "auth_save" to "Save",
        )
    }

    /** Every key is in the English bundle with the wording the screen had, and in the Russian one too. */
    private fun assertCopy(vararg copy: Pair<String, String>) {
        copy.forEach { (key, english) ->
            assertEquals(english, bundleString("values", key), "the English wording of " + key + " changed")
            val russian = bundleString("values-ru", key)
            assertTrue(russian.isNotEmpty(), key + " has no Russian text")
        }
    }
}
