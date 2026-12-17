package com.singularity.todo.integration

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.writeText
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The timeout, and the fact that it is a timeout.
 *
 * The CLI is given ten minutes, and the ten minutes have to mean something: a
 * CLI that hangs must be killed, and the failure must say so. The old shape
 * of the call read the output to the end BEFORE it waited for the process,
 * and the read waits for the stream — so a CLI that hung while holding its
 * output open never reached the wait, the ten minutes were never enforced,
 * and the test hung where it was supposed to fail. A timeout that cannot
 * fire is not a timeout.
 *
 * The CLI here is a script that prints and then sleeps: it holds its output
 * open, exactly as a hung CLI does, and it starts a child of its own, so the
 * kill has to reach the child too.
 */
@Tag("slow")
class SupabaseCliTimeoutTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `a CLI that hangs is killed, and the timeout is reported`() {
        val script = tempDir.resolve("hanging-cli.sh")
        script.writeText(
            """
            #!/bin/sh
            echo 'the CLI says hello'
            sleep 300
            """.trimIndent() + "\n",
        )
        script.toFile().setExecutable(true)

        val cli = SupabaseCli(script, timeout = Duration.ofSeconds(5))
        val started = System.nanoTime()

        val failure =
            assertFailsWith<IllegalStateException> {
                cli.migrationUpAllowingFailure(
                    "postgresql://nobody@localhost:1/none",
                    tempDir,
                )
            }
        val elapsed = Duration.ofNanos(System.nanoTime() - started)

        val message = failure.message.orEmpty()
        assertTrue(
            message.contains("did not finish within"),
            "the timeout was not reported:\n$message",
        )
        assertTrue(
            message.contains("the CLI says hello"),
            "what the CLI printed before it hung was lost:\n$message",
        )
        assertTrue(
            elapsed < Duration.ofMinutes(2),
            "the timeout did not fire — the call took $elapsed, and the CLI sleeps for five minutes",
        )
    }
}
