package com.singularity.todo.feature.flows.agenda

import androidx.compose.ui.test.ExperimentalTestApi
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.agenda.domain.logic.AgendaPresets
import com.singularity.todo.feature.agenda.domain.model.AgendaDefinition
import com.singularity.todo.feature.agenda.domain.model.SavedAgendaViewFactory
import com.singularity.todo.feature.agenda.domain.model.toSectionsJson
import com.singularity.todo.feature.agenda.domain.port.SavedAgendaViewsRepository
import com.singularity.todo.test.helpers.assertTagInMergedTree
import com.singularity.todo.test.helpers.clickTag
import com.singularity.todo.test.helpers.runDesktopAppTest
import com.singularity.todo.test.helpers.tapTab
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.time.Clock

/**
 * The saved-agenda card's tags must exist in the **merged** semantics tree.
 *
 * The card's identity tag belongs on the `Card` — that is the merging node, so
 * that is where the card's identity has to live. The overflow button is a
 * *child* of that card: a tag below a merging node does not survive the merge,
 * so the child tag has to be proven reachable rather than assumed.
 *
 * The overflow menu's items live in their own window, which is a root of its
 * own; they are asserted after the menu is open, because a menu that is not
 * open is not rendered.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class SavedAgendaTagReachabilityFlowTest {
    @Test
    fun `the card, its overflow button and the menu actions are addressable`() =
        runDesktopAppTest(checkA11y = true) { koin ->
            createView(koin, "Reachable View")

            tapTab("Inbox")
            clickTag(TestTags.AGENDA_SAVED_VIEWS_BUTTON)

            assertTagInMergedTree(TestTags.savedAgendaCard("reachable_view"), "saved agenda list")
            assertTagInMergedTree(TestTags.SAVED_AGENDA_OVERFLOW_BUTTON, "saved agenda list")

            clickTag(TestTags.SAVED_AGENDA_OVERFLOW_BUTTON)

            assertTagInMergedTree(TestTags.SAVED_AGENDA_MENU_EDIT, "saved agenda overflow menu")
            assertTagInMergedTree(TestTags.SAVED_AGENDA_MENU_COPY_TO_PROFILE, "saved agenda overflow menu")
            assertTagInMergedTree(TestTags.SAVED_AGENDA_MENU_DELETE, "saved agenda overflow menu")
        }

    private suspend fun createView(
        koin: org.koin.core.Koin,
        name: String,
    ) {
        val repo = koin.get<SavedAgendaViewsRepository>()
        val definition = AgendaDefinition(name, AgendaPresets.All.sections)
        repo.upsert(
            SavedAgendaViewFactory.create(
                userId = UserId.anonymous,
                name = name,
                sectionsJson = definition.toSectionsJson(),
                now = Clock.System.now(),
            ),
        )
    }
}
