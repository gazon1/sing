package com.singularity.todo.importer

import com.singularity.todo.core.backup.BackupDomain
import com.singularity.todo.core.backup.BackupManifest
import com.singularity.todo.core.backup.BackupPayload
import com.singularity.todo.core.serialization.StableJson
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class SyntheticBackupPreparationTest {
    @Test
    fun `encode is called exactly once`() {
        var calls = 0
        val preparator =
            SyntheticBackupPreparator { payload ->
                calls++
                StableJson.encodeToString(BackupPayload.serializer(), payload).encodeToByteArray()
            }
        val params = SyntheticBackupGenerator.defaultParams(GenerateProfile.TASKS_1K, seed = 42L)
        val dataset = SyntheticBackupGenerator.generate(params)
        preparator.prepare(dataset)
        assertEquals(1, calls)
    }

    @Test
    fun `checksum matches payload bytes`() {
        val params = SyntheticBackupGenerator.defaultParams(GenerateProfile.TASKS_1K, seed = 42L)
        val prepared = SyntheticBackupPreparator().prepare(SyntheticBackupGenerator.generate(params))
        assertEquals(BackupDomain.sha256Hex(prepared.payloadBytes), prepared.payloadChecksum)
        assertEquals(prepared.payloadChecksum, prepared.nativeManifest.payloadChecksum)
    }

    @Test
    fun `manifest bytes round trip`() {
        val params = SyntheticBackupGenerator.defaultParams(GenerateProfile.TASKS_1K, seed = 42L)
        val prepared = SyntheticBackupPreparator().prepare(SyntheticBackupGenerator.generate(params))
        val decoded =
            StableJson.decodeFromString(
                BackupManifest.serializer(),
                prepared.nativeManifestBytes.decodeToString(),
            )
        assertEquals(prepared.nativeManifest, decoded)
    }

    @Test
    fun `deterministic preparation`() {
        val params = SyntheticBackupGenerator.defaultParams(GenerateProfile.TASKS_1K, seed = 42L)
        val a = SyntheticBackupPreparator().prepare(SyntheticBackupGenerator.generate(params))
        val b = SyntheticBackupPreparator().prepare(SyntheticBackupGenerator.generate(params))
        assertEquals(a.payloadBytes.toList(), b.payloadBytes.toList())
        assertEquals(a.payloadChecksum, b.payloadChecksum)
    }
}
