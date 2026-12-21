package com.singularity.todo.core.backup

import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.test.fakes.MapFileSystem
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The phone's decoder refuses an archive that says the same thing twice.
 *
 * ## What is at stake
 *
 * There are two decoders — the desktop's and the phone's — and they are two
 * copies of the same code. The rule that a name may appear only once in an
 * archive is therefore two rules, and the phone's one is the half that runs
 * where the archives come from: an archive with two entries under one name
 * says which file it is twice, and a decoder that kept the last of them would
 * be deciding the contents of the archive by the order the entries are in.
 *
 * This class is the witness that the phone's decoder refuses such an archive,
 * and that it refuses it as its own case: a container that says the same
 * thing twice, not a payload that is damaged.
 *
 * ## Why a JUnit4 class
 *
 * `androidHostTest` runs Robolectric, which is a JUnit4 runner, discovered
 * through the Vintage engine. JUnit4 has no `@Tag`, so this class carries no
 * `fast`/`slow` tag — the same arrangement as the other classes in this source
 * set. Nothing here touches the Android framework either: the decoder is
 * `java.util.zip` and the project's own ports, so no Robolectric runner is
 * needed.
 *
 * ## Why the test methods return nothing
 *
 * JUnit4 requires a void test method. A method written as `fun x() = runTest { }`
 * returns a `TestResult`, and such a class is **not discovered**: it compiles,
 * the task is green, and the class never runs. `runTest` blocks until the body
 * is over, so calling it from a method that returns nothing is both correct
 * and the only shape Vintage accepts.
 */
class AndroidBackupCodecDuplicateEntryTest {
    /**
     * An archive that carries the payload entry twice is refused.
     */
    @Test
    fun anArchiveWithThePayloadEntryTwiceIsRefused() {
        runTest {
            val fs = MapFileSystem()
            val codec = AndroidBackupCodec()
            fs.writeBytes(
                "/tmp/repeated-payload.zip",
                zipWithRepeatedEntry(
                    BackupFormat.ENTRY_PROTOBUF_PAYLOAD,
                    listOf(byteArrayOf(1, 2, 3), byteArrayOf(4, 5, 6)),
                ),
            )

            val failure =
                runCatchingCancellable { codec.import("/tmp/repeated-payload.zip", fs).getOrThrow() }
                    .exceptionOrNull()

            assertTrue(
                "the decoder kept an archive that carries one name twice: $failure",
                failure is BackupPayloadError.DuplicateZipEntry,
            )
            val duplicate =
                failure as? BackupPayloadError.DuplicateZipEntry
                    ?: error("the decoder kept an archive that carries one name twice: $failure")
            assertEquals(BackupFormat.ENTRY_PROTOBUF_PAYLOAD, duplicate.name)
        }
    }

    /**
     * An archive that carries the manifest twice is refused.
     */
    @Test
    fun anArchiveWithTheManifestTwiceIsRefused() {
        runTest {
            val fs = MapFileSystem()
            val codec = AndroidBackupCodec()
            fs.writeBytes(
                "/tmp/repeated-manifest.zip",
                zipWithRepeatedEntry(
                    BackupFormat.ENTRY_MANIFEST,
                    listOf("{\"v\":1}".toByteArray(), "{\"v\":2}".toByteArray()),
                ),
            )

            val failure =
                runCatchingCancellable { codec.import("/tmp/repeated-manifest.zip", fs).getOrThrow() }
                    .exceptionOrNull()

            assertTrue(
                "the decoder kept an archive that carries one name twice: $failure",
                failure is BackupPayloadError.DuplicateZipEntry,
            )
        }
    }

    /**
     * An archive that carries the same attachment twice is refused.
     */
    @Test
    fun anArchiveWithTheSameAttachmentTwiceIsRefused() {
        runTest {
            val fs = MapFileSystem()
            val codec = AndroidBackupCodec()
            fs.writeBytes(
                "/tmp/repeated-attachment.zip",
                zipWithRepeatedEntry(
                    BackupFormat.DIR_ATTACHMENTS + "note.md",
                    listOf("first".toByteArray(), "second".toByteArray()),
                ),
            )

            val failure =
                runCatchingCancellable { codec.import("/tmp/repeated-attachment.zip", fs).getOrThrow() }
                    .exceptionOrNull()

            assertTrue(
                "the decoder kept an archive that carries one name twice: $failure",
                failure is BackupPayloadError.DuplicateZipEntry,
            )
        }
    }

    /**
     * An archive that carries the same unknown entry twice is refused.
     *
     * The rule is about the archive and not about the entries this build
     * reads: a name that appears twice says the same thing twice, whether the
     * entry behind it is one this build knows or not.
     */
    @Test
    fun anArchiveWithTheSameUnknownEntryTwiceIsRefused() {
        runTest {
            val fs = MapFileSystem()
            val codec = AndroidBackupCodec()
            fs.writeBytes(
                "/tmp/repeated-unknown.zip",
                zipWithRepeatedEntry(
                    "readme.txt",
                    listOf("first".toByteArray(), "second".toByteArray()),
                ),
            )

            val failure =
                runCatchingCancellable { codec.import("/tmp/repeated-unknown.zip", fs).getOrThrow() }
                    .exceptionOrNull()

            assertTrue(
                "the decoder kept an archive that carries one name twice: $failure",
                failure is BackupPayloadError.DuplicateZipEntry,
            )
        }
    }

    /**
     * An archive that carries every entry once is read as usual.
     *
     * The refusal is about a name that appears twice, and not about the
     * archive: the archive this app writes carries its manifest, its payload
     * and its attachments, and it is read as it always was.
     */
    @Test
    fun anArchiveThatCarriesEveryEntryOnceIsRead() {
        runTest {
            val fs = MapFileSystem()
            val codec = AndroidBackupCodec()
            val manifest = "{\"v\":1}".toByteArray()
            val payload = "{\"tasks\":[]}".toByteArray()
            fs.writeBytes(
                "/tmp/plain.zip",
                zipOf(
                    BackupFormat.ENTRY_MANIFEST to manifest,
                    BackupFormat.ENTRY_JSON_PAYLOAD to payload,
                ),
            )

            val read = codec.import("/tmp/plain.zip", fs).getOrThrow()

            assertTrue(manifest.contentEquals(read.manifestBytes))
            assertTrue(payload.contentEquals(read.payloadEntries.getValue(BackupFormat.ENTRY_JSON_PAYLOAD)))
        }
    }

    /** A zip holding the entries it is given. */
    private fun zipOf(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    /**
     * A zip that carries [name] once for every piece of [contents].
     *
     * `ZipOutputStream` refuses a name that is already in the archive, so the
     * archive under test is written with a filler name of the same length and
     * the filler is rewritten to [name] afterwards: a zip holds the name of an
     * entry twice — in its local header and in its central directory — and
     * both are the same length, so the rewrite leaves the archive well formed.
     * What a reader then sees is two entries under one name.
     */
    private fun zipWithRepeatedEntry(
        name: String,
        contents: List<ByteArray>,
    ): ByteArray {
        val filler = fillerNameOf(name)
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            contents.forEachIndexed { index, content ->
                zos.putNextEntry(ZipEntry(if (index == 0) name else filler))
                zos.write(content)
                zos.closeEntry()
            }
        }
        return out.toByteArray().replaceEvery(filler.encodeToByteArray(), name.encodeToByteArray())
    }

    /** A name of the same length as [name] and not equal to it. */
    private fun fillerNameOf(name: String): String {
        val last = name.last()
        val replacement = if (last == 'z') 'y' else 'z'
        return name.dropLast(1) + replacement
    }

    /** Every occurrence of [from] replaced by [to], in a copy of this. */
    private fun ByteArray.replaceEvery(
        from: ByteArray,
        to: ByteArray,
    ): ByteArray {
        require(from.size == to.size) { "the replacement must be as long as what it replaces" }
        val out = copyOf()
        var index = 0
        while (index + from.size <= out.size) {
            val matches = from.indices.all { offset -> out[index + offset] == from[offset] }
            if (matches) {
                to.copyInto(out, index)
                index += from.size
            } else {
                index++
            }
        }
        return out
    }
}
