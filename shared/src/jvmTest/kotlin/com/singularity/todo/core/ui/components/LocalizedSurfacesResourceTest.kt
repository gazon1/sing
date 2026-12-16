package com.singularity.todo.core.ui.components

import com.singularity.todo.core.ui.bundleString
import com.singularity.todo.core.ui.repositoryRoot
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The shared surfaces a person reads are named in the language of the device.
 *
 * ## What this pins, and why it is not a Compose test
 *
 * The link dialog, the date-picker shortcuts and the empty states took their
 * text from a literal in the source — the date picker said "Сегодня" on every
 * device, whatever language it was set to. The fix is to read the text from
 * the resource bundle, so "a Russian device reads Russian" is a claim about
 * the **bundle**: a composable can only be as translated as the resources
 * behind it.
 *
 * Asserting that by rendering would mean setting the process's default locale
 * and hoping the resource cache had not already been filled by another test — a
 * global, order-dependent change to every test in the module. Reading the two
 * files the build feeds into that cache says the same thing without touching
 * the process.
 *
 * The second half of the test reads the *source* of the surfaces instead: a
 * literal in a composable is a language the bundle cannot translate, and the
 * one that was there is worth keeping out.
 */
@Tag("fast")
class LocalizedSurfacesResourceTest {
    @Test
    fun `the date picker shortcuts are named in the default bundle`() {
        listOf("date_today", "date_tomorrow").forEach { key ->
            assertTrue(
                bundleString("values", key).isNotEmpty(),
                "values/strings.xml must define `$key`, the shortcut the date picker wears",
            )
        }
    }

    @Test
    fun `the date picker shortcuts are russian, not the english word`() {
        listOf("date_today", "date_tomorrow").forEach { key ->
            val english = bundleString("values", key)
            val russian = bundleString("values-ru", key)

            assertTrue(russian.isNotEmpty(), "values-ru/strings.xml must translate `$key`")
            assertNotEquals(english, russian, "the Russian bundle carries the English `$key`")
            assertTrue(
                russian.any { it in '\u0410'..'\u044f' },
                "the Russian `$key` '$russian' has no Cyrillic in it",
            )
        }
    }

    @Test
    fun `the link dialog and the internal link picker are translated`() {
        listOf(
            "link_dialog_title",
            "link_dialog_url",
            "action_insert",
            "link_picker_placeholder",
            "link_picker_hint",
            "link_picker_no_results",
            "link_kind_note",
            "link_kind_task",
        ).forEach { key ->
            assertTrue(
                bundleString("values", key).isNotEmpty(),
                "values/strings.xml must define `$key`",
            )
            assertTrue(
                bundleString("values-ru", key).isNotEmpty(),
                "values-ru/strings.xml must translate `$key`",
            )
        }
    }

    @Test
    fun `the empty states are translated`() {
        listOf(
            "empty_no_notes",
            "empty_no_notes_subtitle",
            "empty_no_tasks",
            "empty_no_tasks_subtitle",
            "empty_no_results",
            "empty_no_results_found",
            "empty_nothing_here",
            "empty_something_went_wrong",
            "empty_try_different_search",
            "action_create_note",
            "action_create_task",
            "action_retry",
        ).forEach { key ->
            val english = bundleString("values", key)
            val russian = bundleString("values-ru", key)

            assertTrue(english.isNotEmpty(), "values/strings.xml must define `$key`")
            assertTrue(russian.isNotEmpty(), "values-ru/strings.xml must translate `$key`")
            assertNotEquals(english, russian, "the Russian bundle carries the English `$key`")
        }
    }

    @Test
    fun `the editor toolbar names every action in both bundles`() {
        listOf(
            "editor_bold",
            "editor_italic",
            "editor_underline",
            "editor_strikethrough",
            "editor_heading_1",
            "editor_heading_2",
            "editor_heading_3",
            "editor_bullet_list",
            "editor_numbered_list",
            "editor_inline_code",
            "editor_align_left",
            "editor_align_center",
            "editor_align_right",
            "editor_external_link",
            "editor_internal_link",
            "editor_remove_link",
            "editor_redo",
            "editor_more_options",
        ).forEach { key ->
            val english = bundleString("values", key)
            val russian = bundleString("values-ru", key)

            assertTrue(english.isNotEmpty(), "values/strings.xml must define `$key`")
            assertTrue(russian.isNotEmpty(), "values-ru/strings.xml must translate `$key`")
            assertNotEquals(english, russian, "the Russian bundle carries the English `$key`")
        }
    }

    @Test
    fun `the localized surfaces hold no text of their own`() {
        listOf(
            "core/ui/components/sheet/DatePickerSheet.kt",
            "core/ui/rich/LinkUrlDialog.kt",
            "core/ui/rich/InternalLinkPickerSheet.kt",
            "core/ui/rich/EditorToolbar.kt",
        ).forEach { path ->
            val source = File(repositoryRoot(), "shared/src/commonMain/kotlin/com/singularity/todo/$path").readText()
            val cyrillic = source.filter { it in '\u0400'..'\u04FF' }
            assertTrue(
                cyrillic.isEmpty(),
                "$path holds the literal '$cyrillic', a language the bundle cannot translate",
            )
        }
    }

    @Test
    fun `date picker uses the shortcut resources`() {
        val source = source("core/ui/components/sheet/DatePickerSheet.kt")

        assertTrue(source.contains("Res.string.date_today"), "DatePickerSheet must use Res.string.date_today")
        assertTrue(source.contains("Res.string.date_tomorrow"), "DatePickerSheet must use Res.string.date_tomorrow")
        assertTrue(source.contains("stringResource(Res.string.date_today)"), "DatePickerSheet must render date_today")
        assertTrue(
            source.contains("stringResource(Res.string.date_tomorrow)"),
            "DatePickerSheet must render date_tomorrow",
        )
    }

    @Test
    fun `link dialog uses its resource keys`() {
        val source = source("core/ui/rich/LinkUrlDialog.kt")

        listOf(
            "Res.string.link_dialog_title",
            "Res.string.link_dialog_url",
            "Res.string.action_insert",
            "Res.string.action_cancel",
        ).forEach { key ->
            assertTrue(source.contains(key), "LinkUrlDialog must use $key")
        }
        assertTrue(
            source.contains("stringResource(Res.string.link_dialog_title)"),
            "LinkUrlDialog must render title resource",
        )
        assertTrue(
            source.contains("stringResource(Res.string.action_insert)"),
            "LinkUrlDialog must render insert resource",
        )
    }

    @Test
    fun `internal link picker uses its resource keys`() {
        val source = source("core/ui/rich/InternalLinkPickerSheet.kt")

        listOf(
            "Res.string.link_picker_placeholder",
            "Res.string.link_picker_hint",
            "Res.string.link_picker_no_results",
            "Res.string.link_kind_note",
            "Res.string.link_kind_task",
            "Res.string.untitled_note",
        ).forEach { key ->
            assertTrue(source.contains(key), "InternalLinkPickerSheet must use $key")
        }
    }

    @Test
    fun `editor toolbar uses action and accessibility resources`() {
        val source = source("core/ui/rich/EditorToolbar.kt")

        listOf(
            "Res.string.editor_bold",
            "Res.string.editor_italic",
            "Res.string.editor_underline",
            "Res.string.editor_strikethrough",
            "Res.string.editor_heading_1",
            "Res.string.editor_heading_2",
            "Res.string.editor_heading_3",
            "Res.string.editor_bullet_list",
            "Res.string.editor_numbered_list",
            "Res.string.editor_inline_code",
            "Res.string.editor_align_left",
            "Res.string.editor_align_center",
            "Res.string.editor_align_right",
            "Res.string.editor_external_link",
            "Res.string.editor_internal_link",
            "Res.string.editor_remove_link",
            "Res.string.editor_redo",
            "Res.string.editor_more_options",
            "Res.string.undo",
        ).forEach { key ->
            assertTrue(source.contains(key), "EditorToolbar must use $key")
        }
        assertTrue(
            source.contains("stringResource(button.label)"),
            "EditorToolbar must render action labels via resources",
        )
        assertTrue(
            source.contains("contentDescription = stringResource(Res.string.undo)"),
            "Undo must use resource description",
        )
        assertTrue(
            source.contains("contentDescription = stringResource(Res.string.editor_redo)"),
            "Redo must use resource description",
        )
    }

    @Test
    fun `empty and error surfaces use shared resources and keep custom contracts`() {
        val emptyState = source("core/ui/components/EmptyState.kt")
        val stateful = source("core/ui/components/StatefulContent.kt")
        val notes = source("feature/notes/presentation/screen/NotesListScreen.kt")

        assertTrue(emptyState.contains("title: String"), "EmptyState must keep caller-provided title")
        assertTrue(emptyState.contains("subtitle: String? = null"), "EmptyState must keep caller-provided subtitle")
        assertTrue(emptyState.contains("text = title"), "EmptyState must render caller-provided title")
        assertTrue(emptyState.contains("text = it"), "EmptyState must render caller-provided subtitle")

        assertTrue(stateful.contains("errorTitle: String? = null"), "StatefulContent must keep custom errorTitle")
        assertTrue(
            stateful.contains("title = errorTitle ?: stringResource(Res.string.empty_something_went_wrong)"),
            "StatefulContent must prefer caller-provided errorTitle over default resource",
        )

        assertTrue(notes.contains("Res.string.empty_no_notes"), "NotesListScreen must use empty_no_notes resource")
        assertTrue(
            notes.contains("Res.string.empty_no_notes_subtitle"),
            "NotesListScreen must use empty_no_notes_subtitle resource",
        )
        assertTrue(
            notes.contains("Res.string.action_create_note"),
            "NotesListScreen must use action_create_note resource",
        )
        assertTrue(
            notes.contains("title = stringResource(Res.string.empty_no_notes)"),
            "NotesListScreen must render localized empty title",
        )
    }

    private fun source(path: String): String =
        File(repositoryRoot(), "shared/src/commonMain/kotlin/com/singularity/todo/$path").readText()
}
