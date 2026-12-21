package com.singularity.todo.core.backup

import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * The encoding as the archive says it: the word in `manifest.json`.
 *
 * The word on the wire stays the word the archives carry — `json` and
 * `protobuf` — while the code that reads it gets an enum. The reader is
 * routed by that word, and a word that was never checked is a routing that
 * nobody looked at: every place that asks which encoding an archive is in
 * asks it of a type that has two answers and no other.
 *
 * An encoding nobody knows is not an encoding. The refusal carries the word
 * that was read, so the person is told what the archive asked for.
 */
internal object BackupPayloadEncodingSerializer : KSerializer<BackupPayloadEncoding> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor(
            "com.singularity.todo.core.backup.BackupPayloadEncoding",
            PrimitiveKind.STRING,
        )

    override fun serialize(
        encoder: Encoder,
        value: BackupPayloadEncoding,
    ) {
        encoder.encodeString(value.wireName)
    }

    override fun deserialize(decoder: Decoder): BackupPayloadEncoding {
        val wireName = decoder.decodeString()
        return BackupPayloadEncoding.fromWireName(wireName)
            ?: throw BackupPayloadError.UnknownPayloadEncoding(wireName)
    }
}
