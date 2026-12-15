@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.feature.accessibility

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.calendar.domain.model.CalendarTaskUi
import com.singularity.todo.feature.calendar.presentation.components.calendar.MiniCalendarPanel
import com.singularity.todo.feature.calendar.presentation.components.calendar.TaskChip
import com.singularity.todo.feature.calendar.presentation.theme.ProvideCalendarPalette
import com.singularity.todo.feature.checklist.components.ChecklistItemRow
import com.singularity.todo.feature.checklist.components.ChecklistRowTags
import com.singularity.todo.feature.profile.presentation.ProfileColorSwatches
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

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
}
