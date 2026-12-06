package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Every overlay variant the production code writes, checked against the source itself.
 *
 * ## Why the source and not a list
 *
 * The list of variant ids lives in a test, and a test's list is only as good
 * as the day it was written: a new payload-bearing variant that nobody added
 * to the list is a variant nobody checks. This test reads the code instead —
 * every `OverlayVariant(id = "…")` in the production sources — so a variant
 * that is written is a variant that is judged, whether or not a list knows
 * about it.
 *
 * ## The three rules
 *
 * - **The id names the hierarchy that owns it.** The namespace is the feature
 *   the file lives in: a variant written in `feature/tags` is
 *   `tags/…`. Two hierarchies must never answer to the same word, and the
 *   prefix is what keeps them apart.
 * - **An id belongs to one file.** The saved entry carries no hierarchy of
 *   its own, so two files writing one id would read each other's entries.
 *   One id *may* be written more than once in the same file — the same
 *   variant, written from two branches — and that is not a collision.
 * - **Every variant is both written and read.** An id that is written but
 *   never decoded is an overlay that can be saved and never comes back.
 */
@Tag("fast")
class OverlayVariantSourceTest {
    /**
     * Every id the production code writes, with the file that writes it.
     */
    private data class Written(val id: String, val file: String, val text: String)

    private val written: List<Written> by lazy {
        val literal = Regex("OverlayVariant\\(\\s*id\\s*=\\s*\"([^\"]+)\"")
        SourceScan.productionSources.flatMap { source ->
            literal
                .findAll(source.text)
                .map { Written(it.groupValues[1], source.file.path, source.text) }
                .toList()
        }
    }

    /**
     * The feature a file belongs to — the segment under `feature/`.
     *
     * Null when the file is not under `feature/`: a codec written outside a
     * feature has no namespace to name its variants after.
     */
    private fun featureOf(file: String): String? {
        val normalized = file.replace(File.separatorChar, '/')
        val marker = "/feature/"
        val start = normalized.indexOf(marker)
        if (start < 0) return null
        val rest = normalized.substring(start + marker.length)
        val end = rest.indexOf('/')
        return if (end < 0) null else rest.substring(0, end)
    }

    @Test
    fun `the production code writes overlay variants at all`() {
        assertTrue(written.isNotEmpty(), "no overlay variant id was found in the production sources")
    }

    @Test
    fun `every variant id names the feature that writes it`() {
        written.forEach { variant ->
            val feature = featureOf(variant.file)
            assertTrue(feature != null, "${variant.id} is written in ${variant.file}, which is not under feature/")
            assertTrue(
                variant.id.startsWith("$feature/"),
                "${variant.id} does not name the feature it belongs to ($feature)",
            )
        }
    }

    @Test
    fun `an overlay variant id belongs to one file`() {
        val owners = written.groupBy { it.id }.mapValues { (_, sites) -> sites.map { it.file }.toSet() }

        val shared = owners.filterValues { files -> files.size > 1 }
        assertTrue(
            shared.isEmpty(),
            "two files write the same overlay variant id: " +
                shared.entries.joinToString("\n") { (id, files) -> "  - $id in ${files.joinToString()}" },
        )
    }

    @Test
    fun `every variant id is both written and read`() {
        owners().forEach { (id, file) ->
            val text = written.first { it.id == id && it.file == file }.text
            val occurrences = Regex(Regex.escape("\"$id\"")).findAll(text).count()
            val writes = written.count { it.id == id && it.file == file }
            assertTrue(
                occurrences - writes >= 1,
                "$id is written but never read: it is saved and never comes back",
            )
        }
    }

    /**
     * Every id with the file that owns it.
     *
     * One id may be written from several branches of the same file, so the
     * owner is the file, not the write site.
     */
    private fun owners(): Map<String, String> = written.groupBy { it.id }.mapValues { (_, sites) -> sites.first().file }
}
