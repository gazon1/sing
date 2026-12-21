package com.singularity.todo.core.backup

import com.singularity.todo.core.serialization.StableJson
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The encoding of the payload, as the manifest says it.
 *
 * The manifest carries the encoding as a word — `json` or `protobuf` — and
 * the code reads it as an enum. The word is the archive's own, and these
 * tests hold it to it: the archives people already have carry these words,
 * and the reader refuses a word nobody knows rather than reading the bytes
 * as one of the two it does know.
 */
@Tag("fast")
class BackupManifestEncodingTest {
    @Test
    fun `the manifest carries the word the archives carry`() {
        val json = StableJson.encodeToString(BackupManifest.serializer(), manifestOf(BackupPayloadEncoding.JSON))
        val protobuf =
            StableJson.encodeToString(BackupManifest.serializer(), manifestOf(BackupPayloadEncoding.PROTOBUF))

        assertTrue(json.contains("\"payloadEncoding\":\"json\""), json)
        assertTrue(protobuf.contains("\"payloadEncoding\":\"protobuf\""), protobuf)
    }

    @Test
    fun `a manifest that says nothing about the encoding is a legacy manifest`() {
        val withoutEncoding =
            StableJson
                .encodeToString(BackupManifest.serializer(), manifestOf(BackupPayloadEncoding.JSON))
                .replace("\"payloadEncoding\":\"json\",", "")

        val manifest =
            StableJson.decodeFromString(
                BackupManifest.serializer(),
                withoutEncoding,
            )

        assertEquals(BackupPayloadEncoding.JSON, manifest.payloadEncoding)
    }

    @Test
    fun `a manifest that says nothing at all is a legacy manifest`() {
        val empty =
            StableJson
                .encodeToString(BackupManifest.serializer(), manifestOf(BackupPayloadEncoding.JSON))
                .replace("\"payloadEncoding\":\"json\"", "\"payloadEncoding\":\"\"")

        val manifest =
            StableJson.decodeFromString(
                BackupManifest.serializer(),
                empty,
            )

        assertEquals(BackupPayloadEncoding.JSON, manifest.payloadEncoding)
    }

    @Test
    fun `an encoding nobody knows is refused by the word that was read`() {
        val unknown =
            StableJson
                .encodeToString(BackupManifest.serializer(), manifestOf(BackupPayloadEncoding.JSON))
                .replace("\"payloadEncoding\":\"json\"", "\"payloadEncoding\":\"yaml\"")

        val failure =
            assertFailsWith<BackupPayloadError.UnknownPayloadEncoding> {
                StableJson.decodeFromString(
                    BackupManifest.serializer(),
                    unknown,
                )
            }

        assertEquals("yaml", failure.encoding)
    }

    private fun manifestOf(encoding: BackupPayloadEncoding) =
        BackupManifest(
            formatVersion = BackupFormat.FORMAT_VERSION,
            appName = BackupFormat.APP_NAME,
            appVersion = "test",
            createdAtEpochMillis = 1L,
            userIdHash = "hash",
            schemaVersion = BackupFormat.json_schema_version,
            entityCounts = EntityCounts(),
            payloadChecksum = "checksum",
            payloadEncoding = encoding,
            payloadSchemaVersion = BackupFormat.protobuf_schema_version,
        )
}
