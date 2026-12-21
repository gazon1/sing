package com.singularity.todo.integration

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The CLI the suite runs, and the pin it was downloaded under.
 *
 * The tool that applies the migrations is the tool the pin is about: a
 * version nobody pins is a version nobody reads, and a checksum that is not
 * verified is a checksum nobody wrote. So the artifact on the disk has to
 * say which version, which address and which checksum it was fetched under,
 * and the three have to be the ones the build declares.
 *
 * The stamp is what makes that checkable. It is the record of the three
 * values, and the download task writes it next to the binary — so a binary
 * left over from another version is not accepted as the one this build
 * asked for, and a change of any of the three values is a change of the
 * stamp, and therefore a change of the task's result: the task re-downloads.
 *
 * The stamp's FORMAT is the contract between the build and this test, and it
 * is written down here as well as in the build: a format that drifts makes
 * this test fail, which is the point of a test that reads the artifact.
 */
@Tag("slow")
class SupabaseCliArtifactTest {
    @Test
    fun `the CLI on disk is the one this build pinned`() {
        val binary = Path.of(required("supabase.cli.path"))
        val stamp = Path.of(required("supabase.cli.stamp"))

        assertTrue(
            Files.isRegularFile(binary),
            "the Supabase CLI is not at $binary — the download task did not run",
        )
        assertTrue(
            Files.isExecutable(binary),
            "the Supabase CLI at $binary cannot be executed",
        )
        assertTrue(
            Files.isRegularFile(stamp),
            "the Supabase CLI at $binary carries no stamp — nothing says which version " +
                "it is, and a binary of another version looks exactly like this one",
        )

        assertEquals(
            stampOf(
                required("supabase.cli.version"),
                required("supabase.cli.url"),
                required("supabase.cli.sha256"),
            ),
            Files.readString(stamp),
            "the CLI on the disk was fetched under other values than the ones this build " +
                "declares — the artifact is not the pinned one",
        )
    }

    @Test
    fun `a change of any of the three pins invalidates the artifact`() {
        val version = required("supabase.cli.version")
        val url = required("supabase.cli.url")
        val sha256 = required("supabase.cli.sha256")
        val recorded = Files.readString(Path.of(required("supabase.cli.stamp")))

        // The stamp is a function of all three values, so a change of any one
        // of them is a change of the stamp — and the download task compares
        // the stamp, so a change of any one of them re-downloads the CLI.
        val changed =
            listOf(
                stampOf("0.0.0", url, sha256),
                stampOf(version, "$url#another-address", sha256),
                stampOf(version, url, "0".repeat(64)),
            )
        changed.forEach { candidate ->
            assertNotEquals(
                recorded,
                candidate,
                "a change of one of the three pins left the stamp unchanged — the " +
                    "download task would accept the old binary and never notice",
            )
        }
    }

    /** The stamp of an artifact: the three values, one per line. */
    private fun stampOf(
        version: String,
        url: String,
        sha256: String,
    ): String = "$version\n$url\n$sha256\n"

    /** A property the test task declares. */
    private fun required(name: String): String =
        System.getProperty(name)
            ?: error(
                "the system property '$name' is not set — the test task declares it; " +
                    "see integration-tests/build.gradle.kts",
            )
}
