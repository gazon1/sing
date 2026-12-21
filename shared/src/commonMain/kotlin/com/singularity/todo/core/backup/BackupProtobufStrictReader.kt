package com.singularity.todo.core.backup

import com.squareup.wire.ProtoReader
import okio.BufferedSource

/**
 * A reader of a Protobuf payload that refuses a field it cannot read.
 *
 * ## Why the reader is strict
 *
 * The wire library drops a field it does not know and reads the rest of the
 * message as if that field had never been there. That is a loss with no word:
 * the payload is read, the rows come back, and the field that was in the
 * archive is not in the rows — and the next export does not carry it either.
 * The version of the payload's schema does not close that hole: the version
 * says which schema the payload is written in, and an archive may carry a
 * field that is not in that schema at all.
 *
 * So this reader does not drop anything. Wire asks the reader what to do with
 * a field it does not know, and this reader answers: refuse the payload. The
 * refusal happens while the bytes are read — before the payload is turned
 * into rows, and long before a row is written.
 *
 * ## Why this covers the nested rows
 *
 * The rows are read by the same reader: a row inside the payload is read by
 * the reader that reads the payload, so a field this build does not know is
 * refused there too — in a row, in a second row of the same kind, and in the
 * removals. There is no path around it.
 */
internal class BackupProtobufStrictReader(source: BufferedSource) : ProtoReader(source) {
    /**
     * A field this build cannot read.
     *
     * Wire asks this for a field number that is not in the schema, and for a
     * field that is in the schema but is written in a way this build cannot
     * read. Both are a field this build cannot read, and both are refused the
     * same way: the payload is not the payload this build reads, and reading
     * it anyway would restore rows that are missing a part of themselves.
     */
    override fun readUnknownField(tag: Int): Nothing = throw BackupPayloadError.UnknownProtobufField(tag)
}
