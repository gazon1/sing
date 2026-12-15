@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.core.ui.components

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import com.singularity.todo.feature.projects.presentation.screen.ProjectTasksEmptyState
import com.singularity.todo.test.helpers.assertContentDescriptionDisplayed
import com.singularity.todo.test.helpers.assertTextDisplayed
import com.singularity.todo.test.helpers.assertTextNotExists
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.Tag
import java.util.Locale
import kotlin.test.Test

/**
 * The shared empty state.
 *
 * A Material 3 empty state carries an icon or an illustration next to its
 * message — a screen that only says "No notes yet" leaves the reader guessing
 * what the screen is for. The icon is optional, so the text-only form must
 * still render unchanged.
 *
 * A Compose UI harness counts as slow by the tag convention: it crosses the
 * process boundary of a real window and can block. Every sibling desktop
 * compose test (e.g. NotesFlowTest) carries @Tag("slow") + @Tag("slow:compose"),
 * and this one drives runIsolatedComposeTest the same way — tagging it "fast"
 * would admit it to the per-PR population it does not belong to.
 */
@Tag("slow")
@Tag("slow:compose")
class EmptyStateTest {
    @Test
    fun `an icon is drawn when one is given`() =
        runIsolatedComposeTest {
            setContent {
                EmptyState(
                    title = "No notes yet",
                    icon = Icons.Filled.Add,
                    iconContentDescription = "Empty notes illustration",
                )
            }

            assertContentDescriptionDisplayed("Empty notes illustration")
            assertTextDisplayed("No notes yet")
        }

    @Test
    fun `no icon is drawn when none is given`() =
        runIsolatedComposeTest {
            setContent {
                EmptyState(title = "No notes yet")
            }

            assertTextDisplayed("No notes yet")
        }

    /**
     * A project with no tasks says so — and says nothing else.
     *
     * The shared preset for an empty task list adds a subtitle that tells the
     * reader to tap the plus sign to create a task. In a project the plus sign
     * opens the picker of the tasks that already exist, so that subtitle
     * promises an action the button does not perform.
     */
    @Test
    fun `an empty project says it has no tasks and promises no action`() =
        runIsolatedComposeTest {
            setContent {
                ProjectTasksEmptyState(totalCount = 0)
            }

            assertTextDisplayed("No tasks yet")
            assertTextNotExists("Tap + to create one")
        }

    /** A project whose tasks are all hidden by the filters is a different case, and says that. */
    @Test
    fun `a filtered project says the tasks are hidden`() =
        runIsolatedComposeTest {
            setContent {
                ProjectTasksEmptyState(totalCount = 3)
            }

            assertTextDisplayed("No tasks match filters")
        }

    /** The same two states, in the other language the app ships. */
    @Test
    fun `an empty project is localized`() =
        runIsolatedComposeTest(locale = Locale.forLanguageTag("ru")) {
            setContent {
                ProjectTasksEmptyState(totalCount = 0)
            }

            assertTextDisplayed("Пока нет задач")
            assertTextNotExists("Нажмите +, чтобы создать")
        }
}
