package com.singularity.todo.core.draft

import com.singularity.todo.core.ids.UserId
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationStrategy

/**
 * Port for persisting form drafts across process death.
 *
 * Drafts are stored as JSON-encoded strings in [androidx.datastore.core.DataStore]
 * (Preferences flavor). Drafts are NOT secrets — they use regular DataStore,
 * not [SecureStoragePort].
 *
 * Key format: the key a caller passes is the draft's own name. Scoping it is
 * the store's business, and the store the application resolves - the
 * user-scoped one - prefixes every key with the current identity, so the keys
 * on disk look like "user123:task_create_draft" and a draft is restored by
 * the identity that wrote it and by nobody else. The graph pins which store
 * that is (`DraftStoreGraphTest`).
 *
 * Usage:
 * ```
 * // Save
 * draftStore.save("task_create_draft", myDraft, MyDraft.serializer())
 *
 * // Load
 * val draft: MyDraft? = draftStore.load("task_create_draft", MyDraft.serializer())
 *
 * // Clear
 * draftStore.clear("task_create_draft")
 * ```
 */
interface DraftStore {
    /**
     * Loads a draft by key. Returns null if not found or corrupted.
     */
    suspend fun <T> load(
        key: String,
        deserializer: DeserializationStrategy<T>,
    ): T?

    /**
     * Saves a draft under the given key. Overwrites any existing draft.
     */
    suspend fun <T> save(
        key: String,
        value: T,
        serializer: SerializationStrategy<T>,
    )

    /**
     * Deletes a draft by key. Idempotent — deleting non-existent draft is a no-op.
     */
    suspend fun clear(key: String)

    /**
     * Deletes every draft whose key starts with [prefix].
     *
     * A prefix of `""` deletes every draft the store holds.
     *
     * This exists because a store that can only delete a *named* draft cannot
     * be emptied, and a store that cannot be emptied accumulates: a form that
     * restores its draft hands the next session the previous session's text.
     * The caller that owns the namespace knows the prefix; the store knows
     * only the keys, so the prefix is passed in rather than guessed here.
     */
    suspend fun clearPrefix(prefix: String)

    /**
     * Deletes every draft whose key starts with [prefix] for [userId].
     *
     * The identity is explicit because a profile reset may outlive the moment the
     * active profile changes. A store that is not user-scoped has no identity to
     * bind, so the default delegates to [clearPrefix].
     */
    suspend fun clearPrefixForUser(
        userId: UserId,
        prefix: String,
    ) {
        clearPrefix(prefix)
    }

    /**
     * A handle to this store, bound to the namespace the calling session owns.
     *
     * An editing session owns the drafts it restores: it read them from one
     * namespace, and every write it makes belongs to that same namespace —
     * including a write that is still in flight when the active identity
     * changes. A handle is what carries that ownership: it is bound once, when
     * the session starts, and it does not follow the active identity afterwards.
     *
     * A store that is not user-scoped has no namespace to bind, so the default
     * is the store itself.
     */
    fun bindToSession(): DraftStore = this
}
