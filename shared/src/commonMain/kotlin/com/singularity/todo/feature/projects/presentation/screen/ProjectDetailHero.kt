package com.singularity.todo.feature.projects.presentation.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Label
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.text.OwnedText
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.contrastingForeground
import com.singularity.todo.core.ui.focus.keyboardOwnedByTextEntry
import com.singularity.todo.core.ui.preview.PreviewThemed
import com.singularity.todo.core.ui.textfields.FlushFieldsOnDispose
import com.singularity.todo.core.ui.textfields.TextFieldFlush
import com.singularity.todo.core.ui.textfields.rememberBridgedTextFieldState
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.projects.presentation.components.ProjectDetailActions
import com.singularity.todo.feature.projects.presentation.components.ProjectIcon
import com.singularity.todo.feature.projects.presentation.model.ProjectDetailUi
import com.singularity.todo.feature.projects.preview.ProjectPreviewSamples
import com.singularity.todo.feature.tags.domain.model.TagGroupId
import com.singularity.todo.feature.tasks.preview.TaskPreviewSamples
import com.singularity.todo.preview.PreviewFixtures
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import org.jetbrains.compose.resources.pluralStringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.project_sub_projects_count
import singularity_todo.shared.generated.resources.project_tag_groups_count
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * Hero section of [ProjectDetailScreen]: project icon, name editor, description editor,
 * and a "Saved X ago" label.
 *
 * Exposed as public to support preview providers and unit tests without a VM.
 *
 * @param nameSource the name as the field's source — the value and the count of the
 *   times the project was rewritten from outside. The count travels with the value:
 *   it is what tells the field that the new text is a *replacement* rather than the
 *   echo of a keystroke the field itself produced.
 * @param descriptionSource the description, in the same shape.
 * @param nameFlush the handle the hero asks the name field to push through before it is
 *   written — the hero flushes it on the way out.
 * @param descriptionFlush the handle the hero asks the description field to push through
 *   before it is written — the hero flushes it on the way out.
 *
 * The two field states are created here, above the description field's visibility check:
 * a state created inside the `if` would be thrown away the moment the field is
 * re-composed.
 */
@OptIn(ExperimentalTime::class)
@Composable
fun ProjectHeroSection(
    ui: ProjectDetailUi,
    lastEditedAt: Instant?,
    now: Instant,
    nameSource: OwnedText,
    descriptionSource: OwnedText,
    nameFlush: TextFieldFlush,
    descriptionFlush: TextFieldFlush,
    actions: ProjectDetailActions,
    modifier: Modifier = Modifier,
) {
    val nameState =
        rememberBridgedTextFieldState(
            source = nameSource,
            onTextChanged = actions::onUpdateName,
            flush = nameFlush,
        )
    val descriptionState =
        rememberBridgedTextFieldState(
            source = descriptionSource,
            onTextChanged = actions::onUpdateDescription,
            flush = descriptionFlush,
        )

    // The last keystroke has to reach the upstream on the way out.
    FlushFieldsOnDispose(nameFlush, descriptionFlush)

    val projectColor = Color(ui.project.color)

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier =
                    Modifier
                        .size(56.dp)
                        .clip(CircleShape)
                        .background(projectColor)
                        .clickable(
                            role = Role.Button,
                            onClickLabel = "Change project icon and color",
                            onClick = actions::onOpenColorSheet,
                        ),
                contentAlignment = Alignment.Center,
            ) {
                ProjectIcon(
                    icon = ui.project.icon,
                    tint = projectColor.contrastingForeground(),
                    size = 28.dp,
                    contentDescription = ui.project.name,
                )
            }
            Spacer(Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                BasicTextField(
                    state = nameState,
                    textStyle =
                        MaterialTheme.typography.headlineSmall.copy(
                            color = MaterialTheme.colorScheme.onSurface,
                        ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .testTag(TestTags.PROJECT_DETAIL_NAME_INPUT)
                            // A field being typed into owns the keyboard: the
                            // app-wide shortcuts stand down while the caret is in it.
                            .keyboardOwnedByTextEntry(),
                )
                if (descriptionSource.text.isNotEmpty() || ui.project.description != null) {
                    Spacer(Modifier.height(4.dp))
                    ProjectDescriptionField(state = descriptionState)
                }
                lastEditedAt?.let {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = formatSavedRelative(now, it),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/**
 * The description editor of the hero.
 *
 * Its own composable so the hero stays within the length the linter allows, and so the
 * field's tag lives next to the field that carries it.
 */
@Composable
private fun ProjectDescriptionField(state: TextFieldState) {
    BasicTextField(
        state = state,
        textStyle =
            MaterialTheme.typography.bodyMedium.copy(
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        modifier =
            Modifier
                .fillMaxWidth()
                .testTag(TestTags.PROJECT_DETAIL_DESCRIPTION_INPUT)
                // A field being typed into owns the keyboard: the
                // app-wide shortcuts stand down while the caret is in it.
                .keyboardOwnedByTextEntry(),
    )
}

/**
 * Chips row showing project metadata: due date, parent project, and child-project count.
 *
 * Exposed as public to support preview providers and unit tests without a VM.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProjectMetaChipsRow(
    ui: ProjectDetailUi,
    actions: ProjectDetailActions,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ui.project.dueDate?.let { date ->
            FilterChip(
                selected = false,
                onClick = actions::onOpenDueDateSheet,
                label = { Text(date.toString()) },
                leadingIcon = { Icon(Icons.Filled.Folder, contentDescription = null, modifier = Modifier.size(16.dp)) },
            )
        }
        ui.parent?.let { parent ->
            FilterChip(
                selected = false,
                onClick = { actions.onOpenParentSheet(parent.id) },
                label = { Text(parent.name) },
                leadingIcon = { Icon(Icons.Filled.Folder, contentDescription = null, modifier = Modifier.size(16.dp)) },
                trailingIcon = {
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                },
            )
        }
        if (ui.childProjects.isNotEmpty()) {
            FilterChip(
                selected = false,
                onClick = actions::onOpenChildrenSheet,
                label = {
                    Text(
                        pluralStringResource(
                            Res.plurals.project_sub_projects_count,
                            ui.childProjects.size,
                            ui.childProjects.size,
                        ),
                    )
                },
                leadingIcon = { Icon(Icons.Filled.Folder, contentDescription = null, modifier = Modifier.size(16.dp)) },
                // On Android the menu lists the root projects only, so this chip
                // is the way into a nested project.
                modifier = Modifier.testTag(TestTags.PROJECT_DETAIL_CHILDREN_CHIP),
            )
        }
        if (ui.project.inheritedTagGroupIds.isNotEmpty()) {
            FilterChip(
                selected = false,
                onClick = actions::onOpenInheritedTagGroupsSheet,
                label = {
                    Text(
                        pluralStringResource(
                            Res.plurals.project_tag_groups_count,
                            ui.project.inheritedTagGroupIds.size,
                            ui.project.inheritedTagGroupIds.size,
                        ),
                    )
                },
                leadingIcon = {
                    Icon(
                        Icons.AutoMirrored.Filled.Label,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                },
            )
        }
    }
}

// ===== Preview =====

@androidx.compose.ui.tooling.preview.Preview
@Composable
private fun ProjectHeroSectionPreview() =
    PreviewThemed(darkTheme = false) {
        ProjectHeroSection(
            ui = previewProjectDetailUi(),
            lastEditedAt = PreviewFixtures.now,
            now = PreviewFixtures.now,
            nameSource = OwnedText("Website redesign", 0),
            descriptionSource = OwnedText("Ship the new landing page by the end of the sprint.", 0),
            nameFlush = remember { TextFieldFlush() },
            descriptionFlush = remember { TextFieldFlush() },
            actions = ProjectDetailActions.Empty,
        )
    }

@androidx.compose.ui.tooling.preview.Preview
@Composable
private fun ProjectMetaChipsRowPreview() =
    PreviewThemed(darkTheme = false) {
        ProjectMetaChipsRow(
            ui = previewProjectDetailUi(),
            actions = ProjectDetailActions.Empty,
        )
    }

private fun previewProjectDetailUi(): ProjectDetailUi {
    val project =
        ProjectPreviewSamples
            .project(
                id = "p1",
                name = "Website redesign",
                color = 0xFF2196F3.toInt(),
                description = "Ship the new landing page by the end of the sprint.",
            ).copy(
                dueDate = PreviewFixtures.today,
                parentId = ProjectId("p0"),
                inheritedTagGroupIds = setOf(TagGroupId("tg1")),
            )
    return ProjectDetailUi(
        project = project,
        tasks = listOf(TaskPreviewSamples.task(id = "t1", title = "Design the hero section")),
        totalCount = 4,
        completedCount = 1,
        childProjects = persistentListOf(ProjectPreviewSamples.project(id = "p2", name = "Landing copy")),
        parent = ProjectPreviewSamples.project(id = "p0", name = "Marketing"),
        inheritedTagGroupIds = persistentSetOf(TagGroupId("tg1")),
    )
}
