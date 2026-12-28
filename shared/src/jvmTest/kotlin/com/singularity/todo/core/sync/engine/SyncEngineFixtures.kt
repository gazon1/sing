package com.singularity.todo.core.sync.engine

import com.singularity.todo.core.database.ProfileEntity
import io.github.gazon1.syncengine.contract.HlcTimestamp
import io.github.gazon1.syncengine.contract.PatchOperation
import io.github.gazon1.syncengine.contract.SyncOutboxRecord
import io.github.gazon1.syncengine.contract.SyncPatch
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncShadowRecord
import io.github.gazon1.syncengine.contract.SyncValue

/** The account the tests work on. */
internal const val OWNER: String = "owner-1"

/** Another account, whose rows must never be touched by a cycle of [OWNER]. */
internal const val OTHER_OWNER: String = "owner-2"

/** The profile of [OWNER] the tests work in. */
internal const val PROFILE: String = "profile-1"

/** A second profile of [OWNER]. */
internal const val OTHER_PROFILE: String = "profile-2"

/** The scope of [PROFILE] under [OWNER]. */
internal fun engineScope(
    ownerId: String = OWNER,
    profileId: String = PROFILE,
): SyncScope = SyncScope(ownerId = ownerId, profileId = profileId)

/** The account scope of [ownerId]: no profile. */
internal fun accountScope(ownerId: String = OWNER): SyncScope = SyncScope(ownerId = ownerId, profileId = "")

/** An outbound patch of the contract's own shape. */
internal fun enginePatch(
    patchId: String,
    documentType: String = "task",
    documentId: String = "doc-1",
    baseVersion: Long? = null,
): SyncPatch =
    SyncPatch(
        patchId = patchId,
        documentType = documentType,
        documentId = documentId,
        baseVersion = baseVersion,
        operations = listOf(PatchOperation.Set("title", SyncValue.Text("hello"))),
        timestamp = HlcTimestamp(physicalTimeMillis = 1_700_000_000_000, logicalCounter = 1, nodeId = "node-1"),
    )

/** The outbox record of a patch. */
internal fun engineOutbox(
    scope: SyncScope,
    patch: SyncPatch,
    createdAt: Long = 1L,
    attempt: Int = 0,
): SyncOutboxRecord =
    SyncOutboxRecord(
        scope = scope,
        patch = patch,
        createdAtEpochMillis = createdAt,
        attempt = attempt,
    )

/** The shadow record of a document. */
internal fun engineShadow(
    scope: SyncScope,
    documentType: String = "task",
    documentId: String = "doc-1",
    confirmedVersion: Long? = null,
    confirmedFields: Map<String, SyncValue> = mapOf("title" to SyncValue.Text("hello")),
    inFlightPatchId: String? = null,
    inFlightFields: Map<String, SyncValue>? = null,
): SyncShadowRecord =
    SyncShadowRecord(
        scope = scope,
        documentType = documentType,
        documentId = documentId,
        confirmedVersion = confirmedVersion,
        confirmedFields = confirmedFields,
        inFlightPatchId = inFlightPatchId,
        inFlightFields = inFlightFields,
    )

/** A profile row, so that the profile scope has an incarnation. */
internal fun profileRow(
    id: String,
    userId: String = OWNER,
): ProfileEntity =
    ProfileEntity(
        id = id,
        name = id,
        emoji = "",
        colorIdx = 0,
        isDefault = false,
        createdAt = 1L,
        updatedAt = 1L,
        userId = userId,
    )
