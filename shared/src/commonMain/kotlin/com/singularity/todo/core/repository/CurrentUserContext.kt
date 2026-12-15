package com.singularity.todo.core.repository

import com.singularity.todo.core.ids.UserId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * The ambient identity that scopes user-owned data.
 *
 * ## Why this is a port
 *
 * The generic repository contract ([GenericUserScopedRepository]) has to know
 * *whose* data a read belongs to and *whose* write is allowed. Naming one
 * feature's implementation there would make `core` depend on `feature`, and
 * that feature's profile semantics would become the semantics of every
 * repository in the app. This interface is the neutral shape of that ambient
 * identity: the Profile feature implements it, and the composition root binds
 * the implementation to this type.
 *
 * The port says what a repository needs — an identity to read by and an
 * identity to check a write against — and nothing about how the identity is
 * composed. A caller that needs the profile behind the identity asks the
 * Profile feature for it.
 *
 * ## The three reads, and why there are three
 *
 * - [scopedUserId] — seeded eagerly, so a one-shot write has an identity at the
 *   moment it runs. It lags a switch by up to one dispatch.
 * - [liveScopedUserId] — derived from the session and the active profile, so it
 *   is true at collection time. Use it for anything reactive: a subscription
 *   that starts right after a profile switch would otherwise see the previous
 *   identity.
 * - [current] — the imperative read of [scopedUserId].
 *
 * @see observeForCurrentUser
 * @see assertCanWrite
 */
interface CurrentUserContext {
    /** The scoped identity, seeded eagerly. Lags a switch by up to one dispatch. */
    val scopedUserId: StateFlow<UserId>

    /** The scoped identity as of collection time — it never lags a switch. */
    val liveScopedUserId: Flow<UserId>

    /** The scoped identity for a one-shot read. */
    val current: UserId
}
