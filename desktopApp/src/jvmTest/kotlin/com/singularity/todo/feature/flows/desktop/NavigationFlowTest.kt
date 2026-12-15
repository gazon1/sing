package com.singularity.todo.feature.flows.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.performClick
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.nav.DestinationKind
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.projects.domain.model.ProjectDocument
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.helpers.DesktopShell
import com.singularity.todo.test.helpers.assertContentDescriptionDisplayed
import com.singularity.todo.test.helpers.assertContentDescriptionReachable
import com.singularity.todo.test.helpers.assertCurrentTab
import com.singularity.todo.test.helpers.assertTagDisplayed
import com.singularity.todo.test.helpers.assertTextDisplayed
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.clickScreenBack
import com.singularity.todo.test.helpers.openAllProjects
import com.singularity.todo.test.helpers.openDrawer
import com.singularity.todo.test.helpers.runDesktopAppTest
import com.singularity.todo.test.helpers.tapTab
import com.singularity.todo.test.helpers.tasks
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * Desktop mirror of `Maestro/flows/nav/bottom-nav-tabs.yaml`.
 *
 * The Android flow walks the bottom bar; desktop reaches the same six
 * destinations through the `ModalNavigationDrawer` hamburger instead.
 *
 * Every arrival is asserted on content the destination itself renders — never on
 * the drawer entry, which slides off-screen as soon as it is tapped. A tap that
 * silently no-ops therefore fails instead of passing on a leftover node.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class NavigationFlowTest {
    @Test
    fun drawer_exposes_every_destination() =
        runDesktopAppTest(clock = CLOCK, checkA11y = true) {
            openDrawer()

            DesktopShell.TABS.forEach { label ->
                assertContentDescriptionReachable(label)
            }
            // "Reachable", not "displayed": the drawer is a scrolling column and Settings is
            // the last entry, below the fold of the 1024x768 test window. Asserting
            // `assertIsDisplayed` on it would be asserting the absence of scrolling — a
            // regression that makes the drawer scrollable would fail the test, while the
            // defect that actually shipped (a drawer that clips its last destination and
            // cannot open it at all) would pass.
            DesktopShell.MENU_ENTRIES.forEach { label ->
                assertContentDescriptionReachable(label)
            }
        }

    @Test
    fun pomodoro_and_calendar_render_their_own_screens() =
        runDesktopAppTest(clock = CLOCK, checkA11y = true) {
            // The phase label is tagged, so this proves the Pomodoro VM produced state
            // rather than merely that the drawer entry was clicked.
            tapTab("Pomodoro")
            assertTagDisplayed(TestTags.Pomodoro.PHASE_LABEL)

            // The month grid's weekday columns exist only in the calendar.
            tapTab("Calendar")
            assertTextDisplayed("Mon")
            assertTextDisplayed("Sun")
        }

    @Test
    @DisplayName("NAV-01 the bottom navigation bar no longer holds a Calendar button")
    fun the_calendar_is_not_a_tab() =
        runDesktopAppTest(clock = CLOCK, checkA11y = true) {
            openDrawer()

            // The bar lost exactly one entry: the Calendar is not among the tabs,
            // and the tabs that are left are still there.
            assertTrue(
                "Calendar" !in DesktopShell.TABS,
                "the Calendar is a tab again: ${DesktopShell.TABS}",
            )
            assertContentDescriptionReachable("Pomodoro")

            // And it did not disappear — it moved to the menu, which is where the
            // rest of the app's destinations live.
            assertContentDescriptionReachable("Calendar")
        }

    @Test
    fun inbox_is_reachable_from_the_default_today_tab() =
        runDesktopAppTest(clock = CLOCK, checkA11y = true) {
            // Both agendas are empty on a fresh database and the title text is
            // ambiguous, so the drawer's own Selected semantics is what proves the
            // tab actually switched.
            assertCurrentTab("Today")

            tapTab("Inbox")

            assertCurrentTab("Inbox")
        }

    /**
     * #2527 — every menu destination can be left again through its back control.
     *
     * Some destinations draw their own arrow; the rest let the shell draw one. The
     * harness picks whichever control is displayed, so this test checks the user-facing
     * contract — a menu destination can be left — without pinning which layer owns the
     * arrow for every destination.
     *
     * The list comes from [DestinationKind.menuEntries] and not from
     * `DesktopShell.MENU_ENTRIES`: the helper is a hand-written copy of the drawer's
     * labels and it drifted (it still names the Calendar, which is a tab, and never
     * names Proposals, Pomodoro or AI Usage). A loop over a stale copy silently skips
     * destinations — exactly the gap this test exists to close — so it reads the list
     * the drawer itself draws.
     *
     * Arrival is asserted by the shell's own selection, not by the back control alone: it
     * only says the navigation state permits a pop, and would still appear on a
     * destination that pushed its route and rendered nothing.
     */
    @Test
    fun every_menu_destination_can_be_left_again_through_the_shell_back_arrow() =
        runDesktopAppTest(clock = CLOCK, checkA11y = true) {
            DestinationKind.menuEntries.forEach { destination ->
                val label = desktopMenuLabel(destination)
                tapTab(label)

                assertCurrentTab(label)

                // Waits for whichever back control the destination draws, and clicks it.
                clickScreenBack()

                // Back on the tab the flow came from — the FAB only exists there.
                assertContentDescriptionDisplayed(DesktopShell.FAB_ADD_TASK)
                assertCurrentTab("Today")
            }
        }

    /**
     * #2527 — leaving a destination returns to the tab it was opened from, not to Today.
     *
     * The loop above enters every destination from Today, so it cannot tell "back
     * restores the origin" from "back always goes to Today" — a regression that
     * hardcoded Today would pass it. This test starts on another tab, and the difference
     * between the two answers is the whole claim the issue makes about restoring the
     * origin.
     *
     * One destination is enough here: what is under test is the origin, and the loop
     * above already covers which destinations exist and that each one can be left.
     */
    @Test
    fun leaving_a_menu_destination_returns_to_the_tab_it_was_opened_from() =
        runDesktopAppTest(clock = CLOCK, checkA11y = true) {
            tapTab("Inbox")
            assertCurrentTab("Inbox")

            tapTab("Statistics")
            assertCurrentTab("Statistics")

            clickScreenBack()

            // Inbox, not Today: the flow came from Inbox, and Today is where a
            // hardcoded back would land.
            assertCurrentTab("Inbox")
        }

    /**
     * The project list is no longer a tab: it is a screen the menu opens. The
     * round trip it used to make — a tab holding the list, a tab switch, and
     * back — is now a round trip through the menu.
     */
    @Test
    fun project_detail_survives_a_round_trip_through_the_menu() =
        runDesktopAppTest(
            clock = CLOCK,
            checkA11y = true,
        ) { koin ->
            val epoch = Instant.fromEpochMilliseconds(0)
            koin.get<ProjectsRepository>().upsert(
                ProjectDocument(
                    Project(
                        id = ProjectId.fromString("robot-project-roundtrip"),
                        name = "Roadmap",
                        color = 0xFF2196F3.toInt(),
                        createdAt = epoch,
                        updatedAt = epoch,
                        userId = koin.get<ProfileAwareCurrentUser>().scopedUserId.value,
                    ),
                    // The document claims the groups it carries, and it carries none.
                    emptySet(),
                ),
            )

            openAllProjects()
            awaitTag(TestTags.projectCard("Roadmap")).performClick()
            awaitTag(TestTags.PROJECT_DETAIL_QUICK_ADD)

            // Leave the project and come back through the menu: the project is
            // still there. The project detail draws a back arrow of its own, so
            // that arrow is the one that leaves it — the shell's control stands
            // down while a screen owns one, so the two never stack.
            clickScreenBack()
            openAllProjects()
            awaitTag(TestTags.projectCard("Roadmap")).performClick()

            awaitTag(TestTags.PROJECT_DETAIL_QUICK_ADD)
        }

    /**
     * REQ-NAV-002 — a cross-feature open must not degrade into back-navigation.
     *
     * Before the open policy, the project list entry's `onExitGraph` allow-list was
     * `{ nav.goBack() }`, so `ProjectsNavigator.openTask` from the project detail
     * opened underneath the project list was silently swallowed: the app fell
     * back to the project list instead of opening the task. The uniform policy
     * callback makes the same request resolve to `ExitAndOpen` and push the
     * tasks graph on top of the project list — the project staying underneath
     * for Back.
     */
    @Test
    fun project_detail_task_opens_from_the_project_list_instead_of_falling_back() =
        runDesktopAppTest(
            clock = CLOCK,
            checkA11y = true,
        ) { koin ->
            val epoch = Instant.fromEpochMilliseconds(0)
            val project =
                koin.get<ProjectsRepository>().upsert(
                    ProjectDocument(
                        Project(
                            id = ProjectId.fromString("robot-project-policy"),
                            name = "Roadmap",
                            color = 0xFF2196F3.toInt(),
                            createdAt = epoch,
                            updatedAt = epoch,
                            userId = koin.get<ProfileAwareCurrentUser>().scopedUserId.value,
                        ),
                        // The document claims the groups it carries, and it carries none.
                        emptySet(),
                    ),
                )
            tasks(koin).given(due = today, title = "Ship the policy", projectId = project.id)

            openAllProjects()
            awaitTag(TestTags.projectCard("Roadmap")).performClick()
            awaitTag(TestTags.PROJECT_DETAIL_QUICK_ADD)

            // The open that used to be swallowed → task detail must appear.
            awaitTag(TestTags.taskItem("Ship the policy")).performClick()
            assertTagDisplayed(TestTags.TASK_EDITOR_TITLE_INPUT)
            assertTextDisplayed("Ship the policy")

            // Back returns to the project — the origin stayed underneath (REQ-NAV-001).
            clickScreenBack()
            assertTagDisplayed(TestTags.PROJECT_DETAIL_QUICK_ADD)
        }

    private companion object {
        /** Mid-month, so no assertion in this file straddles a boundary. */
        val FIXED_NOW: Instant = Instant.parse("2026-09-16T10:00:00Z")
        val CLOCK: FakeClock = FakeClock(FIXED_NOW)
        val today: LocalDate = LocalDate(2026, 9, 16)
    }
}

private fun desktopMenuLabel(destination: com.singularity.todo.feature.nav.AppDestination): String =
    when (destination) {
        com.singularity.todo.feature.nav.AppDestination.Statistics -> "Statistics"
        com.singularity.todo.feature.nav.AppDestination.Notes -> "Notes"
        com.singularity.todo.feature.nav.AppDestination.AiChat -> "AI Chat"
        com.singularity.todo.feature.nav.AppDestination.Search -> "Search"
        com.singularity.todo.feature.nav.AppDestination.Archive -> "Archive"
        com.singularity.todo.feature.nav.AppDestination.Calendar -> "Calendar"
        com.singularity.todo.feature.nav.AppDestination.ProfileSwitcher -> "Profiles"
        com.singularity.todo.feature.nav.AppDestination.Settings -> "Settings"
        else -> error("Unexpected menu destination: $destination")
    }
