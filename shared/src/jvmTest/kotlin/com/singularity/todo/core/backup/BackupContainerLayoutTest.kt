package com.singularity.todo.core.backup

import com.singularity.todo.core.attachments.AttachmentEntity
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The layout of the archive, and what is read out of it.
 *
 * ## What is at stake
 *
 * The payload of an archive lives in an entry, and the name of that entry is
 * part of the container's layout: a new archive carries its Protobuf payload
 * in `payload.pb`, and the archives written before that carry their payload in
 * `payload.json` — the JSON of the first ones, and the Protobuf of the ones
 * the rollout wrote.
 *
 * The layout is versioned, and the version is in the manifest: an archive of
 * v2 says so, and its payload is in `payload.pb`; an archive of v1 says so,
 * and its payload is in `payload.json`. The bytes are never sniffed and the
 * entry is never guessed: the manifest says which encoding the bytes are in,
 * the version says which entry carries them, and an archive that does not
 * hold together is refused before a single row of it is written.
 *
 * ## What these tests hold
 *
 * - a new export writes `payload.pb` and does not write `payload.json`;
 * - the manifest of a new export says the container version 2;
 * - the checksum in the manifest is the checksum of the bytes in `payload.pb`;
 * - the archives of v1 — JSON and the Protobuf of the rollout — are restored;
 * - the archives that do not hold together are refused, and the account is
 *   left exactly as it was found.
 */
@Tag("fast")
class BackupContainerLayoutTest : BackupProtobufArchiveFixture() {
    /**
     * A new export writes its payload into `payload.pb`.
     */
    @Test
    fun `a new export writes the payload into payload pb`() =
        runTest {
            sourceDb.taskDao().upsert(task("task-1"))

            val path = File(tempDir, "layout.zip").absolutePath
            val exported =
                exporter().export(
                    exportOptions {
                        userId = owner
                        destPath = path
                        includeAttachments = false
                    },
                )
            assertTrue(exported.isSuccess, "the export failed: ${exported.exceptionOrNull()}")

            assertTrue(
                BackupFormat.ENTRY_PROTOBUF_PAYLOAD in entriesOf(path),
                "the archive has no ${BackupFormat.ENTRY_PROTOBUF_PAYLOAD}: ${entriesOf(path)}",
            )
        }

    /**
     * A new export does not write the legacy entry.
     *
     * The two names are the two layouts, and an archive carries one of them:
     * an archive that carries both is the ambiguous archive the reader
     * refuses.
     */
    @Test
    fun `a new export does not write the legacy payload entry`() =
        runTest {
            sourceDb.taskDao().upsert(task("task-1"))

            val path = File(tempDir, "layout.zip").absolutePath
            exporter().export(
                exportOptions {
                    userId = owner
                    destPath = path
                    includeAttachments = false
                },
            )

            assertTrue(
                BackupFormat.ENTRY_JSON_PAYLOAD !in entriesOf(path),
                "the archive still carries ${BackupFormat.ENTRY_JSON_PAYLOAD}: ${entriesOf(path)}",
            )
        }

    /**
     * The manifest of a new export names the container version 2.
     */
    @Test
    fun `the manifest of a new export names the container version two`() =
        runTest {
            sourceDb.taskDao().upsert(task("task-1"))

            val path = File(tempDir, "layout.zip").absolutePath
            exporter().export(
                exportOptions {
                    userId = owner
                    destPath = path
                    includeAttachments = false
                },
            )

            val manifest = manifestOf(path)
            assertEquals(BackupFormat.FORMAT_VERSION, manifest.formatVersion)
            assertEquals(BackupFormat.LEGACY_FORMAT_VERSION + 1, manifest.formatVersion)
            assertEquals(BackupPayloadEncoding.PROTOBUF.wireName, manifest.payloadEncoding)
            assertEquals(BackupFormat.protobuf_schema_version, manifest.payloadSchemaVersion)
        }

    /**
     * The checksum in the manifest is the checksum of the bytes of `payload.pb`.
     *
     * The checksum covers the payload and nothing else, so it is the checksum
     * of the entry the payload is in — and the entry it is in is the one of the
     * layout the archive is in.
     */
    @Test
    fun `the checksum of the manifest is the checksum of the bytes in payload pb`() =
        runTest {
            sourceDb.taskDao().upsert(task("task-1"))

            val path = File(tempDir, "layout.zip").absolutePath
            exporter().export(
                exportOptions {
                    userId = owner
                    destPath = path
                    includeAttachments = false
                },
            )

            val manifest = manifestOf(path)
            val payload =
                JvmBackupCodec()
                    .import(path, fs)
                    .getOrThrow()
                    .payloadEntries
                    .getValue(BackupFormat.ENTRY_PROTOBUF_PAYLOAD)
            assertEquals(BackupDomain.sha256Hex(payload), manifest.payloadChecksum)
        }

    /**
     * The attachments of an archive keep their paths.
     *
     * The name of the payload entry moved; the name of the attachment entries
     * did not, and the attachments are the files of the account.
     */
    @Test
    fun `the attachments of a new export keep their paths`() =
        runTest {
            sourceDb.taskDao().upsert(task("task-1"))
            val content = "the bytes of the attachment".toByteArray()
            val source = File(tempDir, "source.dat")
            source.parentFile.mkdirs()
            source.writeBytes(content)
            sourceDb.attachmentDao().upsert(
                AttachmentEntity(
                    id = "att-1",
                    taskId = "task-1",
                    userId = owner.value,
                    type = "File",
                    title = "source.dat",
                    localPath = source.absolutePath,
                    fileSizeBytes = content.size.toLong(),
                    mimeType = "text/plain",
                    checksum = BackupDomain.sha256Hex(content),
                    createdAt = 1L,
                    updatedAt = 1L,
                ),
            )

            val path = File(tempDir, "layout.zip").absolutePath
            val exported =
                exporter().export(
                    exportOptions {
                        userId = owner
                        destPath = path
                        includeAttachments = true
                    },
                )
            assertTrue(exported.isSuccess, "the export failed: ${exported.exceptionOrNull()}")

            val entries = entriesOf(path)
            assertTrue(
                "${BackupFormat.DIR_ATTACHMENTS}att-1.dat" in entries,
                "the archive has no attachment entry: $entries",
            )
        }

    /**
     * A legacy JSON archive is restored.
     *
     * The archives written before the Protobuf payload existed are JSON, in
     * `payload.json`, in a container of v1 — and they are what most of the
     * archives in the wild are.
     */
    @Test
    fun `a legacy JSON archive is restored`() =
        runTest {
            val path = writeLegacyArchive("legacy.zip", jsonBytesOf(payloadWithATask()))

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")
            assertEquals(
                listOf("task-1"),
                targetDb.taskDao().listAllForUser(owner.value).map { it.id },
                "the task of the legacy archive did not come back",
            )
        }

    /**
     * A Protobuf archive of the rollout is restored.
     *
     * The rollout wrote its Protobuf payload into `payload.json` — the entry
     * the layout of v1 had — and the manifest said `protobuf`. Those archives
     * are in the wild too, and they are read as what they are: Protobuf, in
     * the entry of v1.
     */
    @Test
    fun `a Protobuf archive of the rollout is restored`() =
        runTest {
            val path =
                writeArchive(
                    name = "rollout.zip",
                    payloadBytes = BackupPayloadProtobuf.encode(payloadWithATask()),
                    encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                    payloadSchemaVersion = BackupFormat.protobuf_schema_version,
                    shape = ManifestShape(formatVersion = BackupFormat.LEGACY_FORMAT_VERSION),
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")
            assertEquals(
                listOf("task-1"),
                targetDb.taskDao().listAllForUser(owner.value).map { it.id },
                "the task of the archive of the rollout did not come back",
            )
        }

    /**
     * A new Protobuf archive is restored.
     */
    @Test
    fun `a new Protobuf archive is restored`() =
        runTest {
            sourceDb.taskDao().upsert(task("task-1"))

            val path = File(tempDir, "new.zip").absolutePath
            exporter().export(
                exportOptions {
                    userId = owner
                    destPath = path
                    includeAttachments = false
                },
            )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")
            assertEquals(
                listOf("task-1"),
                targetDb.taskDao().listAllForUser(owner.value).map { it.id },
                "the task did not come back",
            )
        }

    /**
     * A restored legacy archive is exported again as a Protobuf archive of v2.
     *
     * The old archive is read, and the account it brought back is written out
     * again — in the layout of the current build. The layout follows the
     * encoding, so the archive that comes out is a Protobuf one, and its
     * container version is 2.
     */
    @Test
    fun `a restored legacy archive is exported again as a Protobuf archive of v2`() =
        runTest {
            val legacy = writeLegacyArchive("legacy.zip", jsonBytesOf(payloadWithATask()))

            val restored = importer().import(ImportOptions(sourcePath = legacy, targetUserId = owner))
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")

            val again = File(tempDir, "again.zip").absolutePath
            val exported =
                exporter(targetDb).export(
                    exportOptions {
                        userId = owner
                        destPath = again
                        includeAttachments = false
                    },
                )
            assertTrue(exported.isSuccess, "the export failed: ${exported.exceptionOrNull()}")

            val manifest = manifestOf(again)
            assertEquals(BackupFormat.FORMAT_VERSION, manifest.formatVersion)
            assertEquals(BackupPayloadEncoding.PROTOBUF.wireName, manifest.payloadEncoding)
            val entries = entriesOf(again)
            assertTrue(
                BackupFormat.ENTRY_PROTOBUF_PAYLOAD in entries,
                "the archive has no ${BackupFormat.ENTRY_PROTOBUF_PAYLOAD}: $entries",
            )
            assertTrue(
                BackupFormat.ENTRY_JSON_PAYLOAD !in entries,
                "the archive still carries ${BackupFormat.ENTRY_JSON_PAYLOAD}: $entries",
            )
            assertEquals(
                listOf("task-1"),
                targetDb.taskDao().listAllForUser(owner.value).map { it.id },
                "the task of the legacy archive did not come back",
            )
        }

    /**
     * A container of v2 whose payload is in `payload.json` is refused.
     *
     * The layout of v2 has one payload entry, and it is `payload.pb`. An
     * archive that says it is of v2 and carries its payload elsewhere does
     * not hold together, and it is refused — there is no fallback to the name
     * of the entry of the other layout.
     */
    @Test
    fun `a container of version two whose payload is in payload json is refused`() =
        runTest {
            val path =
                writeArchive(
                    name = "wrong-entry.zip",
                    payloadBytes = BackupPayloadProtobuf.encode(payloadWithATask()),
                    encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                    payloadSchemaVersion = BackupFormat.protobuf_schema_version,
                    entryName = BackupFormat.ENTRY_JSON_PAYLOAD,
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: it does not carry the entry of its layout")
            val failure = assertIs<BackupPayloadError.MissingPayloadEntry>(restored.exceptionOrNull())
            assertEquals(BackupFormat.ENTRY_PROTOBUF_PAYLOAD, failure.expected)
            assertAccountIsUntouched()
        }

    /**
     * A container of v2 with a JSON payload is refused.
     *
     * The layout of v2 has no JSON payload: the JSON payload is the one of the
     * layout of v1, and an archive that mixes the two does not hold together.
     */
    @Test
    fun `a container of version two with a JSON payload is refused`() =
        runTest {
            val path =
                writeArchive(
                    name = "json-in-v2.zip",
                    payloadBytes = jsonBytesOf(payloadWithATask()),
                    encoding = BackupPayloadEncoding.JSON.wireName,
                    payloadSchemaVersion = 0,
                    entryName = BackupFormat.ENTRY_PROTOBUF_PAYLOAD,
                    shape = ManifestShape(formatVersion = BackupFormat.FORMAT_VERSION),
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: the layout of v2 has no JSON payload")
            val failure = assertIs<BackupPayloadError.UnsupportedContainerEncoding>(restored.exceptionOrNull())
            assertEquals(BackupFormat.FORMAT_VERSION, failure.formatVersion)
            assertEquals(BackupPayloadEncoding.JSON.wireName, failure.encoding)
            assertAccountIsUntouched()
        }

    /**
     * An archive that carries no payload at all is refused.
     */
    @Test
    fun `an archive without the entry its manifest promises is refused`() =
        runTest {
            val path =
                zipOf(
                    BackupFormat.ENTRY_MANIFEST to
                        manifestBytes(
                            formatVersion = BackupFormat.FORMAT_VERSION,
                            encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                            payloadSchemaVersion = BackupFormat.protobuf_schema_version,
                            payloadBytes = ByteArray(0),
                        ),
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: it carries no payload")
            assertIs<BackupPayloadError.MissingPayloadEntry>(restored.exceptionOrNull())
            assertAccountIsUntouched()
        }

    /**
     * An archive that carries its payload under both names is refused.
     *
     * Two entries that both claim to be the payload do not say which one it
     * is, and a reader that picked one would be deciding the contents of the
     * archive on its own.
     */
    @Test
    fun `an archive with the payload under both names is refused`() =
        runTest {
            val payload = BackupPayloadProtobuf.encode(payloadWithATask())
            val path =
                zipOf(
                    BackupFormat.ENTRY_MANIFEST to
                        manifestBytes(
                            formatVersion = BackupFormat.FORMAT_VERSION,
                            encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                            payloadSchemaVersion = BackupFormat.protobuf_schema_version,
                            payloadBytes = payload,
                        ),
                    BackupFormat.ENTRY_PROTOBUF_PAYLOAD to payload,
                    BackupFormat.ENTRY_JSON_PAYLOAD to payload,
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: it carries its payload twice")
            val failure = assertIs<BackupPayloadError.AmbiguousPayloadEntries>(restored.exceptionOrNull())
            assertEquals(
                listOf(BackupFormat.ENTRY_JSON_PAYLOAD, BackupFormat.ENTRY_PROTOBUF_PAYLOAD),
                failure.entries,
            )
            assertAccountIsUntouched()
        }

    /**
     * An archive that carries the same entry twice is refused.
     *
     * A name says which file it is, and two files under one name do not say
     * which of the two the name stands for. The reader that kept one of them
     * would be deciding the contents of the archive by the order the entries
     * happen to be in — so the archive is refused, and it is refused as the
     * thing it is: a container that says the same thing twice.
     */
    @Test
    fun `an archive with the same entry twice is refused`() =
        runTest {
            val payload = BackupPayloadProtobuf.encode(payloadWithATask())
            val path =
                archiveWithRepeatedEntry(
                    name = BackupFormat.ENTRY_PROTOBUF_PAYLOAD,
                    contents = listOf(payload, payload),
                    others =
                        listOf(
                            BackupFormat.ENTRY_MANIFEST to
                                manifestBytes(
                                    formatVersion = BackupFormat.FORMAT_VERSION,
                                    encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                                    payloadSchemaVersion = BackupFormat.protobuf_schema_version,
                                    payloadBytes = payload,
                                ),
                        ),
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: it carries one name twice")
            val failure = assertIs<BackupPayloadError.DuplicateZipEntry>(restored.exceptionOrNull())
            assertEquals(BackupFormat.ENTRY_PROTOBUF_PAYLOAD, failure.name)
            assertAccountIsUntouched()
        }

    /**
     * An archive that carries the manifest twice is refused.
     *
     * The manifest is what says which encoding the payload is in and which
     * rows it holds. Two manifests do not say which of the two the archive
     * means, so the archive is refused before the manifest is read at all.
     */
    @Test
    fun `an archive with the manifest twice is refused`() =
        runTest {
            val payload = BackupPayloadProtobuf.encode(payloadWithATask())
            val path =
                archiveWithRepeatedEntry(
                    name = BackupFormat.ENTRY_MANIFEST,
                    contents =
                        listOf(
                            manifestBytes(
                                formatVersion = BackupFormat.FORMAT_VERSION,
                                encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                                payloadSchemaVersion = BackupFormat.protobuf_schema_version,
                                payloadBytes = payload,
                            ),
                            manifestBytes(
                                formatVersion = BackupFormat.FORMAT_VERSION,
                                encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                                payloadSchemaVersion = BackupFormat.protobuf_schema_version,
                                payloadBytes = payload,
                            ),
                        ),
                    others = listOf(BackupFormat.ENTRY_PROTOBUF_PAYLOAD to payload),
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: it carries one name twice")
            val failure = assertIs<BackupPayloadError.DuplicateZipEntry>(restored.exceptionOrNull())
            assertEquals(BackupFormat.ENTRY_MANIFEST, failure.name)
            assertAccountIsUntouched()
        }

    /**
     * An archive that carries the same attachment twice is refused.
     *
     * An attachment is a file of the account, and two files under one name do
     * not say which of them the account's file is — the same rule as for the
     * entries of the archive itself.
     */
    @Test
    fun `an archive with the same attachment twice is refused`() =
        runTest {
            val payload = BackupPayloadProtobuf.encode(payloadWithATask())
            val path =
                archiveWithRepeatedEntry(
                    name = BackupFormat.DIR_ATTACHMENTS + "note.md",
                    contents = listOf("first".toByteArray(), "second".toByteArray()),
                    others =
                        listOf(
                            BackupFormat.ENTRY_MANIFEST to
                                manifestBytes(
                                    formatVersion = BackupFormat.FORMAT_VERSION,
                                    encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                                    payloadSchemaVersion = BackupFormat.protobuf_schema_version,
                                    payloadBytes = payload,
                                ),
                            BackupFormat.ENTRY_PROTOBUF_PAYLOAD to payload,
                        ),
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: it carries one name twice")
            val failure = assertIs<BackupPayloadError.DuplicateZipEntry>(restored.exceptionOrNull())
            assertEquals(BackupFormat.DIR_ATTACHMENTS + "note.md", failure.name)
            assertAccountIsUntouched()
        }

    /**
     * An archive that carries the same unknown entry twice is refused.
     *
     * The rule is about the archive and not about the entries this build
     * reads: a name that appears twice says the same thing twice, whether the
     * entry behind it is one this build knows or not.
     */
    @Test
    fun `an archive with the same unknown entry twice is refused`() =
        runTest {
            val payload = BackupPayloadProtobuf.encode(payloadWithATask())
            val path =
                archiveWithRepeatedEntry(
                    name = "readme.txt",
                    contents = listOf("first".toByteArray(), "second".toByteArray()),
                    others =
                        listOf(
                            BackupFormat.ENTRY_MANIFEST to
                                manifestBytes(
                                    formatVersion = BackupFormat.FORMAT_VERSION,
                                    encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                                    payloadSchemaVersion = BackupFormat.protobuf_schema_version,
                                    payloadBytes = payload,
                                ),
                            BackupFormat.ENTRY_PROTOBUF_PAYLOAD to payload,
                        ),
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: it carries one name twice")
            val failure = assertIs<BackupPayloadError.DuplicateZipEntry>(restored.exceptionOrNull())
            assertEquals("readme.txt", failure.name)
            assertAccountIsUntouched()
        }

    /**
     * A refused archive leaves the account of the user exactly as it was.
     *
     * The account that is refused is not an empty one: there are rows in it
     * and files of its own, and a refusal that took a row away or wrote a file
     * over one would be a refusal that changed the account on its way out.
     */
    @Test
    fun `an archive with the same entry twice leaves the account of the user as it was`() =
        runTest {
            targetDb.taskDao().upsert(task("task-of-the-account"))
            val attachments = File(tempDir, "attachments")
            attachments.mkdirs()
            val file = File(attachments, "of-the-account.txt")
            file.writeText("the bytes of the account")

            val payload = BackupPayloadProtobuf.encode(payloadWithATask())
            val path =
                archiveWithRepeatedEntry(
                    name = BackupFormat.ENTRY_PROTOBUF_PAYLOAD,
                    contents = listOf(payload, payload),
                    others =
                        listOf(
                            BackupFormat.ENTRY_MANIFEST to
                                manifestBytes(
                                    formatVersion = BackupFormat.FORMAT_VERSION,
                                    encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                                    payloadSchemaVersion = BackupFormat.protobuf_schema_version,
                                    payloadBytes = payload,
                                ),
                        ),
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: it carries one name twice")
            assertIs<BackupPayloadError.DuplicateZipEntry>(restored.exceptionOrNull())
            assertEquals(
                listOf("task-of-the-account"),
                targetDb.taskDao().listAllForUser(owner.value).map { it.id },
                "a refused archive leaves the rows of the account alone",
            )
            assertTrue(file.exists(), "a refused archive leaves the files of the account alone")
            assertEquals("the bytes of the account", file.readText())
        }

    /**
     * An archive whose payload does not hash to what the manifest says is
     * refused — and the checksum is the one of the entry the payload is in.
     */
    @Test
    fun `an archive whose checksum does not match is refused`() =
        runTest {
            val payload = BackupPayloadProtobuf.encode(payloadWithATask())
            val path =
                zipOf(
                    BackupFormat.ENTRY_MANIFEST to
                        manifestBytes(
                            formatVersion = BackupFormat.FORMAT_VERSION,
                            encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                            payloadSchemaVersion = BackupFormat.protobuf_schema_version,
                            payloadBytes = payload,
                            checksum = "0".repeat(64),
                        ),
                    BackupFormat.ENTRY_PROTOBUF_PAYLOAD to payload,
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: the payload does not match its checksum")
            assertIs<BackupPayloadError.ChecksumMismatch>(restored.exceptionOrNull())
            assertAccountIsUntouched()
        }

    /**
     * An archive of a container version this build does not read is refused.
     */
    @Test
    fun `an archive of a container version this build does not read is refused`() =
        runTest {
            val payload = BackupPayloadProtobuf.encode(payloadWithATask())
            val path =
                zipOf(
                    BackupFormat.ENTRY_MANIFEST to
                        manifestBytes(
                            formatVersion = BackupFormat.FORMAT_VERSION + 1,
                            encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                            payloadSchemaVersion = BackupFormat.protobuf_schema_version,
                            payloadBytes = payload,
                        ),
                    BackupFormat.ENTRY_PROTOBUF_PAYLOAD to payload,
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: its layout is from the future")
            val failure = assertIs<BackupPayloadError.UnsupportedFormatVersion>(restored.exceptionOrNull())
            assertEquals(BackupFormat.FORMAT_VERSION + 1, failure.version)
            assertAccountIsUntouched()
        }

    // ─── the helpers ────────────────────────────────────────────────────────────

    /** The entries of the archive at [path]. */
    private fun entriesOf(path: String): List<String> =
        java.util.zip.ZipFile(path).use { zip ->
            zip.entries().toList().map { it.name }
        }

    /** An archive written by hand, with the entries it is given. */
    private fun zipOf(vararg entries: Pair<String, ByteArray>): String {
        val path = File(tempDir, "hand-written-${entries.hashCode()}.zip").absolutePath
        ZipOutputStream(FileOutputStream(path)).use { zos ->
            entries.forEach { (name, bytes) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return path
    }

    /**
     * An archive written by hand that carries one name twice.
     *
     * The zip writer refuses a name that is already there, so the archive
     * under test is written by hand — see [zipWithRepeatedEntry].
     */
    private fun archiveWithRepeatedEntry(
        name: String,
        contents: List<ByteArray>,
        others: List<Pair<String, ByteArray>> = emptyList(),
    ): String {
        val bytes = zipWithRepeatedEntry(name, contents, others)
        // The name of an entry may hold a slash — an attachment does — and a
        // file name may not, so the name of the file is a name of its own.
        val fileName = "hand-written-repeated-" + name.replace('/', '_') + ".zip"
        val path = File(tempDir, fileName).absolutePath
        FileOutputStream(path).use { it.write(bytes) }
        return path
    }

    /** The manifest of an archive written by hand. */
    private fun manifestBytes(
        formatVersion: Int,
        encoding: String,
        payloadSchemaVersion: Int,
        payloadBytes: ByteArray,
        checksum: String = BackupDomain.sha256Hex(payloadBytes),
        schemaVersion: Int = BackupFormat.json_schema_version,
    ): ByteArray =
        """
        {"formatVersion":$formatVersion,"appName":"${BackupFormat.APP_NAME}","appVersion":"test",
        "createdAtEpochMillis":1,"userIdHash":"hash","schemaVersion":$schemaVersion,
        "entityCounts":{"tasks":1},"payloadChecksum":"$checksum",
        "payloadEncoding":"$encoding","payloadSchemaVersion":$payloadSchemaVersion}
        """.trimIndent().encodeToByteArray()

    /** The account is exactly as it was found. */
    private suspend fun assertAccountIsUntouched() {
        assertTrue(
            targetDb.taskDao().listAllForUser(owner.value).isEmpty(),
            "a refused archive leaves the account alone",
        )
        val attachments = File(tempDir, "attachments")
        assertTrue(
            !attachments.exists() || attachments.listFiles()?.isEmpty() == true,
            "a refused archive leaves the files of the account alone",
        )
    }
}
