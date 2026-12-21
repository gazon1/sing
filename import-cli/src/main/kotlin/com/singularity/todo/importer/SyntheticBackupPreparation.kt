package com.singularity.todo.importer

import com.singularity.todo.core.backup.BackupDomain
import com.singularity.todo.core.backup.BackupManifest
import com.singularity.todo.core.backup.BackupPayload
import com.singularity.todo.core.backup.BackupPayloadEncoding
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.core.version.appVersion

data class PreparedDataset(
    val dataset: GeneratedDataset,
    val payloadBytes: ByteArray,
    val nativeManifest: BackupManifest,
    val nativeManifestBytes: ByteArray,
) {
    val payloadChecksum: String get() = nativeManifest.payloadChecksum
}

class SyntheticBackupPreparator(
    private val encode: (BackupPayload) -> ByteArray = { payload ->
        StableJson.encodeToString(BackupPayload.serializer(), payload).encodeToByteArray()
    },
) {
    fun prepare(dataset: GeneratedDataset): PreparedDataset {
        val payloadBytes = encode(dataset.payload)
        val nativeManifest =
            BackupDomain.buildManifest(
                appVersion = appVersion().name,
                nowEpochMillis = 0L,
                userId = UserId.anonymous,
                payloadBytes = payloadBytes,
                counts = BackupDomain.countsOf(dataset.payload),
                payloadEncoding = BackupPayloadEncoding.JSON,
            )
        val nativeManifestBytes =
            StableJson.encodeToString(BackupManifest.serializer(), nativeManifest).encodeToByteArray()
        val preparedDataset =
            dataset.copy(
                manifest = dataset.manifest.copy(payloadChecksum = nativeManifest.payloadChecksum),
            )
        return PreparedDataset(
            dataset = preparedDataset,
            payloadBytes = payloadBytes,
            nativeManifest = nativeManifest,
            nativeManifestBytes = nativeManifestBytes,
        )
    }
}
