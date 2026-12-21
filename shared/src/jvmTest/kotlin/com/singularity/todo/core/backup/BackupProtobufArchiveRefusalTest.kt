package com.singularity.todo.core.backup

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The archives this build must refuse are refused before anything is written.
 *
 * An archive can be wrong in several ways at once: it can lie about its
 * encoding, carry a version nobody reads, count rows it does not hold, or
 * promise a shape of the rows its payload does not have. Every one of them is
 * a refusal, and every refusal happens before the first row is written - the
 * account is left exactly as it was.
 */
@Tag("fast")
class BackupProtobufArchiveRefusalTest : BackupProtobufArchiveFixture() {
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
     * A Protobuf archive whose manifest does not match the version of its
     * rows is refused.
     *
     * The manifest says what shape the rows of the archive are, and the
     * payload says the same thing in its own header. The two are the same
     * number in the same numbering system — the shape of a row — and an
     * archive whose two numbers differ is an archive that does not hold
     * together: one of them describes rows the other one does not.
     *
     * The refusal happens before a single row of it is written, and it says
     * which of the two numbers is which, so that the person is told what the
     * archive claims to be and not only that the import failed.
     */
    @Test
    fun `a Protobuf archive whose manifest does not match the version of its rows is refused`() =
        runTest {
            val path =
                writeArchive(
                    name = "lying-version.zip",
                    payloadBytes = BackupPayloadProtobuf.encode(payloadWithATask()),
                    encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                    payloadSchemaVersion = BackupFormat.protobuf_schema_version,
                    shape = ManifestShape(schemaVersion = BackupFormat.json_schema_version - 1),
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: its manifest does not match its rows")
            val failure = assertIs<BackupPayloadError.SchemaVersionMismatch>(restored.exceptionOrNull())
            assertEquals(BackupFormat.json_schema_version - 1, failure.manifestVersion)
            assertEquals(BackupFormat.json_schema_version, failure.payloadVersion)
            assertTrue(
                targetDb.taskDao().listAllForUser(owner.value).isEmpty(),
                "a refused archive leaves the account alone",
            )
        }

    /**
     * A JSON archive whose manifest does not match the version of its rows is
     * refused.
     *
     * The check is the same one the Protobuf archive gets: the two encodings
     * say the same fact in two vocabularies, and the fact is the shape of the
     * rows. A JSON payload says it in its own header, and a manifest that
     * names another shape is a manifest that does not describe the archive it
     * is the manifest of.
     */
    @Test
    fun `a JSON archive whose manifest does not match the version of its rows is refused`() =
        runTest {
            val path =
                writeArchive(
                    name = "lying-json-version.zip",
                    payloadBytes = jsonBytesOf(payloadWithATask()),
                    encoding = BackupPayloadEncoding.JSON.wireName,
                    payloadSchemaVersion = 0,
                    shape = ManifestShape(schemaVersion = BackupFormat.json_schema_version - 1),
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: its manifest does not match its rows")
            val failure = assertIs<BackupPayloadError.SchemaVersionMismatch>(restored.exceptionOrNull())
            assertEquals(BackupFormat.json_schema_version - 1, failure.manifestVersion)
            assertEquals(BackupFormat.json_schema_version, failure.payloadVersion)
            assertTrue(
                targetDb.taskDao().listAllForUser(owner.value).isEmpty(),
                "a refused archive leaves the account alone",
            )
        }

    /**
     * The other way round is refused too: a manifest that claims a newer
     * shape than the rows it carries.
     *
     * Which of the two numbers is the right one is not something the reader
     * can know, and a reader that picked one would restore the rows of an
     * archive it cannot describe. So neither is taken on trust: the archive is
     * refused, whichever way round the disagreement goes.
     */
    @Test
    fun `an archive whose manifest claims a newer shape than its rows is refused`() =
        runTest {
            val path =
                writeArchive(
                    name = "lying-json-version-up.zip",
                    payloadBytes =
                        jsonBytesOf(
                            payloadWithATask().copy(
                                schemaVersion =
                                    BackupFormat.json_schema_version - 1,
                            ),
                        ),
                    encoding = BackupPayloadEncoding.JSON.wireName,
                    payloadSchemaVersion = 0,
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: its manifest does not match its rows")
            val failure = assertIs<BackupPayloadError.SchemaVersionMismatch>(restored.exceptionOrNull())
            assertEquals(BackupFormat.json_schema_version, failure.manifestVersion)
            assertEquals(BackupFormat.json_schema_version - 1, failure.payloadVersion)
            assertTrue(
                targetDb.taskDao().listAllForUser(owner.value).isEmpty(),
                "a refused archive leaves the account alone",
            )
        }

    /**
     * A legacy archive whose manifest and rows agree is restored.
     *
     * The archives written before the Protobuf payload existed carry the shape
     * of their rows in two places, and the two say the same thing: the shape
     * of the rows as they were written. The check does not refuse an archive
     * for being old — it refuses an archive whose two numbers disagree, and
     * the old ones agree.
     */
    @Test
    fun `a legacy archive whose manifest and rows agree is restored`() =
        runTest {
            val payload = payloadWithATask().copy(schemaVersion = 1)
            val path =
                writeLegacyArchive(
                    name = "old-and-consistent.zip",
                    payloadBytes = jsonBytesOf(payload),
                    schemaVersion = 1,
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

    /**
     * An archive whose payload carries a field this build does not know is
     * refused, and the account is left alone.
     *
     * The wire library would drop such a field and read the rest of the
     * payload as if it had never been there: the task would come back, and
     * the field that was in the archive would not be in it — and the next
     * export would not carry it either. Nobody would be told, so the archive
     * is refused while its payload is read, before the first row of it is
     * written.
     */
    @Test
    fun `an archive whose payload carries a field this build does not know is refused`() =
        runTest {
            val path =
                writeArchive(
                    name = "unknown-field.zip",
                    payloadBytes =
                        BackupPayloadProtobuf.encode(payloadWithATask()) +
                            unknownFieldBytes(number = 999, value = 1),
                    encoding = BackupPayloadEncoding.PROTOBUF.wireName,
                    payloadSchemaVersion = BackupFormat.protobuf_schema_version,
                )

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))

            assertTrue(restored.isFailure, "the archive must be refused: it carries a field this build cannot read")
            val failure = assertIs<BackupPayloadError.UnknownProtobufField>(restored.exceptionOrNull())
            assertEquals(999, failure.fieldNumber)
            assertTrue(
                targetDb.taskDao().listAllForUser(owner.value).isEmpty(),
                "a refused archive leaves the account alone",
            )
        }
}

/**
 * The bytes of a field this build does not know: field [number], as a varint.
 *
 * The tag is the field number shifted left by three bits (the wire type
 * follows it) and the value is one, so the field is a varint of one.
 */
private fun unknownFieldBytes(
    number: Int,
    value: Long,
): ByteArray {
    val tag = number.toLong() shl 3
    val bytes = mutableListOf<Byte>()
    var rest = tag
    while (rest and 0x7FL != 0L) {
        bytes += ((rest and 0x7FL).toInt() or 0x80).toByte()
        rest = rest shr 7
    }
    bytes += rest.toInt().toByte()
    bytes += value.toInt().toByte()
    return bytes.toByteArray()
}
