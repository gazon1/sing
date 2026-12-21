package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The encoding of the payload stays inside the format layer.
 *
 * ## What is at stake
 *
 * The payload is written in a binary format that has its own version, its own
 * schema and its own library. That is a fact of the archive, and it belongs to
 * the layer that reads and writes archives.
 *
 * The moment a screen or a use case knows how the payload is encoded, the
 * format stops being a thing the app can change: the version of the wire
 * format has to be raised in every place that mentions it, and a caller that
 * asks "is the payload protobuf?" is a caller that has to know what happens
 * when the answer is no.
 *
 * ## What this test holds
 *
 * Outside the format layer there is:
 *
 * - no reference to the wire library;
 * - no reference to a generated Protobuf message;
 * - no reference to the version of the payload schema.
 *
 * The scan reads the sources with their comments stripped: a file that
 * *mentions* Protobuf in prose is fine — a file that *uses* it is not.
 */
@Tag("fast")
class BackupEncodingBoundaryTest {
    @Test
    fun `the encoding of the payload does not leave the format layer`() {
        val offenders =
            SourceScan.productionSources
                .filterNot { it.file.isInsideTheFormatLayer() }
                .flatMap { source ->
                    RULES.flatMap { rule ->
                        Regex(rule.pattern)
                            .findAll(source.text)
                            .map { match ->
                                val line = source.text.take(match.range.first).count { it == '\n' } + 1
                                "${source.file.name}:$line — ${rule.why}: ${match.value}"
                            }
                    }
                }.distinct()
                .sorted()

        assertTrue(
            offenders.isEmpty(),
            offenders.joinToString("\n") +
                "\n\nThe payload's encoding is a fact about the archive, and the archive is a " +
                "thing of the format layer. A screen or a use case that knows how the payload is " +
                "written cannot be changed without the format changing under it — and the version " +
                "of the wire format has to be raised in every place that mentions it.",
        )
    }

    /**
     * The scan finds the reference; the report says what it is.
     *
     * A gate that cannot report what it found is a gate nobody trusts, and a
     * gate that reports green over a broken scan is worse than no gate.
     */
    @Test
    fun `the scan finds a reference outside the format layer`() {
        val body = "import com.squareup.wire.Wire"
        val found =
            RULES.flatMap { rule ->
                Regex(rule.pattern).findAll(body).map { it.value }.toList()
            }

        assertTrue(
            found.isNotEmpty(),
            "the scan did not find the wire library in a body that uses it — the pattern the gate " +
                "is built on does not match what it is meant to match",
        )
    }

    /** Whether the file is part of the format layer of the backup. */
    private fun File.isInsideTheFormatLayer(): Boolean = path.replace(File.separatorChar, '/').contains("/core/backup/")

    /** A thing that may not be used outside the format layer, and why. */
    private class Rule(val pattern: String, val why: String)

    private companion object {
        /**
         * The wire library, the generated messages and the version of the
         * payload schema: the three ways the encoding of the payload can be
         * known outside the format layer.
         */
        val RULES =
            listOf(
                Rule(
                    pattern = """com\.squareup\.wire""",
                    why = "the wire library is the format's own",
                ),
                Rule(
                    pattern = """\b[A-Z]\w*Proto\b""",
                    why = "a generated Protobuf message is the format's own",
                ),
                Rule(
                    pattern = """BackupFormat\.protobuf_schema_version""",
                    why = "the version of the payload schema belongs to the format layer",
                ),
            )
    }
}
