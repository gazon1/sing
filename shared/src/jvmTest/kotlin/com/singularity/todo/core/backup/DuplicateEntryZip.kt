package com.singularity.todo.core.backup

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A zip that carries one name twice.
 *
 * ## Why the archive is written by hand
 *
 * `ZipOutputStream` refuses a name that is already in the archive, so the
 * archive under test cannot be written the way an archive is written. It is
 * written with a filler name of the same length instead, and the filler is
 * rewritten to the name afterwards: a zip holds the name of an entry twice —
 * in its local header and in its central directory — and both are the same
 * length, so the rewrite leaves the archive well formed. What a reader then
 * sees is two entries under one name, which is the case under test.
 *
 * The filler is a name no entry of the archive carries, so the rewrite touches
 * the filler and nothing else.
 */
internal fun zipWithRepeatedEntry(
    name: String,
    contents: List<ByteArray>,
    others: List<Pair<String, ByteArray>> = emptyList(),
): ByteArray {
    val filler = fillerNameOf(name)
    val bytes = ByteArrayOutputStream()
    ZipOutputStream(bytes).use { zos ->
        for ((otherName, otherBytes) in others) {
            zos.putNextEntry(ZipEntry(otherName))
            zos.write(otherBytes)
            zos.closeEntry()
        }
        contents.forEachIndexed { index, content ->
            zos.putNextEntry(ZipEntry(if (index == 0) name else filler))
            zos.write(content)
            zos.closeEntry()
        }
    }
    return bytes.toByteArray().replaceEvery(filler.encodeToByteArray(), name.encodeToByteArray())
}

/**
 * A name of the same length as [name] and not equal to it.
 *
 * The last letter is what changes: the filler has to be as long as the name
 * it stands in for, because a zip holds the length of a name next to the name
 * itself.
 */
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
