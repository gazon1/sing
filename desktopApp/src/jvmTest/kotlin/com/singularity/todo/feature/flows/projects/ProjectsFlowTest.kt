package com.singularity.todo.feature.flows.projects

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.sync.PendingSyncDocumentKey
import com.singularity.todo.core.sync.PendingSyncSnapshot
import com.singularity.todo.core.sync.SyncRepository
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.test.fakes.FakeSyncRepository
import com.singularity.todo.test.helpers.assertContentDescriptionNotDisplayed
import com.singularity.todo.test.helpers.assertContentDescriptionReachable
import com.singularity.todo.test.helpers.assertNodeDisplayed
import com.singularity.todo.test.helpers.assertTagDisplayed
import com.singularity.todo.test.helpers.assertTextDisplayed
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.awaitTagGone
import com.singularity.todo.test.helpers.clickTag
import com.singularity.todo.test.helpers.clickText
import com.singularity.todo.test.helpers.openAllProjects
import com.singularity.todo.test.helpers.runDesktopAppTest
import com.singularity.todo.test.helpers.typeIntoTag
import kotlinx.coroutines.flow.first
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.koin.dsl.module
import kotlin.test.Test

/**
 * Desktop mirror of `Maestro/flows/projects/01-open-detail.yaml`, and the owner
 * of scenario `NEGATIVE-03` (see
 * `scripts/src/traceability/scenarios/negative/NEGATIVE-03.yaml`).
 *
 * The project list is no longer a tab — it is reached from the drawer's Projects
 * section — so the flow opens it from the menu.
 *
 * Both tiers create a project from the list's own bar (`+`,
 * [TestTags.PROJECTS_CREATE_BUTTON]): the shell FAB that used to open the editor
 * is gone (#2735), so the selector is the same on both platforms and the flow is
 * the same: menu → list → create → name → save → card → detail.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class ProjectsFlowTest {
    @Test
    fun a_pending_project_is_marked_in_its_list_until_it_is_synced() {
        val sync = FakeSyncRepository()
        runDesktopAppTest(overrides = module { single<SyncRepository> { sync } }) { koin ->
            openAllProjects()
            clickTag(TestTags.PROJECTS_CREATE_BUTTON)
            typeIntoTag(TestTags.PROJECT_EDITOR_NAME_INPUT, "Waiting project")
            clickTag(TestTags.PROJECT_EDITOR_SAVE)
            assertTagDisplayed(TestTags.projectCard("Waiting project"))
            val project =
                koin
                    .get<ProjectsRepository>()
                    .observeAll()
                    .first()
                    .single { it.name == "Waiting project" }
            val key = PendingSyncDocumentKey(DocType.Project.key, project.id.value)
            sync.setPendingSync(PendingSyncSnapshot(setOf(key), hasPending = true))
            assertContentDescriptionReachable("Waiting to sync")
            sync.setPendingSync(PendingSyncSnapshot())
            assertContentDescriptionNotDisplayed("Waiting to sync")
        }
    }

    /**
     * The owner of `NEGATIVE-03`.
     *
     * The Android flow that used to carry it (`Maestro/flows/negative/03-empty-projects.yaml`)
     * was retired: the empty state is asserted here, and the flow's device-only
     * residue — the menu route, scrolled to the fold — is carried by
     * `Maestro/flows/menu/04-all-projects.yaml`, which walks the same
     * `menu_all_projects` path into the list.
     */
    @Test
    @DisplayName("NEGATIVE-03 the project list starts empty and offers to create one")
    fun the_project_list_starts_empty() =
        runDesktopAppTest(checkA11y = true) {
            openAllProjects()

            // The project list is not a tab any more — it is a screen the menu
            // opens — so there is no tab to be "current"; the screen's own empty
            // state is the assertion.
            assertTextDisplayed("No projects yet")
            assertTagDisplayed(TestTags.PROJECTS_CREATE_BUTTON)
        }

    @Test
    fun creating_a_project_puts_a_card_in_the_list() =
        runDesktopAppTest {
            openAllProjects()
            clickTag(TestTags.PROJECTS_CREATE_BUTTON)

            typeIntoTag(TestTags.PROJECT_EDITOR_NAME_INPUT, "Project Alpha")
            clickTag(TestTags.PROJECT_EDITOR_SAVE)

            // The card is tagged by slug, so this also proves the name round-tripped
            // through save and into the list.
            assertTagDisplayed(TestTags.projectCard("Project Alpha"))
        }

    @Test
    fun opening_a_project_reaches_its_detail_screen() =
        runDesktopAppTest(checkA11y = true) {
            openAllProjects()
            clickTag(TestTags.PROJECTS_CREATE_BUTTON)
            typeIntoTag(TestTags.PROJECT_EDITOR_NAME_INPUT, "Project Alpha")
            clickTag(TestTags.PROJECT_EDITOR_SAVE)

            awaitTag(TestTags.projectCard("Project Alpha")).performClick()

            // The quick-add field only exists in the detail screen's Content state:
            // while the detail VM is Loading, the screen renders a LoadingIndicator
            // instead. Waiting for the tag is therefore waiting for the data, which
            // is what this assertion is actually about.
            assertTagDisplayed(TestTags.PROJECT_DETAIL_QUICK_ADD)

            // The project *name* is deliberately not asserted: it matches both the
            // detail screen's top-bar title and the still-populated name field.
            // The card must be gone, but the outgoing screen stays composed until the
            // incoming one resolves, so this waits instead of checking once.
            awaitTagGone(TestTags.projectCard("Project Alpha"))
        }

    /**
     * The project's overflow menu offers closing it, and the confirmation says what
     * the cascade will close before anything is written.
     *
     * The menu is a popup window of its own, and the sheet is a bottom sheet — so
     * both live outside the screen's own semantics tree, and both are reached by
     * what the user sees rather than by a tag.
     */
    @Test
    fun closing_a_project_asks_what_the_cascade_will_close() =
        runDesktopAppTest(checkA11y = true) {
            openAllProjects()
            clickTag(TestTags.PROJECTS_CREATE_BUTTON)
            typeIntoTag(TestTags.PROJECT_EDITOR_NAME_INPUT, "Project Alpha")
            clickTag(TestTags.PROJECT_EDITOR_SAVE)

            awaitTag(TestTags.projectCard("Project Alpha")).performClick()
            assertTagDisplayed(TestTags.PROJECT_DETAIL_QUICK_ADD)

            clickTag(TestTags.PROJECT_DETAIL_OVERFLOW)
            assertTextDisplayed("Close project")

            clickText("Close project")
            assertTextDisplayed("Close project?")
            // The body is one multi-line Text node, so the wording is matched as a
            // substring of it rather than as an exact node text.
            assertNodeDisplayed(
                matcher = hasText("This project has no open tasks", substring = true),
                description = "the close confirmation body",
            )
        }
}
