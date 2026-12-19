package com.singularity.todo.core.backup

import com.singularity.todo.core.files.FileSource
import com.singularity.todo.core.files.FileSystem

/**
 * Port for zip-based backup encode/decode.
 *
 * Zip structure: `MANIFEST.json` + `payload.json` + `attachments/$name` entries.
 * The manifest is JSON and always will be — it is the container's own header.
 * The payload entry keeps its name, and the bytes in it are in the encoding
 * the manifest names: Protobuf in a new archive, JSON in an archive written
 * before the rollout. Attachments are raw binary files.
 *
 * Implementations: JvmBackupCodec (JVM), AndroidBackupCodec (Android).
 */
interface BackupCodec {
    /**
     * Creates a zip archive at `destPath` containing:
     * - `MANIFEST.json` — [manifestBytes]
     * - `payload.json` — [payloadBytes]
     * - `attachments/$name` — one entry per [attachments] pair, copied from the
     *   path it names
     *
     * The attachment's value is a **path**, not bytes: an attachment can be a
     * file of many megabytes, and the archive is written in pieces so that the
     * app never holds one whole. The implementation reads each source in chunks
     * and writes them into the entry.
     */
    suspend fun export(
        manifestBytes: ByteArray,
        payloadBytes: ByteArray,
        attachments: List<Pair<String, String>>,
        destPath: String,
        fs: FileSystem,
    ): Result<Unit>

    /**
     * Reads and parses the zip backup at [sourcePath].
     * Returns the decoded manifest, payload, and all attachment entries.
     */
    suspend fun import(
        sourcePath: String,
        fs: FileSystem,
    ): Result<CodecReadResult>

    /**
     * Reads and parses the zip backup from a [FileSource].
     * Use this when the source is a `content://` URI from the system file picker
     * on Android — [import] cannot handle URIs.
     *
     * Default implementation delegates to [import] for source-path backward compatibility.
     */
    suspend fun importFromSource(source: FileSource): Result<CodecReadResult>

    data class CodecReadResult(
        val manifestBytes: ByteArray,
        val payloadBytes: ByteArray,
        val attachments: Map<String, ByteArray>,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (javaClass != other?.javaClass) return false

            other as CodecReadResult

            if (!manifestBytes.contentEquals(other.manifestBytes)) return false
            if (!payloadBytes.contentEquals(other.payloadBytes)) return false
            if (attachments != other.attachments) return false

            return true
        }

        override fun hashCode(): Int {
            var result = manifestBytes.contentHashCode()
            result = 31 * result + payloadBytes.contentHashCode()
            result = 31 * result + attachments.hashCode()
            return result
        }
    }
}
