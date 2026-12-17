package com.singularity.todo.core.sync

import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.error.TransportException
import com.singularity.todo.core.error.transportError
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/** The profile metadata carried by the account lifecycle protocol. */
@Serializable
data class ProfileLifecycleProfile(
    val id: String,
    val name: String,
    val emoji: String?,
    val colorIdx: Int,
    val isDefault: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
)

/** One current lifecycle record, including a tombstone. */
@Serializable
data class ProfileLifecycleChange(
    val profileId: String,
    val name: String,
    val emoji: String? = null,
    val colorIdx: Int = 0,
    val isDefault: Boolean = false,
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
    val deletedAt: Long? = null,
    val lifecycleLsn: Long,
    val cached: Boolean = false,
    val alreadyDeleted: Boolean = false,
    val stale: Boolean = false,
)

/** The serialized operation stored in the account-level lifecycle journal. */
@Serializable
data class ProfileLifecycleMutationRecord(val operation: String, val profile: ProfileLifecycleProfile? = null)

/**
 * Transport for account-wide profile lifecycle changes.
 *
 * No method takes an owner id. The transport's authenticated session is the owner, for
 * the same reason [SyncApiClient] has no owner parameter.
 */
interface ProfileLifecycleApi {
    suspend fun upsert(
        operationId: String,
        profile: ProfileLifecycleProfile,
    ): ProfileLifecycleChange

    suspend fun delete(
        operationId: String,
        profileId: String,
    ): ProfileLifecycleChange

    suspend fun changesSince(
        sinceLsn: Long,
        limit: Int = 100,
    ): List<ProfileLifecycleChange>
}

/** [ProfileLifecycleApi] over the project's PostgREST RPC seam. */
class SupabaseProfileLifecycleApi(private val rpc: SyncRpc) : ProfileLifecycleApi {
    override suspend fun upsert(
        operationId: String,
        profile: ProfileLifecycleProfile,
    ): ProfileLifecycleChange {
        val body =
            callRpc("profile_lifecycle_upsert") { function ->
                rpc.call(
                    function,
                    buildJsonObject {
                        put("p_operation_id", JsonPrimitive(operationId))
                        put(
                            "p_profile",
                            buildJsonObject {
                                put("id", JsonPrimitive(profile.id))
                                put("name", JsonPrimitive(profile.name))
                                profile.emoji?.let { put("emoji", JsonPrimitive(it)) }
                                put("colorIdx", JsonPrimitive(profile.colorIdx))
                                put("isDefault", JsonPrimitive(profile.isDefault))
                                put("createdAt", JsonPrimitive(profile.createdAt))
                                put("updatedAt", JsonPrimitive(profile.updatedAt))
                            },
                        )
                    },
                )
            }
        return body.readObject("the profile upsert response").toProfileLifecycleChange()
    }

    override suspend fun delete(
        operationId: String,
        profileId: String,
    ): ProfileLifecycleChange {
        val body =
            callRpc("profile_lifecycle_delete") { function ->
                rpc.call(
                    function,
                    buildJsonObject {
                        put("p_operation_id", JsonPrimitive(operationId))
                        put("p_profile_id", JsonPrimitive(profileId))
                    },
                )
            }
        return body.readObject("the profile delete response").toProfileLifecycleChange()
    }

    override suspend fun changesSince(
        sinceLsn: Long,
        limit: Int,
    ): List<ProfileLifecycleChange> {
        val body =
            callRpc("profile_lifecycle_since") { function ->
                rpc.call(
                    function,
                    buildJsonObject {
                        put("p_since_lsn", JsonPrimitive(sinceLsn))
                        put("p_limit", JsonPrimitive(limit))
                    },
                )
            }
        val array =
            body.readJson("the profile lifecycle feed") as? kotlinx.serialization.json.JsonArray
                ?: throw malformed("the profile lifecycle feed was not a list")
        return array.map {
            it
                .let { element ->
                    element as? JsonObject
                        ?: throw malformed("a profile lifecycle change was not an object")
                }.toProfileLifecycleChange()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun callRpc(
        function: String,
        call: suspend (String) -> String,
    ): String =
        try {
            call(function)
        } catch (e: CancellationException) {
            throw e
        } catch (e: AppError) {
            throw e
        } catch (e: TransportException) {
            throw transportError(
                area = "sync",
                failure = e.failure,
                message = e.message ?: "$function failed",
                cause = e,
                rejectedCode = "sync.rpc_failed",
            )
        } catch (e: Exception) {
            throw AppError.Network(
                "$function failed: ${e.message ?: e::class.simpleName}",
                code = "sync.rpc_failed",
                cause = e,
            )
        }
}

private fun JsonObject.toProfileLifecycleChange(): ProfileLifecycleChange =
    ProfileLifecycleChange(
        profileId = requiredString("profileId", "a profile lifecycle change"),
        name = optionalString("name").orEmpty(),
        emoji = optionalString("emoji"),
        colorIdx = optionalLong("colorIdx")?.toInt() ?: 0,
        isDefault = optionalBoolean("isDefault") ?: false,
        createdAt = optionalLong("createdAt") ?: 0,
        updatedAt = optionalLong("updatedAt") ?: 0,
        deletedAt = optionalLong("deletedAt"),
        lifecycleLsn = requiredLong("lifecycleLsn", "a profile lifecycle change"),
        cached = optionalBoolean("cached") ?: false,
        alreadyDeleted = optionalBoolean("alreadyDeleted") ?: false,
        stale = optionalBoolean("stale") ?: false,
    )
