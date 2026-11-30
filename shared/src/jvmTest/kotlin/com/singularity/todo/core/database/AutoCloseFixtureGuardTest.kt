package com.singularity.todo.core.database

import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import org.junit.platform.engine.discovery.DiscoverySelectors
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import org.junit.platform.launcher.listeners.SummaryGeneratingListener
import java.io.File
import java.lang.reflect.Method
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * `@AutoClose` really closes the fixture — including when the body fails.
 *
 * ## Why this needs a guard at all
 *
 * The conversion from a hand-written teardown to `@field:AutoClose` removed a hundred
 * lines of `@BeforeTest`/`@AfterTest` pairs, and every one of them closed the fixture
 * **after** the test body. The replacement has to close it at the same moment, and
 * the moment it closes it is Jupiter's business, not the test's: with the default
 * `PER_METHOD` lifecycle, the field is closed after the test method — after the body,
 * and whether the body passed or failed.
 *
 * Note the boundary: the close follows the instance lifecycle. Under `PER_METHOD` the
 * fixture lives for one method; under `@TestInstance(PER_CLASS)` it lives for the
 * whole class, and is closed when the instance is no longer needed.
 *
 * That last half is the half nobody reads. A teardown that only runs on the happy path
 * is a teardown that leaks exactly when a test fails, and a failing test is the moment
 * a leaked database file matters most: the next run starts from a directory nobody
 * cleaned.
 *
 * ## How the failing body is run
 *
 * A Jupiter test that fails fails the build, and an aborted test is reported as
 * skipped, which `scripts/check-test-runs.py` refuses to accept. So the failing body
 * cannot be an ordinary test of this suite.
 *
 * It is run through the JUnit Platform launcher instead: the guard asks for one method
 * of this class by name, and the launcher executes it in this JVM with a listener of
 * its own. The failure lands in that listener, not in the build's report, and the
 * fixture the failing body opened is closed by the very extension under test.
 *
 * The launcher runs the selected method as an ordinary Jupiter test — same engine,
 * same extensions, same lifecycle — so the `@field:AutoClose` extension of the nested
 * instance is the thing under test. Two facts make that checkable rather than
 * assumed: the summary says one test started, and the failure is the deliberate one
 * this body raises.
 *
 * The body fails only when the guard asks for it ([failOnRequest]). In an ordinary run
 * the same body asserts the opposite — that the fixture is still open while the test
 * runs — so the guard is not a test that only makes sense when something else runs it.
 *
 * ## Why the class runs on one thread
 *
 * The flag that makes the body fail is a field of the class, and Jupiter runs the
 * methods of a class concurrently by default. Without [ExecutionMode.SAME_THREAD] the
 * body's ordinary run could read the flag while the guard holds it, and the suite
 * would fail for a reason that has nothing to do with the fixture.
 */
@Tag("fast")
@Execution(ExecutionMode.SAME_THREAD)
class AutoCloseFixtureGuardTest {
    /** The fixture under test. Jupiter closes it after the test method. */
    @field:AutoClose
    private val fixture = DatabaseTestFixture.onDisk()

    /**
     * The body the guard runs on purpose, and the body every ordinary run executes.
     *
     * It opens the fixture's directory first: a fixture that owns nothing would prove
     * nothing, because there would be nothing left behind to look for.
     */
    @Test
    fun `a body that fails on request`() {
        val directory = fixture.directory()

        if (failOnRequest) {
            failingDirectory = directory.absolutePath
            // The directory exists at the moment of the failure — so "gone afterwards"
            // cannot be explained by "it was never there".
            failingDirectoryExisted = directory.exists()
            fail("the guard asked this body to fail")
        }

        assertTrue(directory.exists(), "the fixture's directory is alive while the test runs")
    }

    /**
     * The fixture is closed after a body that failed.
     *
     * The directory the failing body opened is the evidence: the fixture owns it, and
     * closing the fixture releases it. If the extension only closed the field on the
     * happy path, the directory would still be there.
     */
    @Test
    fun `the fixture is closed after a failing body`() {
        val listener = SummaryGeneratingListener()
        val request =
            LauncherDiscoveryRequestBuilder
                .request()
                .selectors(
                    DiscoverySelectors.selectMethod(AutoCloseFixtureGuardTest::class.java, FAILING_BODY),
                ).build()

        failOnRequest = true
        try {
            LauncherFactory.create().execute(request, listener)
        } finally {
            failOnRequest = false
        }

        assertEquals(
            1,
            listener.summary.testsStartedCount,
            "the launcher must discover and run the selected method — nothing ran, nothing was proved",
        )
        assertEquals(
            1,
            listener.summary.failures.size,
            "the body must fail — a body that passed would prove nothing about the failure path",
        )

        val failure = listener.summary.failures.single()
        assertTrue(
            failure.exception.message?.contains("the guard asked this body to fail") == true,
            "the failure must be the deliberate one, not some other error: ${failure.exception}",
        )

        assertTrue(
            failingDirectoryExisted,
            "the directory existed when the body failed — otherwise its absence proves nothing",
        )

        // `DatabaseTestFixture.close()` deletes the directory it owns
        // (`directory?.deleteRecursively()`), so the directory's absence is the proof
        // that close() ran — not merely that the connection was closed.
        val directory = File(assertNotNull(failingDirectory))
        assertFalse(
            directory.exists(),
            "the fixture must be closed after a failing body, not only after a passing one",
        )
    }

    private companion object {
        /** The body the guard runs on purpose. A rename breaks this lookup loudly. */
        private val FAILING_BODY: Method =
            AutoCloseFixtureGuardTest::class.java.getDeclaredMethod("a body that fails on request")

        /** Set while the guard runs the body; the body's own run leaves it alone. */
        @Volatile
        private var failOnRequest = false

        /** Where the failing body put its directory, so the guard can look for it. */
        @Volatile
        private var failingDirectory: String? = null

        /** Whether that directory existed at the moment the body failed. */
        @Volatile
        private var failingDirectoryExisted = false
    }
}
