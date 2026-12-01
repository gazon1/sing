package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import com.singularity.todo.core.linkpreview.LinkPreviewRepository
import com.singularity.todo.core.linkpreview.LinkPreviewSlot
import com.singularity.todo.core.linkpreview.LinkPreviewState
import com.singularity.todo.core.linkpreview.PreviewUrls
import com.singularity.todo.core.ui.featureSlot.FeatureSlot
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.domain.state.TaskLinkPreviewIntent
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskDetailDraft
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map

/**
 * The link preview under the task's title.
 *
 * ## What it reads
 *
 * The address comes from the **title draft**, not from the saved title: the preview
 * follows the title as the user types it, so pasting a link shows the card without a
 * save round trip. [PreviewUrls.firstIn] is the one rule for which address that is.
 *
 * The preview itself — the observe/refresh lifecycle, the dismissal and the guard
 * against a late answer — is [LinkPreviewSlot]'s, which knows nothing about tasks.
 * What is left here is the task's own half: which address the title names, and where
 * the two intents go.
 *
 * ## Why opening the screen fetches, and recomposing it does not
 *
 * The state is fed by the repository's cache read, which is a flow over a preference —
 * free to collect and free to re-collect. The page is fetched once, from
 * [onIntent]`(Refresh)`, which the screen calls from a `LaunchedEffect` keyed by the
 * address. A recomposition re-reads the cache and asks the network for nothing.
 *
 * ## What a failed fetch looks like
 *
 * [LinkPreviewState.Unavailable] — the card offers nothing and the title keeps its
 * address. There is no error event: the user did not ask for this preview, so a page
 * that would not load is not a failure worth interrupting them over.
 *
 * @param previews the repository, which owns the cache and the guarded fetch.
 * @param scope the scope that owns the collection and the fetch.
 * @param draftFlow the title as the user is typing it.
 */
class TaskLinkPreviewSlot(
    previews: LinkPreviewRepository,
    scope: CoroutineScope,
    private val draftFlow: StateFlow<TaskDetailDraft>,
) : FeatureSlot<LinkPreviewState, TaskLinkPreviewIntent> {
    /**
     * The address the title names right now, read from the draft itself.
     *
     * The draft is the truth about what the title says — the slot's collector sees it a
     * step later — so this is what decides whether a late answer still belongs on screen.
     */
    private val currentUrl: () -> String? = { PreviewUrls.firstIn(draftFlow.value.title.value) }

    private val slot =
        LinkPreviewSlot(
            previews = previews,
            scope = scope,
            // The title as the user is typing it — the text a preview follows.
            urls = draftFlow.map { PreviewUrls.firstIn(it.title.value) },
            currentUrl = currentUrl,
        )

    override val state: StateFlow<LinkPreviewState> = slot.state

    override fun onIntent(intent: TaskLinkPreviewIntent) {
        when (intent) {
            TaskDetailIntent.Domain.RefreshLinkPreview -> {
                // The address is read from the draft here rather than from the slot's
                // own observation: the draft is the truth about what the title says
                // now, and the slot observes it a step behind.
                val url = currentUrl() ?: return
                slot.refresh(url)
            }

            TaskDetailIntent.Domain.HideLinkPreview -> {
                slot.hide()
            }
        }
    }
}
