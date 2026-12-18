package com.singularity.todo.core.backup

import co.touchlab.kermit.CommonWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.loggerConfigInit
import com.singularity.todo.core.attachments.AttachmentStorage
import com.singularity.todo.core.database.TaskEntity
import com.singularity.todo.core.files.JvmFileSourceFactory
import com.singularity.todo.core.files.JvmFileSystem
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.test.fakes.FakeAppDatabase
import com.singularity.todo.test.fakes.FakeReadSnapshot
import com.singularity.todo.test.fakes.FakeTasksSettingsRepository
import com.singularity.todo.test.fakes.FakeUnitOfWork
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock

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
class BackupProtobufArchiveTest {
    private val tempDirLazy = lazy { Files.createTempDirectory("singularity-backup-protobuf-").toFile() }
    private val tempDir: File by tempDirLazy

    @AfterTest
    fun tearDown() {
        if (tempDirLazy.isInitialized()) tempDir.deleteRecursively()
    }

    private val fs = JvmFileSystem()

    private val sourceDb = FakeAppDatabase()

    private val targetDb = FakeAppDatabase()

    private val owner = UserId("protobuf-archive-user")

    private val settings = FakeTasksSettingsRepository()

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
            assertEquals(BackupPayloadEncoding.PROTOBUF.wireName, manifest.payloadEncoding)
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
            assertEquals(BackupPayloadEncoding.PROTOBUF.wireName, manifest.payloadEncoding)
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
            assertEquals(BackupPayloadEncoding.PROTOBUF.wireName, manifest.payloadEncoding)
            assertEquals(BackupFormat.protobuf_schema_version, manifest.payloadSchemaVersion)

            val written = BackupPayloadProtobuf.decode(payloadBytesOf(path))
            assertEquals(listOf("task-1"), written.tasks.map { it.id }, "the task did not travel")
        }

    /**
     * An archive of another application is refused.
     *
     * Its versions say nothing about whether this build can read its rows, and
     * the payload of another application is not this application's rows.
     */
    @Test
    fun `an archive of another application is refused`() =
        runTest {
            val path =
                writeArchive(
                    name = "foreign.zip",
                    payloadBytes = BackupPayloadProtobuf.encode(payloadWithATask()),
                    encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                    payloadSchemaVersion = BackupFormat.protobuf_schema_version,
                    shape = ManifestShape(appName = "another-app"),
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: it is another application's")
            assertIs<BackupPayloadError.ForeignArchive>(restored.exceptionOrNull())
            assertTrue(
                targetDb.taskDao().listAllForUser(owner.value).isEmpty(),
                "a refused archive leaves the account alone",
            )
        }

    /**
     * An archive whose manifest counts do not match its payload is refused.
     *
     * The manifest says how many rows of each kind the archive carries, and
     * the payload is the rows. A manifest that does not match them is an
     * archive that does not hold together, and the refusal happens before the
     * first row of it is written.
     */
    @Test
    fun `an archive whose manifest counts do not match its payload is refused`() =
        runTest {
            val path =
                writeArchive(
                    name = "lying-counts.zip",
                    payloadBytes = BackupPayloadProtobuf.encode(payloadWithATask()),
                    encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                    payloadSchemaVersion = BackupFormat.protobuf_schema_version,
                    shape = ManifestShape(entityCounts = """{"tasks":7}"""),
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: its manifest does not match it")
            val failure = assertIs<BackupPayloadError.ManifestCountsMismatch>(restored.exceptionOrNull())
            assertEquals(7, failure.expected.tasks)
            assertEquals(1, failure.actual.tasks)
            assertTrue(
                targetDb.taskDao().listAllForUser(owner.value).isEmpty(),
                "a refused archive leaves the account alone",
            )
        }

    /**
     * A manifest that cannot be read is refused, and the reason is named.
     *
     * The manifest is the first thing the reader reads, and a manifest that is
     * not a manifest is a damaged archive. The refusal says so in the
     * backup's own words — the person is told that the manifest cannot be
     * read, and not that "the import failed" (FR-039).
     */
    @Test
    fun `an archive whose manifest cannot be read is refused`() =
        runTest {
            val path =
                writeArchiveWithManifest(
                    name = "broken-manifest.zip",
                    manifestBytes = "{ this is not a manifest".encodeToByteArray(),
                    payloadBytes = BackupPayloadProtobuf.encode(payloadWithATask()),
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: its manifest cannot be read")
            assertIs<BackupPayloadError.MalformedManifest>(restored.exceptionOrNull())
            assertTrue(
                targetDb.taskDao().listAllForUser(owner.value).isEmpty(),
                "a refused archive leaves the account alone",
            )
        }

    /**
     * A JSON manifest that declares a shape of the payload is refused.
     *
     * A JSON payload has no shape of its own: the shape of its rows is the
     * manifest's own `schemaVersion`. A manifest that declares a second one
     * says something about the archive that cannot be true, and an archive
     * that cannot be true is refused before a byte of the payload is read.
     */
    @Test
    fun `a JSON archive whose manifest declares a shape of the payload is refused`() =
        runTest {
            val path =
                writeArchive(
                    name = "json-with-a-payload-shape.zip",
                    payloadBytes = jsonBytesOf(payloadWithATask()),
                    encoding = BackupPayloadEncoding.JSON.wireName,
                    payloadSchemaVersion = BackupFormat.json_schema_version,
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: a JSON payload has no shape of its own")
            assertIs<BackupPayloadError.MalformedManifest>(restored.exceptionOrNull())
            assertTrue(
                targetDb.taskDao().listAllForUser(owner.value).isEmpty(),
                "a refused archive leaves the account alone",
            )
        }

    /**
     * An archive of a format version this build does not read is refused.
     *
     * The refusal names both versions: the one the archive carries and the one
     * this build reads, so that the person knows what the archive is and what
     * the app is.
     */
    @Test
    fun `an archive of a format version this build does not read is refused`() =
        runTest {
            val path =
                writeArchive(
                    name = "future-format.zip",
                    payloadBytes = BackupPayloadProtobuf.encode(payloadWithATask()),
                    encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                    payloadSchemaVersion = BackupFormat.protobuf_schema_version,
                    shape = ManifestShape(formatVersion = BackupFormat.FORMAT_VERSION + 1),
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: its format is from the future")
            val failure = assertIs<BackupPayloadError.UnsupportedFormatVersion>(restored.exceptionOrNull())
            assertEquals(BackupFormat.FORMAT_VERSION + 1, failure.version)
            assertEquals(BackupFormat.FORMAT_VERSION, failure.supported)
            assertTrue(
                targetDb.taskDao().listAllForUser(owner.value).isEmpty(),
                "a refused archive leaves the account alone",
            )
        }

    /**
     * An archive of a row schema version this build does not read is refused.
     */
    @Test
    fun `an archive of a row schema version this build does not read is refused`() =
        runTest {
            val path =
                writeArchive(
                    name = "future-rows.zip",
                    payloadBytes = BackupPayloadProtobuf.encode(payloadWithATask()),
                    encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                    payloadSchemaVersion = BackupFormat.protobuf_schema_version,
                    shape = ManifestShape(schemaVersion = BackupFormat.json_schema_version + 1),
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: its rows are from the future")
            val failure = assertIs<BackupPayloadError.UnsupportedSchemaVersion>(restored.exceptionOrNull())
            assertEquals(BackupFormat.json_schema_version + 1, failure.version)
            assertEquals(BackupFormat.json_schema_version, failure.supported)
            assertTrue(
                targetDb.taskDao().listAllForUser(owner.value).isEmpty(),
                "a refused archive leaves the account alone",
            )
        }

    /**
     * An archive of a row schema version that is too old is refused.
     */
    @Test
    fun `an archive of a row schema version that is too old is refused`() =
        runTest {
            val path =
                writeArchive(
                    name = "old-rows.zip",
                    payloadBytes = jsonBytesOf(payloadWithATask()),
                    encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                    payloadSchemaVersion = BackupFormat.protobuf_schema_version,
                    shape = ManifestShape(schemaVersion = BackupFormat.MIN_SUPPORTED_SCHEMA_VERSION - 1),
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: its rows are too old to read")
            val failure = assertIs<BackupPayloadError.SchemaTooOld>(restored.exceptionOrNull())
            assertEquals(BackupFormat.MIN_SUPPORTED_SCHEMA_VERSION - 1, failure.version)
            assertEquals(BackupFormat.MIN_SUPPORTED_SCHEMA_VERSION, failure.supported)
            assertTrue(
                targetDb.taskDao().listAllForUser(owner.value).isEmpty(),
                "a refused archive leaves the account alone",
            )
        }

    /**
     * An archive that says JSON and carries Protobuf is refused.
     *
     * The reader is routed by the manifest and never by the bytes, and the
     * refusal does not depend on which way round the lie goes.
     */
    @Test
    fun `an archive that says JSON and carries Protobuf is refused`() =
        runTest {
            val path =
                writeArchive(
                    name = "lying-json.zip",
                    payloadBytes = BackupPayloadProtobuf.encode(payloadWithATask()),
                    encoding = BackupPayloadEncoding.JSON.wireName,
                    payloadSchemaVersion = 0,
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: it says one thing and carries another")
            assertTrue(
                targetDb.taskDao().listAllForUser(owner.value).isEmpty(),
                "a refused archive leaves the account alone",
            )
        }

    // ─── the fixture ────────────────────────────────────────────────────────────

    /** A task of the account that is exported. */
    private fun task(id: String) =
        TaskEntity(
            id = id,
            title = "A task",
            description = null,
            projectId = null,
            dueDate = null,
            dueTime = null,
            startDate = null,
            startTime = null,
            endDate = null,
            endTime = null,
            accentColor = null,
            emoji = null,
            completedAt = null,
            archivedAt = null,
            createdAt = 1L,
            updatedAt = 1L,
            userId = owner.value,
        )

    /** The payload with one task in it. */
    private fun payloadWithATask() =
        BackupPayload(
            schemaVersion = BackupFormat.json_schema_version,
            tasks = listOf(TaskDto(id = "task-1", title = "A task", createdAt = 1L, updatedAt = 1L)),
        )

    /** The payload as the bytes of a JSON archive. */
    private fun jsonBytesOf(payload: BackupPayload): ByteArray =
        StableJson
            .encodeToString(BackupPayload.serializer(), payload)
            .encodeToByteArray()

    /** The exporter, writing the archives under test. */
    private fun exporter(db: FakeAppDatabase = sourceDb) =
        BackupExporter(
            taskDao = db.taskDao(),
            noteDao = db.noteDao(),
            projectDao = db.projectDao(),
            tagDao = db.tagDao(),
            reminderDao = db.reminderDao(),
            projectReminderDao = db.projectReminderDao(),
            checklistDao = db.checklistDao(),
            tagGroupDao = db.tagGroupDao(),
            projectTagGroupDao = db.projectInheritedTagGroupDao(),
            savedSearchDao = db.savedSearchDao(),
            timeEntryDao = db.timeEntryDao(),
            profileDao = db.profileDao(),
            attachmentDao = db.attachmentDao(),
            annotationDao = db.annotationDao(),
            agendaViewDao = db.agendaViewDao(),
            chatConversationDao = db.chatConversationDao(),
            chatMessageDao = db.chatMessageDao(),
            snapshot = FakeReadSnapshot(),
            codec = JvmBackupCodec(),
            clock = Clock.System,
            fs = fs,
            cursors = BackupCursorStore(fs = fs, dir = File(tempDir, "cursor").absolutePath),
            backupDir = tempDir.absolutePath,
        )

    /** The importer, writing into the empty target database. */
    private fun importer() =
        BackupImporter(
            log = Logger(loggerConfigInit(CommonWriter()), "backup-protobuf-archive"),
            taskDao = targetDb.taskDao(),
            noteDao = targetDb.noteDao(),
            projectDao = targetDb.projectDao(),
            tagDao = targetDb.tagDao(),
            reminderDao = targetDb.reminderDao(),
            projectReminderDao = targetDb.projectReminderDao(),
            checklistDao = targetDb.checklistDao(),
            tagGroupDao = targetDb.tagGroupDao(),
            projectTagGroupDao = targetDb.projectInheritedTagGroupDao(),
            savedSearchDao = targetDb.savedSearchDao(),
            timeEntryDao = targetDb.timeEntryDao(),
            profileDao = targetDb.profileDao(),
            agendaViewDao = targetDb.agendaViewDao(),
            attachmentDao = targetDb.attachmentDao(),
            annotationDao = targetDb.annotationDao(),
            chatConversationDao = targetDb.chatConversationDao(),
            chatMessageDao = targetDb.chatMessageDao(),
            attachmentStorage = AttachmentStorage(fs, File(tempDir, "attachments").absolutePath),
            codec = JvmBackupCodec(),
            createFileSource = JvmFileSourceFactory(),
            tasksSettings = settings,
            unitOfWork = FakeUnitOfWork(),
        )

    /** The manifest of the archive at [path]. */
    private suspend fun manifestOf(path: String): BackupManifest =
        StableJson.decodeFromString(
            BackupManifest.serializer(),
            JvmBackupCodec()
                .import(path, fs)
                .getOrThrow()
                .manifestBytes
                .decodeToString(),
        )

    /** The payload bytes of the archive at [path]. */
    private suspend fun payloadBytesOf(path: String): ByteArray =
        JvmBackupCodec().import(path, fs).getOrThrow().payloadBytes

    /**
     * An archive that says which encoding it is written in.
     *
     * The manifest is written by hand here, because the case under test is an
     * archive a real export would not write: an archive that lies about its
     * encoding, or that names a version nobody reads.
     */
    private suspend fun writeArchive(
        name: String,
        payloadBytes: ByteArray,
        encoding: String,
        payloadSchemaVersion: Int,
        checksum: String = BackupDomain.sha256Hex(payloadBytes),
        shape: ManifestShape = ManifestShape(),
    ): String {
        val manifest =
            """
            {"formatVersion":${shape.formatVersion},"appName":"${shape.appName}","appVersion":"test",
            "createdAtEpochMillis":1,"userIdHash":"hash","schemaVersion":${shape.schemaVersion},
            "entityCounts":${shape.entityCounts},"payloadChecksum":"$checksum",
            "payloadEncoding":"$encoding","payloadSchemaVersion":$payloadSchemaVersion}
            """.trimIndent()
        val path = File(tempDir, name).absolutePath
        JvmBackupCodec()
            .export(manifest.encodeToByteArray(), payloadBytes, emptyList(), path, fs)
            .getOrThrow()
        return path
    }

    /**
     * An archive whose manifest is written as the bytes under test.
     *
     * The manifest is the first thing the reader reads, and the case under
     * test is a manifest that is not a manifest at all — so the bytes of it
     * are the input, not a set of fields.
     */
    private suspend fun writeArchiveWithManifest(
        name: String,
        manifestBytes: ByteArray,
        payloadBytes: ByteArray,
    ): String {
        val path = File(tempDir, name).absolutePath
        JvmBackupCodec()
            .export(manifestBytes, payloadBytes, emptyList(), path, fs)
            .getOrThrow()
        return path
    }

    /**
     * The shape of the manifest of an archive the test writes by hand.
     *
     * The manifest is a thing of its own, and the fields that say which
     * application wrote it and which versions it speaks are fields of the
     * manifest — so they travel together instead of as a list of arguments
     * nobody can read in the right order.
     */
    private data class ManifestShape(
        val formatVersion: Int = BackupFormat.FORMAT_VERSION,
        val schemaVersion: Int = BackupFormat.json_schema_version,
        val appName: String = BackupFormat.APP_NAME,
        val entityCounts: String = ONE_TASK,
    )

    /**
     * An archive of the kind every archive was before the Protobuf payload
     * existed: its manifest names no encoding at all.
     */
    private suspend fun writeLegacyArchive(
        name: String,
        payloadBytes: ByteArray,
        formatVersion: Int = BackupFormat.FORMAT_VERSION,
        schemaVersion: Int = BackupFormat.json_schema_version,
        appName: String = BackupFormat.APP_NAME,
        entityCounts: String = ONE_TASK,
    ): String {
        val manifest =
            """
            {"formatVersion":$formatVersion,"appName":"$appName","appVersion":"test",
            "createdAtEpochMillis":1,"userIdHash":"hash","schemaVersion":$schemaVersion,
            "entityCounts":$entityCounts,"payloadChecksum":"${BackupDomain.sha256Hex(payloadBytes)}"}
            """.trimIndent()
        val path = File(tempDir, name).absolutePath
        JvmBackupCodec()
            .export(manifest.encodeToByteArray(), payloadBytes, emptyList(), path, fs)
            .getOrThrow()
        return path
    }

    private companion object {
        /**
         * The counts of an archive that carries one task.
         *
         * The manifest counts the rows of the payload, and the restore refuses
         * an archive whose counts and rows do not agree — so a fixture that
         * says it carries no rows at all and carries a task is refused before
         * the case under test is even reached.
         */
        const val ONE_TASK = """{"tasks":1}"""
    }
}
