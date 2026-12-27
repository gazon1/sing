package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import com.singularity.todo.core.linkpreview.HtmlPreviewUrls
import com.singularity.todo.core.linkpreview.LinkPreviewRepository
import com.singularity.todo.core.linkpreview.LinkPreviewSlot
import com.singularity.todo.core.linkpreview.LinkPreviewState
import com.singularity.todo.core.linkpreview.PreviewUrls
import com.singularity.todo.core.ui.featureSlot.FeatureSlot
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.domain.state.TaskLinkPreviewIntent
import com.singularity.todo.feature.tasks.domain.state.TaskLinkPreviewItem
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskDetailDraft
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

// Each card can cost one page and one image request. This bounds cards and concurrent refreshes.
private const val MAX_TASK_LINK_PREVIEWS = 3

/**
 * Keeps one shared preview slot per selected URL in the task's live draft.
 * Title links come first, then description anchors in document order. Slots for
 * retained keys keep their observations and requests when either field changes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskLinkPreviewSlot(
    private val previews: LinkPreviewRepository,
    private val scope: CoroutineScope,
    private val draftFlow: StateFlow<TaskDetailDraft>,
) : FeatureSlot<ImmutableList<TaskLinkPreviewItem>, TaskLinkPreviewIntent> {
    private data class ActivePreview(val key: String, val url: String, val owner: Job, val slot: LinkPreviewSlot) {
        fun item(state: LinkPreviewState): TaskLinkPreviewItem {
            // Open the selected anchor even when its metadata came from another spelling.
            val display =
                if (state is LinkPreviewState.Ready) state.copy(preview = state.preview.copy(url = url)) else state
            return TaskLinkPreviewItem(key, display)
        }
    }

    private val active = MutableStateFlow(emptyList<ActivePreview>())
    private val shown = MutableStateFlow<ImmutableList<TaskLinkPreviewItem>>(persistentListOf())
    override val state: StateFlow<ImmutableList<TaskLinkPreviewItem>> = shown.asStateFlow()

    /**
     * The job is held, never read: it keeps the selection alive for as long as this slot
     * exists, and the slot's scope ends it. The unread field is deliberate, so the
     * finding is suppressed here rather than baselined.
     */
    @Suppress("UnusedPrivateProperty")
    private val selection =
        scope.launch {
            draftFlow
                .map { it.title.value to it.description.value }
                .distinctUntilChanged()
                .map { (title, description) -> selectPreviewUrls(title, description) }
                .distinctUntilChanged()
                .collect { urls ->
                    val retained = active.value.associateBy { it.key }
                    val keys = urls.mapTo(mutableSetOf(), PreviewUrls::keyOf)
                    retained.values.filter { it.key !in keys }.forEach { it.owner.cancel() }
                    active.value = urls.map { url -> retained[PreviewUrls.keyOf(url)]?.copy(url = url) ?: start(url) }
                }
        }

    /**
     * The job is held, never read: it keeps the observation alive for as long as this
     * slot exists, and the slot's scope ends it. The unread field is deliberate, so the
     * finding is suppressed here rather than baselined.
     */
    @Suppress("UnusedPrivateProperty")
    private val observation =
        scope.launch {
            active
                .flatMapLatest { entries ->
                    if (entries.isEmpty()) {
                        flowOf(persistentListOf())
                    } else {
                        combine(entries.map { it.slot.state }) { states ->
                            entries
                                .mapIndexed { index, entry -> entry.item(states[index]) }
                                .toImmutableList()
                        }
                    }
                }.buffer(0)
                .collect { shown.value = it }
        }

    override fun onIntent(intent: TaskLinkPreviewIntent) {
        when (intent) {
            is TaskDetailIntent.Domain.HideLinkPreview -> {
                active.value
                    .firstOrNull { it.key == intent.key }
                    ?.slot
                    ?.hide()
            }
        }
    }

    private fun start(url: String): ActivePreview {
        val key = PreviewUrls.keyOf(url)
        val job = Job(scope.coroutineContext[Job])
        val slot =
            LinkPreviewSlot(
                previews = previews,
                scope = CoroutineScope(scope.coroutineContext + job),
                urls = flowOf(url),
                currentUrl = {
                    val draft = draftFlow.value
                    url.takeIf {
                        selectPreviewUrls(draft.title.value, draft.description.value)
                            .any { candidate -> PreviewUrls.keyOf(candidate) == key }
                    }
                },
            )
        slot.refresh(url)
        return ActivePreview(key, url, job, slot)
    }
}

private fun selectPreviewUrls(
    title: String,
    description: String,
): List<String> =
    sequence {
        yieldAll(PreviewUrls.allIn(title))
        yieldAll(HtmlPreviewUrls.allExternal(description))
    }.distinctBy(PreviewUrls::keyOf)
        .take(MAX_TASK_LINK_PREVIEWS)
        .toList()
