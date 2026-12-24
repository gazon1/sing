package com.singularity.todo.feature.profile

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.sync.Hlc
import com.singularity.todo.core.sync.SyncableEntity
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer
import kotlin.time.Instant

/**
 * A profile as it travels: the document the server keeps and the feed carries.
 *
 * ## Why the profile is a document and not a table row
 *
 * A profile is a namespace of the account, and until this document existed the
 * profile record was the one part of an account that did not travel: it was read
 * from the server's own profile table by a channel that only ever **added**, so
 * a profile deleted on one device was created again by the next pull of the
 * other. A deletion needs somewhere to live, and the place every other deletion
 * lives is the document.
 *
 * ## The shape
 *
 * The profile's own fields, the tombstone ([deletedAt]) and the four fields the
 * server owns — the same four every other model has, because the server owns
 * them the same way for every type:
 *
 * - `id` — the row's key;
 * - `userId` — the owner, which comes from the session and not from the device;
 * - `serverVersion` — the server's own counter;
 * - `hlc` — the clock the server orders by.
 *
 * The tombstone is the document's own `deletedAt` field, not a flag beside it:
 * that is the shape production already uses for every other soft deletion, and
 * the shape the server's apply rules accept.
 *
 * ## Where it lives
 *
 * A profile document belongs to the **account**, not to one of the account's
 * profiles, so it is stored in the account scope (the scope whose profile id is
 * empty) and the server hands it to every profile's feed. See ADR
 * `2026-12-16-the-profile-deletion-travels-as-a-document-at-account-scope`.
 *
 * @param id the profile's stable id. Never changes after creation.
 * @param name the user-facing name.
 * @param emoji the profile's emoji.
 * @param colorIdx the index into the preset colour palette, or -1 for the default.
 * @param isDefault whether this is the account's default profile. The default
 *   profile does not travel — it is a per-device sentinel with a fixed id — so
 *   this is `false` for every profile that does.
 * @param createdAt when the profile was created.
 * @param updatedAt when the profile was last renamed or recoloured.
 * @param userId the account that owns the profile. The server owns this field.
 * @param deletedAt when the profile was deleted, or null while it lives.
 * @param serverVersion the server's version of the row. The server owns it.
 * @param hlc the clock the server orders this document by. The server owns it.
 */
@Serializable
data class ProfileDocument(
    val id: ProfileId,
    val name: String,
    val emoji: String,
    val colorIdx: Int,
    val isDefault: Boolean,
    val createdAt: Instant,
    val updatedAt: Instant,
    val userId: UserId,
    val deletedAt: Instant? = null,
    // ─── Sync fields ───────────────────────────────────────────────────────────
    val serverVersion: Long = 0,
    val hlc: Hlc? = null,
) : SyncableEntity {
    // SyncableEntity implementation
    override val syncId: String get() = id.value
    override val docType: DocType get() = DocType.Profile
    override val syncServerVersion: Long get() = serverVersion
    override val syncHlc: Hlc? get() = hlc

    override fun toJson(): JsonObject {
        @Suppress("UNCHECKED_CAST")
        val ser = serializer<ProfileDocument>()
        return StableJson.encodeToJsonElement(ser, this) as JsonObject
    }

    /** Whether this document is the tombstone of a deleted profile. */
    val isDeleted: Boolean get() = deletedAt != null

    companion object {
        /**
         * The document of [profile], owned by [owner].
         *
         * The document is the profile's own fields plus the four the server owns;
         * nothing else is added, because a field the document does not carry is a
         * field the server never hears of.
         */
        fun of(
            profile: Profile,
            owner: UserId,
        ): ProfileDocument =
            ProfileDocument(
                id = profile.id,
                name = profile.name,
                emoji = profile.emoji,
                colorIdx = profile.colorIdx,
                isDefault = profile.isDefault,
                createdAt = profile.createdAt,
                updatedAt = profile.updatedAt,
                userId = owner,
            )

        /**
         * The tombstone of [profile]: the same document, marked deleted at [deletedAt].
         *
         * The tombstone carries the profile's fields as they were, because the
         * server merges per field: a row that is deleted still has a name, and a
         * device that receives the tombstone writes the row it holds back — the
         * profile is gone, and what it was called is part of the record.
         */
        fun tombstoneOf(
            profile: Profile,
            owner: UserId,
            deletedAt: Instant,
        ): ProfileDocument =
            ProfileDocument(
                id = profile.id,
                name = profile.name,
                emoji = profile.emoji,
                colorIdx = profile.colorIdx,
                isDefault = profile.isDefault,
                createdAt = profile.createdAt,
                updatedAt = profile.updatedAt,
                userId = owner,
                deletedAt = deletedAt,
            )
    }
}
