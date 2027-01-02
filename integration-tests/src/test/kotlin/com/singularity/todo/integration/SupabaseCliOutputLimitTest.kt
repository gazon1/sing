package com.singularity.todo.integration

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The ceiling on what the CLI printed.
 *
 * A CLI that prints without end would fill the heap of the test JVM, and a
 * test JVM that runs out of heap reports a failure that says nothing about
 * the CLI. So the output is kept up to a limit — and the fact that it was cut
 * is part of the result: a silent truncation reads as a CLI that printed less
 * than it did, and the diagnosis of a failed migration is the printed text.
 *
 * The limit is the limit. A failure is not a reason to keep more: the same
 * ceiling holds on the path that reports a failure, so a failing run cannot
 * be the run that exhausts the heap.
 */
@Tag("slow")
class SupabaseCliOutputLimitTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `the CLI failure keeps its diagnostics without printing connection credentials`() {
        val script = tempDir.resolve("refuse-migration.sh")
        val url = "postgresql://test-user:encoded%40password@localhost:1/none"
        val jwt = "synthetic-jwt-secret"
        script.writeText("#!/bin/sh\necho \"migration refused: \$*\" >&2\necho 'encoded@password $jwt'\nexit 23\n")
        script.toFile().setExecutable(true)

        val result = SupabaseCli(script, secrets = SecretRedactor(jwt)).migrationUpAllowingFailure(url, tempDir)

        assertEquals(23, result.exitCode)
        assertTrue(result.output.contains("migration refused"))
        for (secret in listOf(url, "encoded%40password", "encoded@password", jwt)) {
            assertFalse(result.toString().contains(secret))
        }
    }

    @Test
    fun `diagnostic redaction preserves interruption and sanitizes causes and suppressed failures`() {
        val url = "postgresql://localhost:1/none?password=encoded%40password"
        val cause = IllegalArgumentException("invalid endpoint: $url")
        val failure =
            InterruptedException("output reader failed").apply {
                initCause(cause)
                addSuppressed(IllegalStateException("underlying error: encoded@password"))
            }

        val sanitized = SecretRedactor().withDatabaseUrl(url).diagnostic(failure)
        assertIs<InterruptedException>(sanitized)
        val diagnostic = sanitized.stackTraceToString()
        assertTrue(diagnostic.contains("output reader failed"))
        assertTrue(diagnostic.contains("invalid endpoint"))
        assertTrue(diagnostic.contains("underlying error"))
        assertFalse(diagnostic.contains(url))
        assertFalse(diagnostic.contains("encoded@password"))
        assertFalse(diagnostic.contains("encoded%40password"))
    }

    @Test
    fun `database credentials are hidden in URL and form encodings`() {
        val userInfo = "postgresql://tester:a%40b%2Bc%25d%20e@localhost:1/db"
        val query = "postgresql://localhost:1/db?PASSWORD=a%40b%2bc%25d+e"
        val variants = listOf("a@b+c%d e", "a%40b%2Bc%25d+e", "a%40b%2bc%25d%20e")
        for (url in listOf(userInfo, query)) {
            val redactor = SecretRedactor("jwt-fixture").withDatabaseUrl(url)
            for (value in variants + listOf(url, "jwt-fixture")) {
                assertEquals("failed to connect: [redacted]", redactor("failed to connect: $value"))
            }
        }
    }

    @Test
    fun `invalid URLs and empty credentials keep diagnostics safe`() {
        for (invalid in listOf(
            "postgresql://tester:cannot-print%Z1@localhost:1/db",
            "postgresql://tester:cannot-print@invalid@localhost:1/db",
        )) {
            val failure = assertFailsWith<IllegalStateException> { SecretRedactor().withDatabaseUrl(invalid) }
            assertEquals("Invalid PostgreSQL endpoint for Supabase CLI", failure.message)
            assertFalse(failure.stackTraceToString().contains("cannot-print"))
        }

        for (url in listOf("postgresql://localhost/db", "postgresql://tester:@localhost/db?password=")) {
            val redactor = SecretRedactor("").withDatabaseUrl(url)
            assertEquals("connection refused", redactor("connection refused"))
            assertEquals("connection refused: [redacted]", redactor("connection refused: $url"))
        }
    }

    @Test
    fun `the output that does not fit is marked as cut`() {
        val script = loudCli("loud-cli.sh")
        val cli = SupabaseCli(script, timeout = Duration.ofSeconds(30))

        val result = cli.migrationUpAllowingFailure("postgresql://nobody@localhost:1/none", tempDir)

        assertTrue(
            result.output.contains("output truncated"),
            "the output was cut and did not say so:",
        )
        assertTrue(
            result.output.length <= LIMIT + MARKER_ROOM,
            "the output is longer than the limit allows: ${result.output.length} characters",
        )
    }

    @Test
    fun `a failure does not raise the limit`() {
        val script = loudCli("loud-hanging-cli.sh", hangs = true)
        val cli = SupabaseCli(script, timeout = Duration.ofSeconds(5))

        val failure =
            assertFailsWith<IllegalStateException> {
                cli.migrationUpAllowingFailure("postgresql://nobody@localhost:1/none", tempDir)
            }

        val message = failure.message.orEmpty()
        assertTrue(
            message.contains("output truncated"),
            "the failure printed the cut output as if it were the whole output",
        )
        assertTrue(
            message.length <= LIMIT + MARKER_ROOM,
            "the failure is longer than the limit allows: ${message.length} characters",
        )
    }

    /** A CLI that prints three megabytes, and optionally never finishes. */
    private fun loudCli(
        name: String,
        hangs: Boolean = false,
    ): Path {
        val script = tempDir.resolve(name)
        script.writeText(
            """
            #!/bin/sh
            head -c 3000000 /dev/zero | tr '\0' 'x'
            ${if (hangs) "sleep 300" else "exit 0"}
            """.trimIndent() + "\n",
        )
        script.toFile().setExecutable(true)
        return script
    }

    private companion object {
        /** Two megabytes — the ceiling the CLI output is kept under. */
        const val LIMIT = 1 shl 21

        /** Room for the marker and for the text around it. */
        const val MARKER_ROOM = 1024
    }
}
