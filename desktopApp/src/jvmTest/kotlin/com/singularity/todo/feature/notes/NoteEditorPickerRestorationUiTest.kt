@file:OptIn(ExperimentalTestApi::class)

package com.singularity.todo.feature.notes

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.performTextInput
import com.mohamedrejeb.richeditor.model.RichTextState
import com.singularity.todo.core.text.Revisioned
import com.singularity.todo.core.ui.DraftUiState
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.rich.EditorSession
import com.singularity.todo.core.ui.textfields.TextFieldFlush
import com.singularity.todo.core.ui.theme.SingularityTheme
import com.singularity.todo.feature.notes.presentation.nav.NotesPreviewWrapper
import com.singularity.todo.feature.notes.presentation.screen.NoteEditorScreenContent
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.clickContentDescriptionScrolled
import com.singularity.todo.test.helpers.clickText
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The note editor's internal-link picker comes back with the query it had.
 *
 * ## What this pins
 *
 * The picker is the one overlay of the note editor that carries a payload: the
 * query the person typed. The holder saves that payload, and the sheet that
 * comes back has to show the query again — a picker that comes back empty makes
 * the person type the search a second time, and the payload the holder saved was
 * never the one the person had.
 *
 * The path that is exercised is the production one: the real
 * [NoteEditorScreenContent], the real overlay holder, and the real sheet. A
 * round trip through the codec alone would pass while the screen kept the
 * query nowhere, and that is the defect this test exists for.
 *
 * ## How the two ways back are told apart
 *
 * The query is held twice: in the payload the overlay holder saves, and in the
 * field's own saveable state — the field is a `rememberTextFieldState`, so it
 * writes its own text into the same registry, under its own key.
 *
 * Handing the whole registry back therefore proves nothing about the payload:
 * the field would bring the text back on its own, and the assertion would pass
 * with an empty payload. So the test restores the **overlay entry alone** and
 * drops everything else — the field's own entry included. The text the
 * restored field shows can then only have come from the payload.
 *
 * The harness is a real [SaveableStateRegistry] and a composition that is
 * thrown away and built again the way a rotation builds it — the desktop
 * runtime does not implement the saved-instance-state callbacks
 * `StateRestorationTester` drives, so the registry is driven directly.
 */
@Tag("slow")
@Tag("slow:compose")
class NoteEditorPickerRestorationUiTest {
    @Test
    fun `the internal link picker comes back with the query it had`() =
        runIsolatedComposeTest {
            var registry by
                mutableStateOf(SaveableStateRegistry(restoredValues = null, canBeSaved = { true }))
            var mounted by mutableStateOf(true)

            setContent {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    if (mounted) {
                        Editor()
                    }
                }
            }
            waitForIdle()

            // The picker is opened the way a person opens it: from the
            // formatting bar's overflow menu.
            clickContentDescriptionScrolled("More formatting options")
            clickText("Internal link")

            // The query the person typed.
            awaitTag(TestTags.INTERNAL_LINK_PICKER_QUERY).performTextInput("roadmap")
            waitForIdle()

            // What a rotation hands to the next composition.
            val saved = registry.performSave()

            // Only the overlay's own entry is kept. The query field saves its
            // text as well, and that entry is dropped on purpose: with it, the
            // field would bring the query back on its own and the assertion
            // below would say nothing about the payload.
            val overlayEntries = saved.overlayEntries()
            assertEquals(
                1,
                overlayEntries.size,
                "the overlay holder saved " + overlayEntries.size + " entries, expected one — " +
                    "the holder was downgraded to a plain remember: " + saved,
            )
            val entry = overlayEntries.values.single().single() as String
            assertTrue(
                entry.contains("roadmap"),
                "the overlay entry does not carry the query: " + entry,
            )

            // The composition is rebuilt from nothing, the way a rotation
            // rebuilds it — from the overlay entry alone.
            mounted = false
            waitForIdle()
            registry = SaveableStateRegistry(restoredValues = overlayEntries, canBeSaved = { true })
            mounted = true
            waitForIdle()

            // The picker is back, and it is the picker of the query that was
            // typed: the payload is the person's own text, and it is what the
            // sheet is seeded with. Nothing else was restored, so this text
            // came from the payload.
            awaitTag(TestTags.INTERNAL_LINK_PICKER_QUERY).assertTextContains("roadmap")
        }
}

/**
 * The marker of a saved payload-bearing overlay — the prefix the holder writes.
 *
 * It is the holder's own constant, which is internal to the shared module, so
 * the test knows the prefix by its shape: a class name cannot start with a
 * brace, so the marker is what tells a payload entry from a class name.
 */
private const val OVERLAY_ENTRY_PREFIX = "overlay:"

/**
 * The saved entries that belong to the overlay, with every other entry dropped.
 */
private fun Map<String, List<Any?>>.overlayEntries(): Map<String, List<Any?>> =
    mapNotNull { (key, values) ->
        val entry = values.filterIsInstance<String>().firstOrNull { it.startsWith(OVERLAY_ENTRY_PREFIX) }
        entry?.let { key to listOf<Any?>(it) }
    }.toMap()

/** The note editor's content, without its ViewModel. */
@androidx.compose.runtime.Composable
private fun Editor() {
    val draft =
        EditorState.Editing(
            id = "n1",
            title = Revisioned.initial("Roadmap"),
            html = Revisioned.initial("<p>Discuss the roadmap</p>"),
        )
    SingularityTheme {
        NotesPreviewWrapper {
            val richTextState =
                remember {
                    RichTextState().also { it.setHtml(draft.bodySource.text) }
                }
            val session =
                remember(richTextState) {
                    EditorSession(
                        richTextState = richTextState,
                        lastDispatchedHtml = richTextState.toHtml(),
                        onBodyChange = { _, _ -> },
                        id = draft.id,
                    )
                }
            NoteEditorScreenContent(
                editorState = DraftUiState(draft = draft),
                session = session,
                titleFlush = remember { TextFieldFlush() },
                onTitleChange = {},
                onSaveNow = {},
                onBack = {},
            )
        }
    }
}
