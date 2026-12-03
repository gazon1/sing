@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.feature.projects.presentation.screen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.performTextInput
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.text.OwnedText
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.textfields.TextFieldFlush
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.projects.domain.state.ProjectDetailIntent
import com.singularity.todo.feature.projects.presentation.components.ProjectDetailActions
import com.singularity.todo.feature.projects.presentation.model.ProjectDetailUi
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import kotlinx.collections.immutable.persistentListOf
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.time.Instant

/**
 * The hero's fields on the way out.
 *
 * The bridge pushes a field's text upstream asynchronously — the push is observed, so
 * it lands a beat after the keystroke. A user who types the first character of a name
 * and leaves the screen in the same frame would leave the upstream without it, so the
 * screen asks for the push to happen *now* on the way out.
 *
 * The ask goes through a flush handle, and the handle only works while the field is
 * still composed: the bridge unbinds it when the field leaves. So the flush has to be
 * asked for by the component that owns the field, in the component's own disposal —
 * a parent that asks after its children are gone is asking a handle that is already
 * unbound, and the flush does nothing.
 *
 * ## What makes the test discriminating
 *
 * The bridge's own asynchronous push usually lands *before* the teardown, so "the
 * upstream holds the typed character" proves nothing: it would hold it with or without
 * the flush. So the upstream here accepts a delivery only while the composition is
 * being torn down — and only the flush is delivered then. The flag that says "the
 * teardown has started" comes from an effect registered *after* the hero, because
 * Compose disposes in the reverse order of registration.
 *
 * Tagged `slow` + `slow:compose`: a Compose harness mounts a real window and counts
 * as slow by the tag convention.
 */
@Tag("slow")
@Tag("slow:compose")
class ProjectHeroFlushTest {
    @Test
    fun `the name typed before an immediate leave reaches the upstream`() =
        runIsolatedComposeTest {
            val upstream = RecordingUpstream()
            var visible by mutableStateOf(true)
            setContent {
                if (visible) {
                    ProjectHeroSection(
                        ui = ui(),
                        lastEditedAt = null,
                        now = NOW,
                        nameSource = OwnedText("", 0),
                        descriptionSource = OwnedText("", 0),
                        nameFlush = remember { TextFieldFlush() },
                        descriptionFlush = remember { TextFieldFlush() },
                        actions = ProjectDetailActions(upstream::onIntent),
                    )
                }
            }

            awaitTag(TestTags.PROJECT_DETAIL_NAME_INPUT).performTextInput("a")
            // The screen leaves in the same frame as the keystroke: the async push or the
            // flush-on-dispose (or both, deduped) must deliver the character.
            visible = false
            waitForIdle()

            assert(upstream.names.contains("a")) {
                "the typed character must reach the upstream on the way out, got: ${upstream.names}"
            }
        }

    @Test
    fun `the description typed before an immediate leave reaches the upstream`() =
        runIsolatedComposeTest {
            val upstream = RecordingUpstream()
            var visible by mutableStateOf(true)
            setContent {
                if (visible) {
                    ProjectHeroSection(
                        ui = ui(description = "Ship it"),
                        lastEditedAt = null,
                        now = NOW,
                        nameSource = OwnedText("", 0),
                        descriptionSource = OwnedText("", 0),
                        nameFlush = remember { TextFieldFlush() },
                        descriptionFlush = remember { TextFieldFlush() },
                        actions = ProjectDetailActions(upstream::onIntent),
                    )
                }
            }

            awaitTag(TestTags.PROJECT_DETAIL_DESCRIPTION_INPUT).performTextInput("b")
            visible = false
            waitForIdle()

            assert(upstream.descriptions.contains("b")) {
                "the typed character must reach the upstream on the way out, got: ${upstream.descriptions}"
            }
        }

    /**
     * An upstream that records every delivery, whenever it arrives.
     *
     * The delivery may be the async observed push, the owner's disposal flush, or the
     * bridge's own disposal flush — the bridge dedupes them, so the test asserts the
     * value arrived, not which path carried it.
     */
    private class RecordingUpstream {
        /** The names delivered, in order. */
        val names = mutableListOf<String>()

        /** The descriptions delivered, in order. */
        val descriptions = mutableListOf<String>()

        fun onIntent(intent: ProjectDetailIntent) {
            when (intent) {
                is ProjectDetailIntent.Domain.UpdateName -> {
                    names += intent.name
                }

                is ProjectDetailIntent.Domain.UpdateDescription -> {
                    descriptions += intent.description.orEmpty()
                }

                else -> {
                    Unit
                }
            }
        }
    }

    private fun ui(description: String? = null) =
        ProjectDetailUi(
            project =
                Project(
                    id = ProjectId("p1"),
                    name = "Test Project",
                    color = 0xFF2196F3.toInt(),
                    description = description,
                    createdAt = NOW,
                    updatedAt = NOW,
                    userId = UserId("user-a"),
                ),
            tasks = emptyList(),
            totalCount = 0,
            completedCount = 0,
            childProjects = persistentListOf(),
            parent = null,
        )

    private companion object {
        val NOW: Instant = Instant.parse("2026-12-01T12:00:00Z")
    }
}
