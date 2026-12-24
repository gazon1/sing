package com.singularity.todo.core.backup

import com.singularity.todo.core.serialization.StableJson

/**
 * The payload of an archive, read the way the manifest says it is written.
 *
 * ## Why the manifest decides
 *
 * The encoding is a fact about the archive, not a guess about the bytes: an
 * archive that says "protobuf" is read as Protobuf, and an archive that says
 * nothing is a legacy JSON payload. The reader never looks at the bytes to
 * decide — an archive that says one thing and is another does not hold
 * together, and it is refused rather than read as one of the two.
 *
 * ## Why it is here and not in the importer
 *
 * The routing is a question about the archive, and it is answered before the
 * importer writes anything. Answering it here keeps the importer about the
 * restore, and it lets the answer be asked on its own.
 *
 * ## Why the JSON reader stays
 *
 * New archives are written in Protobuf, but the JSON reader is what reads the
 * archives that were written before that move, and an archive made by another
 * build of the app comes as JSON too. It lives as long as those archives are
 * readable — as long as [BackupFormat.MIN_SUPPORTED_SCHEMA_VERSION] still
 * covers the version they were written in. Taking it away is a decision of its
 * own, with its own reasons and its own note; it is not something that follows
 * from writing new archives in Protobuf.
 */
internal object BackupPayloadReader {
    private val json = StableJson

    /** The payload of the archive, as the manifest says it is written. */
    fun decode(
        manifest: BackupManifest,
        payloadBytes: ByteArray,
    ): BackupPayload {
        if (manifest.payloadKind != "full") {
            throw BackupPayloadError.MalformedManifest("the archive does not contain a full snapshot")
        }
        val payload =
            when (manifest.payloadEncoding) {
                BackupPayloadEncoding.JSON -> decodeJsonPayload(manifest, payloadBytes)
                BackupPayloadEncoding.PROTOBUF -> decodeProtobufPayload(manifest, payloadBytes)
            }
        requireSameRowShape(manifest, payload)
        return migrateBase(manifest, payload, payloadBytes)
    }

    /** The authenticated base manifest determines the encoding of every frame in its chain. */
    fun decodeDelta(
        manifest: BackupManifest,
        bytes: ByteArray,
    ): BackupPayload {
        val delta =
            if (manifest.payloadEncoding == BackupPayloadEncoding.PROTOBUF &&
                manifest.payloadSchemaVersion > BackupFormat.LEGACY_PROTOBUF_SCHEMA_VERSION
            ) {
                // The delta is a Protobuf payload, and it is migrated exactly
                // like a Protobuf base is: the same chain, on the same
                // content. A delta that was written by an older build carries
                // rows of an older shape, and the chain is what takes them to
                // this build's shape. Skipping it here is what left an old
                // delta applied to a migrated base — rows of two shapes in one
                // account.
                BackupPayloadProtobuf.decodeDelta(bytes, manifest.payloadSchemaVersion)
            } else {
                decodeJsonDelta(bytes)
            }
        requireSameRowShape(manifest, delta)
        return migratePayload(delta.payload, canonicalJson(delta.payload))
    }

    /**
     * The chain is one shape.
     *
     * The manifest names the shape of the rows the archive carries, and every
     * frame of the chain carries rows of that shape: the base, and every
     * change that follows it. A change of another shape is a change of
     * another archive — one that was written by another build, or one that
     * was assembled by hand — and applying it to this archive is a restore
     * that mixes two accounts: the rows of one shape on top of the rows of
     * another.
     *
     * The version is not guessed and not fixed up. The reader cannot know
     * which of the two numbers is the right one, and a reader that picked one
     * would restore the rows of an archive it cannot describe. So the two
     * numbers are compared, and an archive whose change disagrees with its
     * manifest is refused — by the version it names, before the migration and
     * before a single row of it is written.
     *
     * The change has to agree with itself as well: the shape it names and the
     * shape its rows carry are one fact said twice, and a change whose two
     * numbers differ does not hold together either.
     */
    private fun requireSameRowShape(
        manifest: BackupManifest,
        delta: BackupDelta,
    ) {
        if (manifest.schemaVersion != delta.schemaVersion) {
            throw BackupPayloadError.SchemaVersionMismatch(manifest.schemaVersion, delta.schemaVersion)
        }
        if (delta.schemaVersion != delta.payload.schemaVersion) {
            throw BackupPayloadError.SchemaVersionMismatch(delta.schemaVersion, delta.payload.schemaVersion)
        }
    }

    /**
     * The payload of a Protobuf archive, migrated like every other payload.
     *
     * The bytes of a Protobuf payload are not a document the migration chain
     * can walk — the chain is a chain of changes to a JSON document — so the
     * content the chain works on is the decoded payload, written as JSON. The
     * rows are the rows the chain is about, and how they were written is not
     * the chain's business: a JSON payload and a Protobuf payload that hold
     * the same rows come out of the chain the same.
     */
    private fun migrateBase(
        manifest: BackupManifest,
        payload: BackupPayload,
        payloadBytes: ByteArray,
    ): BackupPayload =
        migratePayload(
            payload,
            when (manifest.payloadEncoding) {
                // A JSON payload is already the document the chain walks: the
                // bytes it came in are the bytes the chain reads.
                BackupPayloadEncoding.JSON -> payloadBytes

                BackupPayloadEncoding.PROTOBUF -> canonicalJson(payload)
            },
        )

    /**
     * The payload's content, as the migration chain reads it.
     *
     * The content is the decoded payload — the rows — and not the bytes it
     * arrived in: two archives that hold the same rows are the same payload,
     * and a migration that depends on how they were written is a migration
     * that says one thing about a JSON payload and another about a Protobuf
     * one.
     */
    private fun canonicalJson(payload: BackupPayload): ByteArray =
        json.encodeToString(BackupPayload.serializer(), payload).encodeToByteArray()

    private fun decodeJsonDelta(bytes: ByteArray): BackupDelta =
        try {
            json.decodeFromString<BackupDelta>(bytes.decodeToString())
        } catch (failure: IllegalArgumentException) {
            throw BackupPayloadError.MalformedPayload("the delta is not a JSON payload", failure)
        }

    /**
     * The manifest and the payload have to say the same thing about the rows.
     *
     * The manifest names the shape of the rows the archive carries, and the
     * payload names the shape of the rows it carries: the same number, in the
     * same numbering system — the shape of a row, and not the shape of the
     * wire (that one is `payloadSchemaVersion`, and it is checked against the
     * wire format on its own). A JSON payload says it in its own header, a
     * Protobuf payload says it in `schema_version`, and both of them say the
     * number the manifest says.
     *
     * An archive whose two numbers differ does not hold together: one of them
     * describes rows the other one does not describe, and reading it anyway
     * would restore rows whose shape nobody can name. So it is refused — and
     * it is refused before the rows are migrated and before a single row of it
     * is written, so the account is left exactly as it was found.
     *
     * Neither number is taken on trust and neither is fixed up: which of the
     * two is right is not something the reader can know, and a reader that
     * picked one would restore the rows of an archive it cannot describe.
     *
     * The check is here and not in the two branches above, because it is the
     * same check for both of them: the two encodings say the same fact in two
     * vocabularies, and a check that each of them had its own would be a
     * check that could be had by one and forgotten by the other.
     */
    private fun requireSameRowShape(
        manifest: BackupManifest,
        payload: BackupPayload,
    ) {
        if (manifest.schemaVersion != payload.schemaVersion) {
            throw BackupPayloadError.SchemaVersionMismatch(
                manifest.schemaVersion,
                payload.schemaVersion,
            )
        }
    }

    /**
     * The payload of a legacy archive: JSON, in the shape the manifest says.
     *
     * The shape of a JSON payload is the manifest's own schemaVersion — there
     * is no second number for it. A manifest that declares one and disagrees
     * with the other is an archive that does not hold together.
     */
    private fun decodeJsonPayload(
        manifest: BackupManifest,
        payloadBytes: ByteArray,
    ): BackupPayload {
        requireJsonShape(manifest)
        return try {
            json.decodeFromString(
                BackupPayload.serializer(),
                payloadBytes.decodeToString(),
            )
        } catch (failure: IllegalArgumentException) {
            // The bytes are not the payload the manifest names. The refusal
            // says so in the payload's own words, and not in the words of the
            // JSON library: a person is told that the archive is damaged, and
            // a report groups the failure under the backup's own code.
            //
            // `SerializationException` is an `IllegalArgumentException`, so
            // this one catch holds the failure of the JSON library as well.
            throw BackupPayloadError.MalformedPayload(
                "the payload is not a JSON payload",
                failure,
            )
        }
    }

    /**
     * The shape of a JSON payload is the manifest's own schemaVersion.
     *
     * There is no second number for it: the version of the payload's schema is
     * the version of the rows, and the manifest already says it. A manifest
     * that declares a second one is an archive that does not hold together —
     * either it says a shape the manifest does not, or it says a shape at all
     * where there is none to say — and it is refused before a byte of the
     * payload is looked at.
     */
    private fun requireJsonShape(manifest: BackupManifest) {
        if (manifest.payloadSchemaVersion != 0) {
            throw BackupPayloadError.MalformedManifest(
                "the manifest says the payload is of shape ${manifest.payloadSchemaVersion}, " +
                    "and a JSON payload has no shape of its own: its shape is the manifest's " +
                    "schemaVersion (${manifest.schemaVersion})",
            )
        }
    }

    /**
     * The payload of a Protobuf archive.
     *
     * The manifest names the version of the wire format the payload is in,
     * and a version this build does not read is refused before a byte of it
     * is looked at: the rows it holds may mean something this build does not
     * know, and reading them as if they meant what this build knows would
     * restore a lie.
     */
    private fun decodeProtobufPayload(
        manifest: BackupManifest,
        payloadBytes: ByteArray,
    ): BackupPayload {
        if (manifest.payloadSchemaVersion !in
            BackupFormat.LEGACY_PROTOBUF_SCHEMA_VERSION..BackupFormat.protobuf_schema_version
        ) {
            throw BackupPayloadError.UnsupportedPayloadSchemaVersion(
                manifest.payloadSchemaVersion,
                BackupFormat.protobuf_schema_version,
            )
        }
        return BackupPayloadProtobuf.decode(payloadBytes, manifest.payloadSchemaVersion)
    }
}
