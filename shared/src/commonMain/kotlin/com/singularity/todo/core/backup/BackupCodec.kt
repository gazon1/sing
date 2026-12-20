package com.singularity.todo.core.backup

import com.singularity.todo.core.files.FileSource
import com.singularity.todo.core.files.FileSystem

/**
 * Port for zip-based backup encode/decode.
 *
 * Zip structure: `manifest.json` + the payload entry + `attachments/$name`
 * entries. The manifest is JSON and always will be — it is the container's own
 * header. The payload entry is named by the layout of the archive: `payload.pb`
 * in an archive of container v2, `payload.json` in an archive of v1 — and the
 * bytes in it are in the encoding the manifest names. Attachments are raw
 * binary files.
 *
 * The codec does not decide which encoding the payload is in and does not read
 * the manifest to find out: it is told the name of the entry to write, and it
 * hands back every payload entry it found. The routing is the manifest's, and
 * it lives in the backup layer ([BackupPayloadLocator]).
 *
 * Implementations: JvmBackupCodec (JVM), AndroidBackupCodec (Android).
 */
interface BackupCodec {
    /**
     * Creates a zip archive at `destPath` containing:
     * - `manifest.json` — [manifestBytes]
     * - [payloadEntryName] — [payloadBytes]
     * - `attachments/$name` — one entry per [attachments] pair, copied from the
     *   path it names
     *
     * The name of the payload entry is given by the caller and not decided
     * here: the name is part of the layout of the archive, and the layout is
     * what the manifest says. The caller is the one that knows the encoding it
     * wrote, and the name of the entry follows it.
     *
     * The attachment's value is a **path**, not bytes: an attachment can be a
     * file of many megabytes, and the archive is written in pieces so that the
     * app never holds one whole. The implementation reads each source in chunks
     * and writes them into the entry.
     */
    suspend fun export(
        manifestBytes: ByteArray,
        payloadBytes: ByteArray,
        payloadEntryName: String,
        attachments: List<Pair<String, String>>,
        destPath: String,
        fs: FileSystem,
    ): Result<Unit>

    /**
     * Reads and parses the zip backup at [sourcePath].
     * Returns the manifest, every payload entry the archive carries, and all
     * attachment entries.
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

    /**
     * The archive, read.
     *
     * [payloadEntries] holds every payload entry the archive carries, by the
     * name of the entry: `payload.json`, `payload.pb`, or both. The codec does
     * not choose between them — which one is the payload is said by the
     * manifest, and the choice belongs to the backup layer.
     */
    data class CodecReadResult(
        val manifestBytes: ByteArray,
        val payloadEntries: Map<String, ByteArray>,
        val attachments: Map<String, ByteArray>,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (javaClass != other?.javaClass) return false

            other as CodecReadResult

            if (!manifestBytes.contentEquals(other.manifestBytes)) return false
            if (payloadEntries.keys != other.payloadEntries.keys) return false
            if (attachments != other.attachments) return false
            payloadEntries.forEach { (name, bytes) ->
                if (!bytes.contentEquals(other.payloadEntries[name])) return false
            }

            return true
        }

        override fun hashCode(): Int {
            var result = manifestBytes.contentHashCode()
            payloadEntries.keys.sorted().forEach { name ->
                result = 31 * result + name.hashCode()
                result = 31 * result + payloadEntries.getValue(name).contentHashCode()
            }
            result = 31 * result + attachments.hashCode()
            return result
        }
    }
}
