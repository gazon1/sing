package com.singularity.todo.test

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `forkEvery = 1` is a build setting that other things silently depend on.
 *
 * ## It used to be load-bearing for the failure handler, and no longer is
 *
 * `BackgroundFailureHandler` was process-wide mutable state: `install { … }` replaced a target
 * that every background scope in the JVM read per failure. A test of that global was only
 * correct because each test class had its own JVM — and because the class itself pinned
 * `@Execution(SAME_THREAD)`, because JUnit runs methods within a class concurrently. Two
 * preconditions for one test's correctness, neither of them visible at the call site. The
 * build file stated `forkEvery = 1` as an incidental way to isolate Koin globals; it was also
 * a precondition, and an unstated precondition is one a future change to the test task
 * removes without anyone noticing.
 *
 * The handler is a value now, so that whole hazard is gone: a test builds its own handler and
 * nothing running beside it can capture its failures. This test no longer exists to protect
 * the handler.
 *
 * ## What it protects now
 *
 * Nothing in the suite uses the process-global Koin context any more — every test builds
 * its own `koinApplication { … }` graph, and the architecture guard
 * (`NoGlobalKoinInJvmTestsTest`) rejects a global call in either test root. So there is no
 * process-wide state left for a per-class JVM to isolate, and `forkEvery = 0` is safe.
 *
 * The setting is still asserted, because it is a build setting other things silently
 * depend on: a future test that reintroduces a global would race with its neighbours
 * rather than fail. What is *not* asserted any more is the `@Execution` pin, because
 * there is no global left to race on — a convention with nothing behind it is just a line
 * to keep deleting.
 */
@Tag("fast")
class ForkEveryIsolationTest {
    @Test
    fun `jvmTest does not fork a JVM per class`() {
        val configured =
            System.getProperty("jvmTest.forkEvery")
                ?: error(
                    "jvmTest.forkEvery is not published as a system property — " +
                        "see the jvmTest block in shared/build.gradle.kts",
                )

        assertEquals(
            "0",
            configured,
            "Per-class forking is off; no test touches the process-global Koin context, " +
                "so forkEvery=1 is no longer load-bearing.",
        )
    }
}
