package com.singularity.todo.core.ui.components

import com.singularity.todo.core.ui.bundleString
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The shared copy the app says in every screen is said by the bundle.
 *
 * The link dialog, the date picker's quick actions, the empty states and the
 * rich editor's toolbar are shared widgets: a screen that shows one of them
 * shows it in the language of the screen, in Russian as much as in English.
 * The words are therefore claims about the **bundle** — the composable can
 * only be as translated as the resources behind it — so the test reads the
 * bundle the way the production code reads it.
 *
 * The empty states are two kinds of thing, and the test keeps them apart: the
 * shared empty-state keys are the component's own copy, while a screen with
 * its own copy keeps its own key.
 */
@Tag("fast")
class SharedUiCopyBundleTest {
    @Test
    fun theDatePickerQuickActionsAreInBothLanguages() {
        assertEquals("Today", bundleString("values", "date_today"))
        assertEquals("Tomorrow", bundleString("values", "date_tomorrow"))
        assertEquals("Сегодня", bundleString("values-ru", "date_today"))
        assertEquals("Завтра", bundleString("values-ru", "date_tomorrow"))
    }

    @Test
    fun theLinkDialogCopyIsInBothLanguages() {
        assertEquals("Insert Link", bundleString("values", "link_dialog_title"))
        assertEquals("URL", bundleString("values", "link_dialog_url"))
        assertEquals("Insert", bundleString("values", "action_insert"))
        assertEquals("Вставить ссылку", bundleString("values-ru", "link_dialog_title"))
        assertEquals("Вставить", bundleString("values-ru", "action_insert"))
    }

    @Test
    fun theInternalLinkPickerCopyIsInBothLanguages() {
        assertEquals("Search notes and tasks...", bundleString("values", "link_picker_placeholder"))
        assertEquals("Type to search notes and tasks", bundleString("values", "link_picker_hint"))
        assertEquals("No results found", bundleString("values", "link_picker_no_results"))
        assertEquals("Note", bundleString("values", "link_kind_note"))
        assertEquals("Task", bundleString("values", "link_kind_task"))
        assertEquals("Поиск заметок и задач...", bundleString("values-ru", "link_picker_placeholder"))
        assertEquals("Ничего не найдено", bundleString("values-ru", "link_picker_no_results"))
        assertEquals("Заметка", bundleString("values-ru", "link_kind_note"))
        assertEquals("Задача", bundleString("values-ru", "link_kind_task"))
    }

    @Test
    fun theEditorToolbarNamesItsActionsInBothLanguages() {
        assertEquals("Bold", bundleString("values", "editor_bold"))
        assertEquals("Bullet list", bundleString("values", "editor_bullet_list"))
        assertEquals("More formatting options", bundleString("values", "editor_more_options"))
        assertEquals("Полужирный", bundleString("values-ru", "editor_bold"))
        assertEquals("Маркированный список", bundleString("values-ru", "editor_bullet_list"))
        assertEquals("Другие параметры форматирования", bundleString("values-ru", "editor_more_options"))
    }

    @Test
    fun theBuiltInEmptyStatesSayWhatTheySayInEnglish() {
        assertEquals("No tasks yet", bundleString("values", "empty_no_tasks"))
        assertEquals("Tap + to create one", bundleString("values", "empty_no_tasks_subtitle"))
        assertEquals("No results", bundleString("values", "empty_no_results"))
        assertEquals("Try a different search", bundleString("values", "empty_try_different_search"))
        assertEquals("Nothing here", bundleString("values", "empty_nothing_here"))
        assertEquals("No notes yet", bundleString("values", "empty_no_notes"))
        assertEquals(
            "Notes keep your ideas, lists and plans in one place",
            bundleString("values", "empty_no_notes_subtitle"),
        )
    }

    @Test
    fun theBuiltInEmptyStatesAreTranslated() {
        listOf(
            "empty_no_tasks",
            "empty_no_tasks_subtitle",
            "empty_no_results",
            "empty_try_different_search",
            "empty_nothing_here",
            "empty_no_notes",
            "empty_no_notes_subtitle",
        ).forEach { key ->
            val english = bundleString("values", key)
            val russian = bundleString("values-ru", key)
            assertTrue(english.isNotEmpty(), key + " has no English text")
            assertTrue(russian.isNotEmpty(), key + " has no Russian text")
            assertNotEquals(english, russian, key + " was not translated")
        }
    }

    /** A screen with its own copy keeps its own key — it is not forced into a shared one. */
    @Test
    fun theCallersOwnCopyIsItsOwnKey() {
        val ownCopyKey = "empty_no_tasks_match_filters"
        assertTrue(ownCopyKey !in listOf("empty_no_tasks", "empty_no_tasks_subtitle"))
        assertEquals("No tasks match filters", bundleString("values", ownCopyKey))
        assertEquals("Ни одна задача не подходит под фильтры", bundleString("values-ru", ownCopyKey))
    }
}
