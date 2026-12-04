package com.singularity.todo.dependencyusage

import org.junit.jupiter.api.Tag
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The comparison, over a tree small enough to read.
 *
 * The tree is synthetic on purpose: the real one is measured by the gate, and
 * a test that measures the real one would only tell a person that the gate
 * still says what it said yesterday. What a test can hold is the shape of the
 * verdict — a dependency nothing imports is a finding, one the code imports is
 * not, and a scan that measured nothing is a failure rather than a pass.
 */
@Tag("fast")
class DependencyUsageAnalyzerTest {
    private val unusedSource = "package demo\n\nclass Unrelated\n"
    private val usedSource = "package demo\n\nimport com.example.Thing\n\nclass Uses\n"

    @Test
    fun a_dependency_nothing_imports_is_a_finding() {
        val root = tree(unusedSource)
        val report = analyze(root)
        assertEquals(Report.FINDINGS, report.exitCode, report.errors.toString())
        assertTrue(
            report.errors.any { it.contains("com.example:unused") },
            "the finding is not in the report: ${report.errors}",
        )
    }

    @Test
    fun a_dependency_the_code_imports_is_not_a_finding() {
        val root = tree(usedSource)
        val report = analyze(root)
        assertEquals(Report.OK, report.exitCode, report.errors.toString())
    }

    @Test
    fun a_scan_that_measured_nothing_is_a_failure_and_not_a_pass() {
        val root = tree(unusedSource)
        val report =
            DependencyUsageAnalyzer.analyze(
                root,
                root.resolve("artifacts/empty.tsv").also { it.parentFile.mkdirs() },
                quiet = true,
            )
        assertEquals(Report.COULD_NOT_MEASURE, report.exitCode)
    }

    @Test
    fun the_shipped_allowlist_matches_its_ceiling() {
        val allowlist = GateData.allowlist(repoRoot())
        assertNotNull(allowlist.ceiling, "the ceiling is what makes the list a ratchet")
        assertEquals(allowlist.ceiling, allowlist.entries.size)
        assertTrue(allowlist.entries.isNotEmpty(), "an empty allowlist with a ceiling of 0 is a gate that hides")
    }

    @Test
    fun comments_and_blanks_are_not_allowlist_entries() {
        val root = tree(unusedSource)
        root.resolve("scripts/dependency-usage-allowlist.txt").writeText("# a comment\n\ncom.example:one  # trailing\n")
        val allowlist = GateData.allowlist(root)
        assertEquals(setOf("com.example:one"), allowlist.entries)
    }

    /** The verdict over a tree whose only artifact is the unused library. */
    private fun analyze(root: File): Report {
        val artifact = root.resolve("artifacts/unused.jar")
        artifact.parentFile.mkdirs()
        ZipOutputStream(artifact.outputStream()).use { archive ->
            archive.putNextEntry(ZipEntry("com/example/Unused.class"))
            archive.write("x".toByteArray())
            archive.closeEntry()
        }
        // The scan floor: a run that resolved almost nothing is a failed
        // measurement, so the manifest carries the artifact often enough.
        val manifest = root.resolve("artifacts/resolved.tsv")
        manifest.writeText(
            List(DependencyUsageAnalyzer.MIN_ARTEFACTS) {
                "commonMain\tcom.example:unused\t${artifact.absolutePath}"
            }.joinToString("\n"),
        )
        return DependencyUsageAnalyzer.analyze(root, manifest, quiet = false)
    }

    /** A synthetic tree: one declared dependency, one source file, one allowlist. */
    private fun tree(source: String): File {
        val root = Files.createTempDirectory("dependency-usage").toFile()
        root.resolve("scripts").mkdirs()
        root.resolve("gradle").mkdirs()
        root.resolve("shared/src/commonMain/kotlin").mkdirs()
        root.resolve("shared/build.gradle.kts").writeText("dependencies { implementation(libs.unused.lib) }\n")
        root.resolve("gradle/libs.versions.toml").writeText(
            "[libraries]\nunused-lib = { module = \"com.example:unused\", version = \"1.0\" }\n",
        )
        root.resolve("shared/src/commonMain/kotlin/Demo.kt").writeText(source)
        root.resolve("scripts/dependency-usage-allowlist.txt").writeText("")
        root.resolve("scripts/dependency-usage-allowlist.ceiling").writeText("0\n")
        root.resolve("scripts/dependency-usage-known-used.txt").writeText("")
        return root
    }

    /** The root of the worktree. */
    private fun repoRoot(): File =
        File(System.getProperty("repoRoot") ?: error("repoRoot is not set — see the module build script"))
}
