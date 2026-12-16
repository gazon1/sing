@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.feature.accessibility

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.calendar.domain.model.CalendarTaskUi
import com.singularity.todo.feature.calendar.presentation.components.calendar.MiniCalendarPanel
import com.singularity.todo.feature.calendar.presentation.components.calendar.TaskChip
import com.singularity.todo.feature.calendar.presentation.theme.ProvideCalendarPalette
import com.singularity.todo.feature.checklist.components.ChecklistItemRow
import com.singularity.todo.feature.checklist.components.ChecklistRowTags
import com.singularity.todo.feature.nav.ProjectsRoute
import com.singularity.todo.feature.profile.presentation.ProfileColorSwatches
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.projects.domain.state.ProjectDetailIntent
import com.singularity.todo.feature.projects.presentation.components.ProjectDetailActions
import com.singularity.todo.feature.projects.presentation.model.ProjectDetailUi
import com.singularity.todo.feature.projects.presentation.nav.ProjectsNavigator
import com.singularity.todo.feature.projects.presentation.screen.ProjectBodySection
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The clickables of the audited features announce what kind of control they are.
 *
 * A clickable without a role is announced as a bare "clickable": the user is
 * told the element can be activated but not what activating it does. The two
 * accessibility briefs that asked for this (#2104, #2105) cover a list of
 * features; the mechanical half of their acceptance criteria — *every* clickable
 * names a role — is a source scan (`ClickableRoleConventionTest` in `:shared`).
 *
 * This class is the other half: the roles that reach the accessibility tree are
 * the ones a screen reader reads, and only a mounted composition can show that.
 * One representative of each kind is here:
 *
 * - a navigation control (a day cell of the mini calendar),
 * - a tappable chip (a task chip),
 * - a picker entry (a profile colour swatch),
 * - a value toggle (a checklist item's checkbox) next to the row that opens the
 *   item, which must not become a second, competing button.
 * - the two filter switches of the project detail header, which must carry the
 *   state they show and not only the role they announce.
 */
@Tag("slow")
@Tag("slow:compose")
class SemanticsRoleTest {
    @Test
    fun `a mini calendar day cell is a button`() =
        runIsolatedComposeTest(width = 400, height = 400) {
            val date = LocalDate(2026, 10, 12)
            setContent {
                ProvideCalendarPalette {
                    MaterialTheme {
                        MiniCalendarPanel(
                            monthAnchor = date,
                            selectedDate = date,
                            today = date,
                            onDateSelected = {},
                            onClose = {},
                        )
                    }
                }
            }

            awaitTag(TestTags.calendarMiniDay("2026-10-12"))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        }

    @Test
    fun `a task chip is a button`() =
        runIsolatedComposeTest(width = 400, height = 400) {
            setContent {
                ProvideCalendarPalette {
                    MaterialTheme {
                        TaskChip(
                            task =
                                CalendarTaskUi(
                                    id = TaskId("task-1"),
                                    title = "Buy milk",
                                    date = LocalDate(2026, 10, 12),
                                ),
                        )
                    }
                }
            }

            awaitTag(hasText("Buy milk"))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        }

    @Test
    fun `a profile colour swatch is a button`() =
        runIsolatedComposeTest(width = 400, height = 200) {
            setContent {
                MaterialTheme {
                    ProfileColorSwatches(selectedIndex = 0, onSelect = {})
                }
            }

            val roles =
                onAllNodes(hasClickAction())
                    .fetchSemanticsNodes()
                    .map { it.config.getOrNull(SemanticsProperties.Role) }
            assertTrue(roles.isNotEmpty(), "the swatches are clickable, so there is a role to read")
            assertTrue(
                roles.all { it == Role.Button },
                "a colour swatch is a button, but the tree says $roles",
            )
        }

    @Test
    fun `a checklist row opens as a button and ticks as a checkbox`() =
        runIsolatedComposeTest(width = 400, height = 300) {
            val tags = ChecklistRowTags.forChecklistItem(id = "1", title = "Buy milk")
            setContent {
                MaterialTheme {
                    ChecklistItemRow(
                        text = "Buy milk",
                        checked = false,
                        onToggle = {},
                        onOpen = {},
                        tags = tags,
                    )
                }
            }

            awaitTag(hasText("Buy milk"))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            awaitTag(tags.checkbox)
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox))
        }

    /** The row must not announce itself as a button besides the checkbox it holds. */
    @Test
    fun `a checklist row without an open action is not a button`() =
        runIsolatedComposeTest(width = 400, height = 300) {
            val tags = ChecklistRowTags.forChecklistItem(id = "2", title = "Only a tick")
            setContent {
                MaterialTheme {
                    ChecklistItemRow(
                        text = "Only a tick",
                        checked = false,
                        onToggle = {},
                        tags = tags,
                    )
                }
            }

            awaitTag(hasText("Only a tick")).assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Role))
            awaitTag(tags.checkbox)
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox))
            assertEquals(
                1,
                onAllNodes(hasClickAction()).fetchSemanticsNodes().size,
                "the checkbox is the row's only control",
            )
        }

    /**
     * The two filter links of the project detail header are switches: each one says
     * whether a class of tasks is hidden. A checkbox role without a state is half a
     * control — the screen reader is told what the element is and nothing about what
     * it currently is
     * (ADR `2026-12-16-a-tag-row-is-the-switch-it-draws`).
     */
    @Test
    fun `a project filter switch is a checkbox that carries its state`() =
        runIsolatedComposeTest(width = 600, height = 400) {
            setContent {
                MaterialTheme {
                    ProjectBodySection(
                        ui = projectUi(),
                        hideCompleted = false,
                        hideBlocked = false,
                        availableTasks = persistentListOf(),
                        actions = ProjectDetailActions {},
                        nav = testNavigator(),
                    )
                }
            }

            awaitTag(hasText("Hide completed"))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Off))
            awaitTag(hasText("Hide blocked"))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Off))

            // One logical control per switch: the role and the state live on the same
            // node, and the tree holds no second, competing checkbox.
            val checkboxes =
                onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox))
                    .fetchSemanticsNodes()
            assertEquals(2, checkboxes.size, "the two filters are the only checkboxes on screen")
            assertTrue(
                checkboxes.all { it.config.getOrNull(SemanticsProperties.ToggleableState) != null },
                "every checkbox says whether it is set",
            )
        }

    /** The switch announces the state it was given, not the state of its label. */
    @Test
    fun `a project filter switch reports the state the parent gave it`() =
        runIsolatedComposeTest(width = 600, height = 400) {
            setContent {
                MaterialTheme {
                    ProjectBodySection(
                        ui = projectUi(),
                        hideCompleted = true,
                        hideBlocked = true,
                        availableTasks = persistentListOf(),
                        actions = ProjectDetailActions {},
                        nav = testNavigator(),
                    )
                }
            }

            awaitTag(hasText("Show completed"))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On))
            awaitTag(hasText("Show blocked"))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On))
        }

    /**
     * One press, one toggle, and the state follows the value the parent sends back —
     * the switch owns the state, the parent owns the truth.
     */
    @Test
    fun `a project filter switch follows the value the parent sends back`() =
        runIsolatedComposeTest(width = 600, height = 400) {
            var hideCompleted by mutableStateOf(false)
            var hideBlocked by mutableStateOf(false)
            var completedToggles = 0
            var blockedToggles = 0
            setContent {
                MaterialTheme {
                    ProjectBodySection(
                        ui = projectUi(),
                        hideCompleted = hideCompleted,
                        hideBlocked = hideBlocked,
                        availableTasks = persistentListOf(),
                        actions =
                            ProjectDetailActions { intent ->
                                if (intent == ProjectDetailIntent.Domain.ToggleHideCompleted) {
                                    completedToggles++
                                    hideCompleted = !hideCompleted
                                } else if (intent == ProjectDetailIntent.Domain.ToggleHideBlocked) {
                                    blockedToggles++
                                    hideBlocked = !hideBlocked
                                }
                            },
                        nav = testNavigator(),
                    )
                }
            }

            awaitTag(hasText("Hide completed")).performClick()
            waitForIdle()
            assertEquals(1, completedToggles, "one press, one toggle")
            awaitTag(hasText("Show completed"))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On))
            assertEquals(0, blockedToggles, "the neighbour did not move")

            awaitTag(hasText("Hide blocked")).performClick()
            waitForIdle()
            assertEquals(1, blockedToggles, "one press, one toggle")
            awaitTag(hasText("Show blocked"))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On))
            assertEquals(1, completedToggles, "the neighbour did not move")
        }

    private fun projectUi() =
        ProjectDetailUi(
            project =
                Project(
                    id = ProjectId("project-1"),
                    name = "Roadmap",
                    color = 0xFF2196F3.toInt(),
                    createdAt = Instant.parse("2026-12-01T12:00:00Z"),
                    updatedAt = Instant.parse("2026-12-01T12:00:00Z"),
                    userId = UserId("user-1"),
                ),
            tasks =
                listOf(
                    Task(
                        id = TaskId("task-1"),
                        title = "Write the spec",
                        createdAt = Instant.parse("2026-12-01T12:00:00Z"),
                        updatedAt = Instant.parse("2026-12-01T12:00:00Z"),
                        userId = UserId("user-1"),
                    ),
                ),
            totalCount = 1,
            completedCount = 0,
            childProjects = persistentListOf(),
            inheritedTagGroupIds = persistentSetOf(),
            parent = null,
        )

    private fun testNavigator() =
        ProjectsNavigator(
            backStack = androidx.navigation3.runtime.NavBackStack(ProjectsRoute.List),
            onExitGraph = {},
        )
}
