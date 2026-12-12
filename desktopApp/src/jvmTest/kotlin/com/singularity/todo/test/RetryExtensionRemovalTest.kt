package com.singularity.todo.test

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertFalse

/**
 * The second retry layer is gone (#3433).
 *
 * The Desktop suite had two retry layers: the harness loop and a JUnit extension
 * that called `invocation.proceed()` a second time. JUnit allows an invocation to
 * be proceeded exactly once, so the extension did not retry at all — it ended the
 * test with the framework's complaint, and the failing desktop test reported that
 * complaint instead of its own failure.
 *
 * The extension is removed rather than repaired: the harness loop already is the
 * retry layer, and a second one can only disagree with it about what a failure
 * is. This class keeps the removal honest.
 */
@Tag("fast")
class RetryExtensionRemovalTest {
    @Test
    fun `no JUnit extension is registered for the desktop tests`() {
        val registration =
            File("src/jvmTest/resources/META-INF/services/org.junit.jupiter.api.extension.Extension")

        assertFalse(
            registration.exists(),
            "a JUnit extension is registered again: " + registration.path,
        )
    }

    @Test
    fun `the retry extension class is gone`() {
        val source = File("src/jvmTest/kotlin/com/singularity/todo/test/RetryExtension.kt")

        assertFalse(
            source.exists(),
            "the retry extension is back: " + source.path,
        )
    }
}
