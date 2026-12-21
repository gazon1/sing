package com.singularity.todo.core.process

import java.io.ByteArrayOutputStream
import java.io.OutputStream

/** An output sink that keeps draining after its storage limit is reached. */
class ProcessOutputBuffer(private val limit: Int = Int.MAX_VALUE) : OutputStream() {
    private val bytes = ByteArrayOutputStream()
    private var dropped = 0L

    init {
        require(limit >= 0)
    }

    @Synchronized
    override fun write(value: Int) {
        if (bytes.size() < limit) bytes.write(value) else dropped++
    }

    @Synchronized
    override fun write(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ) {
        val kept = minOf(length, limit - bytes.size())
        bytes.write(buffer, offset, kept)
        dropped += length - kept
    }

    @Synchronized
    fun truncationNotice(): String? =
        if (dropped > 0) "output truncated: $dropped more bytes (limit is $limit bytes)" else null

    @Synchronized
    fun text(includeNotice: Boolean = true): String =
        buildString {
            append(bytes.toString(Charsets.UTF_8))
            if (includeNotice) truncationNotice()?.let { append("\n… $it …\n") }
        }
}
