package com.singularity.todo.test.fakes

import com.singularity.todo.core.draft.DraftStore
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.repository.CurrentUserContext
import com.singularity.todo.core.serialization.StableJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationStrategy

/**
 * The ambient identity, switchable at will.
 *
 * The production context derives the identity from the session and the active
 * profile; this one has the same shape with the switch under the test's control.
 * A test that has to switch a profile mid-flight needs the switch to be exact:
 * the identity the writers read has to be the one the test set.
 */
internal class SwitchableCurrentUser(initial: UserId) : CurrentUserContext {
    private val id = MutableStateFlow(initial)

    override val scopedUserId: StateFlow<UserId> = id

    override val liveScopedUserId: Flow<UserId> = id

    override val current: UserId get() = id.value

    /** The active identity changes here — and nowhere else. */
    fun switchTo(userId: UserId) {
        id.value = userId
    }
}

/**
 * A draft store that remembers which keys it was asked to write under.
 *
 * The namespace a draft landed in is the whole question these tests ask, and the
 * namespace is in the key: the store that prefixes it adds the identity to the
 * key it is given. A store that remembers the keys says, in one assertion, which
 * profile a draft belongs to.
 */
internal class RecordingDraftStore : DraftStore {
    /** The keys the store was asked to write under. */
    val writtenKeys = mutableListOf<String>()

    /** The keys the store was asked to clear. */
    val clearedKeys = mutableListOf<String>()

    private val values = mutableMapOf<String, String>()

    override suspend fun <T> load(
        key: String,
        deserializer: DeserializationStrategy<T>,
    ): T? = values[key]?.let { json -> StableJson.decodeFromString(deserializer, json) }

    override suspend fun <T> save(
        key: String,
        value: T,
        serializer: SerializationStrategy<T>,
    ) {
        writtenKeys += key
        values[key] = StableJson.encodeToString(serializer, value)
    }

    override suspend fun clear(key: String) {
        clearedKeys += key
        values.remove(key)
    }

    override suspend fun clearPrefix(prefix: String) {
        values.keys.filter { it.startsWith(prefix) }.forEach { values.remove(it) }
    }
}

/**
 * A draft store whose write suspends, so that a switch can happen while a write is
 * in flight.
 *
 * The write enters the store and waits there until the test lets it out. A profile
 * switch in that window is the case the namespace has to survive: the write was
 * asked for under one profile and finishes under another.
 */
internal class SuspendingDraftStore : DraftStore {
    /** The keys the store was asked to write under. */
    val writtenKeys = mutableListOf<String>()

    /** Signalled when the write has entered the store. */
    val entered = CompletableDeferred<Unit>()

    /** Completed to let the write finish. */
    val release = CompletableDeferred<Unit>()

    private val values = mutableMapOf<String, String>()

    override suspend fun <T> load(
        key: String,
        deserializer: DeserializationStrategy<T>,
    ): T? = values[key]?.let { json -> StableJson.decodeFromString(deserializer, json) }

    override suspend fun <T> save(
        key: String,
        value: T,
        serializer: SerializationStrategy<T>,
    ) {
        entered.complete(Unit)
        release.await()
        writtenKeys += key
        values[key] = StableJson.encodeToString(serializer, value)
    }

    override suspend fun clear(key: String) {
        values.remove(key)
    }

    override suspend fun clearPrefix(prefix: String) {
        values.keys.filter { it.startsWith(prefix) }.forEach { values.remove(it) }
    }
}
