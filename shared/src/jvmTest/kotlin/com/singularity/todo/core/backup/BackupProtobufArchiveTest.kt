package com.singularity.todo.core.backup

import com.singularity.todo.core.serialization.StableJson
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The archive says which encoding its payload is in, and the reader believes it.
 *
 * ## What is at stake
 *
 * The payload of an archive may be written in JSON or in Protobuf, and the
 * reader has to know which one it is looking at before it reads a byte of it.
 * Two ways of knowing are possible, and only one of them is safe: the reader
 * can look at the bytes and guess, or the archive can say.
 *
 * A guess is wrong the moment the format is not what the guess expects — and
 * a payload that is read as the wrong format is not a payload that fails to
 * read: it is rows that come back with the wrong values in them. So the
 * archive says, in its manifest, and the reader is routed by that and by
 * nothing else.
 *
 * ## What these tests hold
 *
 * - the export says in its manifest which encoding it wrote;
 * - a new export is written in Protobuf — the JSON writer is gone;
 * - both encodings are restored;
 * - an archive that says nothing is a legacy archive, and it is JSON;
 * - an archive that says one thing and carries another is refused;
 * - an archive of a version this build does not read is refused;
 * - a refused archive leaves the account exactly as it was.
 */
@Tag("fast")
class BackupProtobufArchiveTest : BackupProtobufArchiveFixture() {
    /**
     * The export says which encoding it wrote.
     *
     * The manifest is what the reader is routed by, so the export that writes
     * a Protobuf payload has to say so — and say the version of the wire
     * format it wrote, which is a number of its own.
     */
    @Test
    fun `an export says in its manifest which encoding it wrote`() =
        runTest {
            sourceDb.taskDao().upsert(task("task-1"))

            val path = File(tempDir, "protobuf.zip").absolutePath
            val exported =
                exporter().export(
                    exportOptions {
                        userId = owner
                        destPath = path
                        includeAttachments = false
                    },
                )
            assertTrue(exported.isSuccess, "the export failed: ${exported.exceptionOrNull()}")

            val manifest = manifestOf(path)
            assertEquals(BackupPayloadEncoding.PROTOBUF, manifest.payloadEncoding)
            assertEquals(BackupFormat.protobuf_schema_version, manifest.payloadSchemaVersion)

            val payload = BackupPayloadProtobuf.decode(payloadBytesOf(path))
            assertEquals(listOf("task-1"), payload.tasks.map { it.id }, "the task did not travel")
        }

    /**
     * A new export is written in Protobuf.
     *
     * The rollout has happened: the JSON writer is deleted, so there is no
     * switch to turn and no way to ask for a JSON export. The manifest says
     * `"protobuf"` and names the version of the wire format it wrote — the
     * reader is routed by those two numbers and by nothing else.
     *
     * The archives written before the rollout are JSON, and they are still
     * restored: the reader of a legacy encoding is not behind the writer.
     */
    @Test
    fun `a new export is written in Protobuf`() =
        runTest {
            sourceDb.taskDao().upsert(task("task-1"))

            val path = File(tempDir, "default.zip").absolutePath
            val exported =
                exporter().export(
                    exportOptions {
                        userId = owner
                        destPath = path
                        includeAttachments = false
                    },
                )
            assertTrue(exported.isSuccess, "the export failed: ${exported.exceptionOrNull()}")

            val manifest = manifestOf(path)
            assertEquals(BackupPayloadEncoding.PROTOBUF, manifest.payloadEncoding)
            assertEquals(BackupFormat.protobuf_schema_version, manifest.payloadSchemaVersion)

            val payload = BackupPayloadProtobuf.decode(payloadBytesOf(path))
            assertEquals(listOf("task-1"), payload.tasks.map { it.id }, "the task did not travel")
        }

    /**
     * A Protobuf archive is restored.
     */
    @Test
    fun `a Protobuf archive is restored`() =
        runTest {
            sourceDb.taskDao().upsert(task("task-1"))

            val path = File(tempDir, "protobuf.zip").absolutePath
            val exported =
                exporter().export(
                    exportOptions {
                        userId = owner
                        destPath = path
                        includeAttachments = false
                    },
                )
            assertTrue(exported.isSuccess, "the export failed: ${exported.exceptionOrNull()}")

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")

            assertEquals(
                listOf("task-1"),
                targetDb.taskDao().listAllForUser(owner.value).map { it.id },
                "the task did not come back",
            )
        }

    /**
     * An archive that says nothing about its encoding is a legacy archive.
     *
     * Every archive written before the Protobuf payload existed says nothing,
     * and it is JSON. The reader does not need to be told twice.
     */
    @Test
    fun `an archive that says nothing about its encoding is restored as JSON`() =
        runTest {
            val payload = payloadWithATask()
            val path = writeLegacyArchive("legacy.zip", jsonBytesOf(payload))

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")

            assertEquals(
                listOf("task-1"),
                targetDb.taskDao().listAllForUser(owner.value).map { it.id },
                "the task of the legacy archive did not come back",
            )
        }

    @Test
    fun protobufVersionOneBaseStillAcceptsLegacyJsonChanges() =
        runTest {
            val payload = payloadWithATask()
            val legacyBytes =
                BackupPayloadProto.ADAPTER.encode(
                    BackupPayloadProto.ADAPTER.decode(BackupPayloadProtobuf.encode(payload)).copy(
                        payload_schema_version = BackupFormat.LEGACY_PROTOBUF_SCHEMA_VERSION,
                        payload_kind = null,
                    ),
                )
            val path =
                writeArchive(
                    name = "old-protobuf.zip",
                    payloadBytes = legacyBytes,
                    encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                    payloadSchemaVersion = BackupFormat.LEGACY_PROTOBUF_SCHEMA_VERSION,
                )
            val changed = payload.copy(tasks = payload.tasks.map { it.copy(title = "changed") })
            val delta = BackupDelta(payload.schemaVersion, 2L, changed)
            val entry =
                StableJson
                    .encodeToString(
                        BackupDelta.serializer(),
                        delta,
                    ).encodeToByteArray()
            val restored =
                importer().import(
                    ImportOptions(sourcePath = path, targetUserId = owner, entries = listOf(entry)),
                )
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")
            assertEquals(
                "changed",
                targetDb
                    .taskDao()
                    .listAllForUser(owner.value)
                    .single()
                    .title,
            )
        }

    @Test
    fun aSupportedWireVersionThatDisagreesWithTheManifestIsRefused() =
        runTest {
            val path =
                writeArchive(
                    name = "mismatched-wire.zip",
                    payloadBytes = BackupPayloadProtobuf.encode(payloadWithATask()),
                    encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                    payloadSchemaVersion = BackupFormat.LEGACY_PROTOBUF_SCHEMA_VERSION,
                )
            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))
            assertIs<BackupPayloadError.MalformedPayload>(restored.exceptionOrNull())
            assertTrue(targetDb.taskDao().listAllForUser(owner.value).isEmpty())
        }

    /**
     * An archive that says Protobuf and carries JSON is refused.
     *
     * The reader is routed by the manifest and never by the bytes, so an
     * archive that says one thing and carries another does not hold together.
     * It is refused — not read as one of the two, and not read as the other.
     */
    @Test
    fun `an archive that says Protobuf and carries JSON is refused`() =
        runTest {
            val payload = payloadWithATask()
            val path =
                writeArchive(
                    name = "lying.zip",
                    payloadBytes = jsonBytesOf(payload),
                    encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                    payloadSchemaVersion = BackupFormat.protobuf_schema_version,
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: it says one thing and carries another")
            assertIs<BackupPayloadError.MalformedPayload>(restored.exceptionOrNull())
            assertTrue(
                targetDb.taskDao().listAllForUser(owner.value).isEmpty(),
                "a refused archive leaves the account alone",
            )
        }

    /**
     * A payload of a version this build does not read is refused.
     *
     * The rows it holds may mean something this build does not know, and
     * reading them as if they meant what this build knows would restore a lie.
     */
    @Test
    fun `an archive of a payload version this build does not read is refused`() =
        runTest {
            val path =
                writeArchive(
                    name = "future.zip",
                    payloadBytes = BackupPayloadProtobuf.encode(payloadWithATask()),
                    encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                    payloadSchemaVersion = BackupFormat.protobuf_schema_version + 1,
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: its version is from the future")
            val failure = assertIs<BackupPayloadError.UnsupportedPayloadSchemaVersion>(restored.exceptionOrNull())
            assertEquals(BackupFormat.protobuf_schema_version + 1, failure.version)
            assertTrue(
                targetDb.taskDao().listAllForUser(owner.value).isEmpty(),
                "a refused archive leaves the account alone",
            )
        }

    /**
     * An archive of an encoding nobody knows is refused.
     *
     * Reading its bytes as one of the known encodings would be a guess, and a
     * guess is what the manifest exists to make unnecessary.
     */
    @Test
    fun `an archive of an encoding nobody knows is refused`() =
        runTest {
            val path =
                writeArchive(
                    name = "unknown.zip",
                    payloadBytes = jsonBytesOf(payloadWithATask()),
                    encoding = "yaml",
                    payloadSchemaVersion = BackupFormat.protobuf_schema_version,
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: nobody knows that encoding")
            val failure = assertIs<BackupPayloadError.UnknownPayloadEncoding>(restored.exceptionOrNull())
            assertEquals("yaml", failure.encoding)
            assertTrue(
                targetDb.taskDao().listAllForUser(owner.value).isEmpty(),
                "a refused archive leaves the account alone",
            )
        }

    /**
     * A Protobuf payload that is cut short is refused.
     *
     * The payload is checked against the checksum the manifest names before it
     * is read, so a payload that is cut short is a payload that does not pass
     * the checksum — but the reader refuses it on its own too, because the
     * reader is what a payload is read by.
     */
    @Test
    fun `a Protobuf payload that is cut short is refused`() =
        runTest {
            val bytes = BackupPayloadProtobuf.encode(payloadWithATask())
            val path =
                writeArchive(
                    name = "truncated.zip",
                    payloadBytes = bytes.copyOf(bytes.size - 1),
                    encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                    payloadSchemaVersion = BackupFormat.protobuf_schema_version,
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: the payload is cut short")
            assertIs<BackupPayloadError.MalformedPayload>(restored.exceptionOrNull())
            assertTrue(
                targetDb.taskDao().listAllForUser(owner.value).isEmpty(),
                "a refused archive leaves the account alone",
            )
        }

    /**
     * A payload that does not hash to what the manifest says is refused.
     *
     * The checksum is the container's own safeguard, and it holds for a
     * Protobuf payload as it holds for a JSON one.
     */
    @Test
    fun `a Protobuf payload that does not hash to what the manifest says is refused`() =
        runTest {
            val path =
                writeArchive(
                    name = "corrupt.zip",
                    payloadBytes = BackupPayloadProtobuf.encode(payloadWithATask()),
                    encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                    payloadSchemaVersion = BackupFormat.protobuf_schema_version,
                    checksum = "0".repeat(64),
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: the payload does not match its checksum")
            assertIs<BackupPayloadError.ChecksumMismatch>(restored.exceptionOrNull())
        }

    /**
     * Two exports of the same rows write the same bytes.
     *
     * The payload is written by a codec that lives in `commonMain`, so the
     * bytes of an archive do not depend on the device that wrote it. Two
     * exports of the same account are the same bytes — and a payload whose
     * bytes move from one device to another is a payload that cannot be
     * compared with anything.
     */
    @Test
    fun `two exports of the same rows write the same bytes`() =
        runTest {
            sourceDb.taskDao().upsert(task("task-1"))

            val first = File(tempDir, "first.zip").absolutePath
            val second = File(tempDir, "second.zip").absolutePath
            listOf(first, second).forEach { path ->
                val exported =
                    exporter().export(
                        exportOptions {
                            userId = owner
                            destPath = path
                            includeAttachments = false
                        },
                    )
                assertTrue(exported.isSuccess, "the export failed: ${exported.exceptionOrNull()}")
            }

            assertTrue(
                payloadBytesOf(first).contentEquals(payloadBytesOf(second)),
                "two exports of the same rows wrote different bytes",
            )
        }

    /**
     * The whole circle: export, import, export — and the second export carries
     * the same rows as the first.
     *
     * A restore that loses a field is a restore that reports success and
     * quietly drops something, and the only way to see it is to look at what
     * comes out of the second export: the rows of the account after the round
     * trip, compared with the rows that went in.
     */
    @Test
    fun `an export, an import and an export again carry the same rows`() =
        runTest {
            sourceDb.taskDao().upsert(task("task-1"))

            val first = File(tempDir, "circle-first.zip").absolutePath
            val exported =
                exporter().export(
                    exportOptions {
                        userId = owner
                        destPath = first
                        includeAttachments = false
                    },
                )
            assertTrue(exported.isSuccess, "the export failed: ${exported.exceptionOrNull()}")

            val restored = importer().import(ImportOptions(sourcePath = first, targetUserId = owner))
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")

            val second = File(tempDir, "circle-second.zip").absolutePath
            val exportedAgain =
                exporter(targetDb).export(
                    exportOptions {
                        userId = owner
                        destPath = second
                        includeAttachments = false
                    },
                )
            assertTrue(exportedAgain.isSuccess, "the second export failed: ${exportedAgain.exceptionOrNull()}")

            assertTrue(
                payloadBytesOf(first).contentEquals(payloadBytesOf(second)),
                "the archive written after the restore does not carry the rows that went in",
            )
        }

    /**
     * An archive that says it is JSON is a legacy archive.
     *
     * The encoding is named in the manifest, and the name is read as it is
     * written: an archive that says `json` is JSON, whether it says so
     * because it was written before the name existed or because somebody wrote
     * it by hand.
     */
    @Test
    fun `an archive that says it is JSON is restored as JSON`() =
        runTest {
            val payload = payloadWithATask()
            val path =
                writeArchive(
                    name = "legacy-json.zip",
                    payloadBytes = jsonBytesOf(payload),
                    encoding = BackupPayloadEncoding.JSON.wireName,
                    payloadSchemaVersion = 0,
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")

            assertEquals(
                listOf("task-1"),
                targetDb.taskDao().listAllForUser(owner.value).map { it.id },
                "the task of the legacy archive did not come back",
            )
        }

    /**
     * The export after a legacy restore is written in Protobuf.
     *
     * The reader of a legacy encoding is not the writer of one: the archive
     * that comes out of a restore of a legacy archive is an archive of this
     * build, and it is written the way this build writes.
     */
    @Test
    fun `an export after a legacy restore is written in Protobuf and carries the data`() =
        runTest {
            val payload = payloadWithATask()
            val legacy = writeLegacyArchive("legacy.zip", jsonBytesOf(payload))

            val restored = importer().import(ImportOptions(sourcePath = legacy, targetUserId = owner))
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")

            val path = File(tempDir, "after-legacy.zip").absolutePath
            val exported =
                exporter(targetDb).export(
                    exportOptions {
                        userId = owner
                        destPath = path
                        includeAttachments = false
                    },
                )
            assertTrue(exported.isSuccess, "the export failed: ${exported.exceptionOrNull()}")

            val manifest = manifestOf(path)
            assertEquals(BackupPayloadEncoding.PROTOBUF, manifest.payloadEncoding)
            assertEquals(BackupFormat.protobuf_schema_version, manifest.payloadSchemaVersion)

            val written = BackupPayloadProtobuf.decode(payloadBytesOf(path))
            assertEquals(listOf("task-1"), written.tasks.map { it.id }, "the task did not travel")
        }

    /**
     * A JSON change of the manifest's version is restored.
     *
     * A chain is one chain: the base and the change that follows it say the
     * same thing about the shape of their rows, and the change is applied
     * after the base — so the account that comes back carries the rows of the
     * base with the rows of the change on top of them.
     */
    @Test
    fun `a JSON change of the manifest's version is restored`() =
        runTest {
            val payload = payloadWithATask()
            val path =
                writeArchive(
                    name = "json-chain.zip",
                    payloadBytes = jsonBytesOf(payload),
                    encoding = BackupPayloadEncoding.JSON.wireName,
                    payloadSchemaVersion = 0,
                )
            val changed = payload.copy(tasks = payload.tasks.map { it.copy(title = "changed") })

            val restored =
                importer().import(
                    ImportOptions(
                        sourcePath = path,
                        targetUserId = owner,
                        entries = listOf(jsonChangeOf(BackupDelta(payload.schemaVersion, 2L, changed))),
                    ),
                )

            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")
            assertEquals(
                "changed",
                targetDb
                    .taskDao()
                    .listAllForUser(owner.value)
                    .single()
                    .title,
                "the change did not come back",
            )
        }

    /**
     * A JSON change of another version is refused.
     *
     * The manifest says what shape the rows of the chain are, and every frame
     * of the chain has to be of that shape: a change of another shape is a
     * change of another archive, and applying it to this one is a restore that
     * mixes two accounts. It is refused — before the first row of the base is
     * written, so the account keeps the rows it had.
     */
    @Test
    fun `a JSON change of another version is refused`() =
        runTest {
            val payload = payloadWithATask()
            val path =
                writeArchive(
                    name = "json-chain-of-another-version.zip",
                    payloadBytes = jsonBytesOf(payload),
                    encoding = BackupPayloadEncoding.JSON.wireName,
                    payloadSchemaVersion = 0,
                )
            val otherVersion = BackupFormat.json_schema_version - 1
            val changed =
                payload.copy(
                    schemaVersion = otherVersion,
                    tasks = payload.tasks.map { it.copy(title = "changed") },
                )
            targetDb.taskDao().upsert(task("sentinel"))

            val restored =
                importer().import(
                    ImportOptions(
                        sourcePath = path,
                        targetUserId = owner,
                        entries = listOf(jsonChangeOf(BackupDelta(otherVersion, 2L, changed))),
                    ),
                )

            assertTrue(restored.isFailure, "a change of another version must be refused")
            val failure = assertIs<BackupPayloadError.SchemaVersionMismatch>(restored.exceptionOrNull())
            assertEquals(BackupFormat.json_schema_version, failure.manifestVersion)
            assertEquals(otherVersion, failure.payloadVersion)
            assertEquals(
                listOf("sentinel"),
                targetDb.taskDao().listAllForUser(owner.value).map { it.id },
                "a refused chain leaves the account exactly as it was",
            )
        }

    /**
     * A Protobuf change of the manifest's version is restored.
     *
     * The same chain in the other encoding: the base and the change say the
     * same thing about the shape of their rows, and the change lands on top of
     * the base.
     */
    @Test
    fun `a Protobuf change of the manifest's version is restored`() =
        runTest {
            val payload = payloadWithATask()
            val path =
                writeArchive(
                    name = "protobuf-chain.zip",
                    payloadBytes = BackupPayloadProtobuf.encode(payload),
                    encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                    payloadSchemaVersion = BackupFormat.protobuf_schema_version,
                )
            val changed = payload.copy(tasks = payload.tasks.map { it.copy(title = "changed") })

            val restored =
                importer().import(
                    ImportOptions(
                        sourcePath = path,
                        targetUserId = owner,
                        entries =
                            listOf(
                                BackupPayloadProtobuf.encodeDelta(
                                    BackupDelta(payload.schemaVersion, 2L, changed),
                                ),
                            ),
                    ),
                )

            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")
            assertEquals(
                "changed",
                targetDb
                    .taskDao()
                    .listAllForUser(owner.value)
                    .single()
                    .title,
                "the change did not come back",
            )
        }

    /**
     * A Protobuf change of another version is refused.
     *
     * The chain is one shape in Protobuf as it is in JSON: a change of
     * another shape belongs to another archive, and it is refused before the
     * account is touched.
     */
    @Test
    fun `a Protobuf change of another version is refused`() =
        runTest {
            val payload = payloadWithATask()
            val path =
                writeArchive(
                    name = "protobuf-chain-of-another-version.zip",
                    payloadBytes = BackupPayloadProtobuf.encode(payload),
                    encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                    payloadSchemaVersion = BackupFormat.protobuf_schema_version,
                )
            val otherVersion = BackupFormat.json_schema_version - 1
            val changed =
                payload.copy(
                    schemaVersion = otherVersion,
                    tasks = payload.tasks.map { it.copy(title = "changed") },
                )
            targetDb.taskDao().upsert(task("sentinel"))

            val restored =
                importer().import(
                    ImportOptions(
                        sourcePath = path,
                        targetUserId = owner,
                        entries =
                            listOf(
                                BackupPayloadProtobuf.encodeDelta(
                                    BackupDelta(otherVersion, 2L, changed),
                                ),
                            ),
                    ),
                )

            assertTrue(restored.isFailure, "a change of another version must be refused")
            val failure = assertIs<BackupPayloadError.SchemaVersionMismatch>(restored.exceptionOrNull())
            assertEquals(BackupFormat.json_schema_version, failure.manifestVersion)
            assertEquals(otherVersion, failure.payloadVersion)
            assertEquals(
                listOf("sentinel"),
                targetDb.taskDao().listAllForUser(owner.value).map { it.id },
                "a refused chain leaves the account exactly as it was",
            )
        }

    /** The change, as the bytes of a JSON archive carry it. */
    private fun jsonChangeOf(delta: BackupDelta): ByteArray =
        StableJson
            .encodeToString(
                BackupDelta.serializer(),
                delta,
            ).encodeToByteArray()
}
