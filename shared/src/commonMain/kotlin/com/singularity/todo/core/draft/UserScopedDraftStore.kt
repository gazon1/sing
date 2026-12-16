package com.singularity.todo.core.draft

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.repository.CurrentUserContext
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationStrategy

/**
 * A [DraftStore] wrapper that prepends `"${userId}:"` to every key internally,
 * so callers work with bare keys while user isolation is handled automatically.
 *
 * This replaces the ad-hoc `"${currentUser.scopedUserId.value.value}:$DRAFT_KEY"`
 * string拼接 pattern that previously lived in [com.singularity.todo.feature.tasks.presentation.viewmodel.TaskCreateViewModel].
 *
 * Usage:
 * ```
 * // Save — caller passes bare key, wrapper prepends the user prefix
 * userScopedDraftStore.save("task_create_draft", myDraft, MyDraft.serializer())
 *
 * // Load — returns null if not found or corrupted
 * val draft: MyDraft? = userScopedDraftStore.load("task_create_draft", MyDraft.serializer())
 *
 * // Clear
 * userScopedDraftStore.clear("task_create_draft")
 * ```
 *
 * @param currentUser Source of the ambient user ID used as the key prefix.
 * @param delegate The underlying [DraftStore] that performs the actual JSON persistence.
 * @param boundUserId The identity this handle is bound to, or null when the handle follows
 *   the active identity. See [bindToSession].
 */
class UserScopedDraftStore(
    private val currentUser: CurrentUserContext,
    private val delegate: DraftStore,
    private val boundUserId: UserId? = null,
) : DraftStore {
    private val userIdPrefix: String
        get() = "${(boundUserId ?: currentUser.scopedUserId.value).value}:"

    /**
     * A handle bound to the identity that is active right now.
     *
     * The identity is read once, here, and the handle keeps it for as long as it
     * lives. An editor that restored a draft from one profile's namespace and then
     * autosaved into another one's would move a draft across profiles; the handle
     * is what keeps the session in the namespace it started in (#3615).
     *
     * A handle that is already bound stays bound: the session that asked for it
     * asked for *that* namespace, not the one that happens to be active now.
     */
    override fun bindToSession(): DraftStore =
        UserScopedDraftStore(
            currentUser = currentUser,
            delegate = delegate,
            boundUserId = boundUserId ?: currentUser.scopedUserId.value,
        )

    override suspend fun <T> load(
        key: String,
        deserializer: DeserializationStrategy<T>,
    ): T? = delegate.load(userIdPrefix + key, deserializer)

    override suspend fun <T> save(
        key: String,
        value: T,
        serializer: SerializationStrategy<T>,
    ) {
        delegate.save(userIdPrefix + key, value, serializer)
    }

    override suspend fun clear(key: String) {
        delegate.clear(userIdPrefix + key)
    }

    /**
     * Clears the drafts of the *current* user only.
     *
     * The prefix is the user's, so a caller that empties the namespace
     * empties its own — another user's drafts are not touched, which is the
     * same isolation the per-key methods have.
     */
    override suspend fun clearPrefix(prefix: String) {
        delegate.clearPrefix(userIdPrefix + prefix)
    }

    override suspend fun clearPrefixForUser(
        userId: UserId,
        prefix: String,
    ) {
        delegate.clearPrefix("${userId.value}:$prefix")
    }
}
