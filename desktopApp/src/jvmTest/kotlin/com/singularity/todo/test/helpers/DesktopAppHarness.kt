package com.singularity.todo.test.helpers

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import com.singularity.todo.App
import com.singularity.todo.core.di.coreLoggingModule
import com.singularity.todo.core.di.domainModule
import com.singularity.todo.core.llm.TextGenPort
import com.singularity.todo.core.ui.onboarding.OnboardingSettingsRepository
import com.singularity.todo.core.ui.onboarding.SpotlightContent
import com.singularity.todo.feature.gate.gateModule
import com.singularity.todo.shell.DesktopShortcutDispatch
import com.singularity.todo.shell.LocalDesktopShortcutDispatch
import com.singularity.todo.shell.LocalWindowCloseRequest
import com.singularity.todo.test.fakes.FakeOnboardingSettingsRepository
import com.singularity.todo.test.fakes.FakeTextGen
import kotlinx.coroutines.CancellationException
import org.koin.compose.KoinIsolatedContext
import org.koin.core.Koin
import org.koin.core.KoinApplication
import org.koin.core.module.Module
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import kotlin.time.Clock

private const val RELEASES_URL = "https://github.com/gazon1/sing/releases"

/**
 * The AI layer's model, replaced by a fake.
 *
 * The real binding needs a configured provider and leaves a call in flight, so a desktop
 * test would wait for a network round trip that never comes — and the Compose clock would
 * never go idle, so the test would hang rather than fail. The fake answers locally and
 * instantly.
 *
 * Loaded after `domainModule()` so it wins Koin's last-definition-wins rule over the
 * platform module's real binding.
 */
private fun fakeModelModule(): Module = module { single<TextGenPort> { FakeTextGen() } }

/**
 * The onboarding record, replaced by a fake that has already seen the spotlight tour.
 *
 * The tour is a first-run modal: its scrim covers the whole screen and swallows every
 * tap, so an app that mounts it in a test answers no clicks at all. The flows are about
 * the agenda, the tasks and the saved views — none of them about the tour — so the
 * harness starts as a user who has finished it. The tour has its own tests
 * (`SpotlightTourTest`), and they bring their own record.
 *
 * Loaded after `domainModule()` so it wins Koin's last-definition-wins rule over the
 * platform module's real DataStore-backed binding.
 */
private fun seenSpotlightTourModule(): Module =
    module {
        single<OnboardingSettingsRepository> {
            FakeOnboardingSettingsRepository(initialSeenVersion = SpotlightContent.VERSION)
        }
    }

/**
 * Assembles the desktop app Koin graph for a test, reused by [runDesktopAppTest]
 * and by multi-instance harnesses so the module list is defined once.
 */
fun buildDesktopAppKoin(
    clock: Clock? = null,
    overrides: Module = module {},
): KoinApplication =
    koinApplication {
        modules(
            listOf(coreLoggingModule()) +
                domainModule() +
                // Loaded after domainModule() on purpose: last-wins means coreModule()'s
                // SupabaseAuthRepository would otherwise override the fake here.
                testPlatformModule() + listOf(testKermitModule(), gateModule(RELEASES_URL)) +
                fakeModelModule() +
                seenSpotlightTourModule() +
                listOfNotNull(clock?.let { fixed -> module { single<Clock> { fixed } } }) +
                listOf(overrides),
        )
    }

/**
 * The semantics tree at the moment of failure, as an exception to suppress.
 *
 * Bounded, like the bundle: the dump waits for the scene to go idle, and a scene that
 * never settles must not swallow the failure it is explaining.
 */
@OptIn(ExperimentalTestApi::class)
private fun DesktopComposeUiTest.semanticsTreeAtFailure(): AssertionError =
    AssertionError(
        "Semantics tree at failure:\n" +
            withFailurePathTimeout(
                FailureBundle.SEMANTICS_DUMP_TIMEOUT_MS,
                "<semantics tree unavailable: dump timed out>",
            ) { dumpSemantics() },
    )

/**
 * Captures the test-class simple name of the currently executing test.
 *
 * Matching on "the class name contains Test" is not good enough: between the
 * test body and the runner sit several framework frames that also contain it —
 * Compose's synthetic `SkikoComposeUiTest$runTest$1$1$…` and kotlinx-coroutines'
 * `TestDispatcher`. Picking any of those writes every failure in the suite into
 * one directory, and under the parallel test executor the bundles overwrite
 * each other.
 *
 * So the predicate is inverted: take the first frame that belongs to this
 * project's own test code and is not the harness itself.
 */
private fun currentTestClassSimpleName(): String {
    val frame =
        Thread.currentThread().stackTrace.firstOrNull { el ->
            val name = el.className
            name.startsWith("com.singularity.todo") && !name.contains("test.helpers")
        }
    return frame?.className?.substringAfterLast('.')?.removeSuffix("$") ?: "UnknownTest"
}

/**
 * Mounts the production [App] the way `main.kt` does, minus the window.
 *
 * The Koin graph is per-test, and the window-close request is whatever the test asked to
 * observe — that is how a flow sees the shell's back-at-root (#1523) without a window to
 * close. `App(deepLinkTarget)` stays null: no flow under test opens through a deeplink.
 */
@Composable
private fun MountedApp(
    app: KoinApplication,
    onCloseRequest: () -> Unit,
    shortcutDispatch: DesktopShortcutDispatch,
) {
    KoinIsolatedContext(app) {
        CompositionLocalProvider(
            LocalWindowCloseRequest provides onCloseRequest,
            LocalDesktopShortcutDispatch provides shortcutDispatch,
        ) {
            App(null)
        }
    }
}

/**
 * Mounts the production [App] composable inside a headless
 * [runDesktopComposeTest] — the desktop mirror of a Maestro flow.
 *
 * The Koin graph is assembled per test rather than through `startKoin`, so no
 * process-wide singleton leaks between test classes. It mirrors
 * `desktopApp/src/main/kotlin/com/singularity/todo/main.kt`, except that
 * [testPlatformModule] replaces the real `platformModule()` so nothing reads or
 * writes the developer's `~/.singularity-todo` and no test shells out to
 * `secret-tool` or `notify-send`.
 *
 * [overrides] loads last and therefore wins Koin's last-definition-wins rule,
 * which is how a test swaps a binding for a fake.
 *
 * On test failure, a [FailureBundle] is captured to
 * `build/diagnostics/<TestClass>/<invocationId>/attempt-N/` containing a
 * screenshot, the FakeAppDatabase state and the Kermit ring-buffer log. The
 * bundle path is appended as a suppressed exception so it appears in the CI
 * test report, alongside the semantics tree.
 *
 * The failure path has one classification of its own — see [FailureClassification].
 * An interrupt, a cancellation and a fatal error are not retried, and a
 * cancellation and a fatal error are not collected either.
 *
 * [checkA11y] runs an accessibility pass over the merged semantics tree after
 * the test body succeeds, failing on clickable nodes that announce nothing. It
 * is opt-in per flow: switching it on everywhere would surface the whole
 * backlog at once, which is how these checks get abandoned. It lives here
 * rather than in an `AfterEachCallback` because the scene is gone by the time a
 * callback runs. Violations are always written to stdout and to
 * `build/diagnostics/<TestClass>/<invocationId>/attempt-N/a11y.txt`. They become
 * fatal only when `-Dsingularity.test.a11y=fail` is also set.
 */
@OptIn(ExperimentalTestApi::class)
@Suppress("LongParameterList") // The harness has one seam per point of its policy.
fun runDesktopAppTest(
    /**
     * Optional fixed clock. Every date-dependent assertion in a flow otherwise
     * runs against the host's real date, which is how `CalendarFlowTest` passed
     * on 30 September and failed on 1 October — a suite whose result depends on
     * the day it is run is a suite that reports the calendar, not the app.
     *
     * Bound as the last module so it wins Koin's last-definition-wins rule over
     * `coreModule()`'s `single<Clock> { Clock.System }`.
     */
    clock: Clock? = null,
    overrides: Module = module {},
    checkA11y: Boolean = false,
    /**
     * What the shell's back-at-root does in this mount.
     *
     * The harness has no window, so nothing is closed for real — a flow that wants to
     * observe the close (#1523) passes a lambda here and counts its calls. Defaults to a
     * no-op, exactly like the production default, so every other flow is unaffected.
     */
    onCloseRequest: () -> Unit = {},
    /**
     * The width of the test window, in pixels.
     *
     * The default is the project's usual 1024. A claim about a phone is measured at a
     * phone width: "the due date is visible without scrolling" is a statement about a
     * 360 dp screen, and a 1024-wide window cannot make it.
     */
    width: Int = 1024,
    /** The height of the test window, in pixels. A 1080x2400 phone is 360x800 dp. */
    height: Int = 768,
    /**
     * How the failure bundle of a failed attempt is collected.
     *
     * The seam exists for the retry policy: a test has to be able to observe that
     * the collector was **not called at all** for a failure the policy excludes.
     * A file that did not appear proves less than a collector that never ran.
     */
    bundleCollector: FailureBundleCollector = FailureBundleCollector.Default,
    /**
     * The owner of the directories of this invocation.
     *
     * The seam exists for the interrupt policy: the post-body diagnostics
     * prepare the attempt directory of the invocation, and a test has to be
     * able to make that preparation fail on purpose — an interrupt there must
     * not turn a passing test into a green one.
     */
    dirsFactory: (String) -> DiagnosticsDirs = { DiagnosticsDirs(it) },
    /**
     * The moment between two attempts.
     *
     * The seam exists for the interrupt policy: an interrupt that arrives
     * between the attempts must end the retry loop — the next attempt would
     * run on a thread that is still coming out of it — and a test has to be
     * able to interrupt the thread at exactly that moment.
     *
     * @param attempt the attempt that has just failed.
     */
    beforeRetry: (Int) -> Unit = {},
    test: suspend DesktopComposeUiTest.(koin: Koin) -> Unit,
) {
    // The interrupt flag is re-asserted *after* the framework's teardown, and
    // not before the failure leaves the harness.
    //
    // The teardown of the Compose test framework talks to the AWT event queue,
    // and a flag set before it breaks that teardown: the framework then reports
    // its own InterruptedException — with no message and no relation to the test —
    // instead of the failure the test raised. So the harness remembers that the
    // failure was an interrupt, and the flag goes back on after the teardown is
    // done.
    var interruptedFailure = false

    // The window's shortcut seam. A real window reads every key before the
    // Compose tree does; the harness is the window here, so the harness owns
    // the seam and the shell installs its handler into it.
    val shortcutDispatch = DesktopShortcutDispatch()
    DesktopWindowShortcuts.dispatch = shortcutDispatch

    // The failure of the test, as it was raised.
    //
    // The coroutine machinery copies an exception on its way out of the
    // coroutine: the copy keeps the message and the stack trace, but it does
    // NOT keep the suppressed exceptions — and the suppressed exceptions are
    // where the diagnostics of the failure live (the artifacts, the steps,
    // the semantics tree). A copy would leave the report with a failure and
    // without the evidence that explains it, so the original is thrown again
    // on the way to the caller.
    var originalFailure: Throwable? = null
    try {
        runDesktopComposeTest(width = width, height = height) {
            // Before the composition exists: `composeResources` resolves on the JVM from
            // the default locale, so a `ru` host would render Russian and fail every
            // assertion written against the base strings. See [useEnglishTestLocale].
            useEnglishTestLocale()

            // Reset Kermit writer list and ring buffer before every test.
            // With same_thread mode on both axes (class + method), tests run sequentially
            // in one JVM. resetKermitWriters() is called unconditionally so the code is
            // correct regardless of fork policy: calling Logger.setLogWriters() without
            // clearing the list would double-add writers within the same JVM.
            resetKermitWriters()

            val app: KoinApplication = buildDesktopAppKoin(clock, overrides)

            // Install the per-test ring buffer into Kermit before the test body runs so
            // all log entries from the entire test (including Compose boot) are captured.
            val ringBuffer: RingBufferLogWriter = app.koin.get()
            ringBuffer.reset()
            installRingBuffer(ringBuffer)
            initTestLogging()

            // App(deepLinkTarget): no flow under test opens through a deeplink, so it stays null.
            // The mount lives in [MountedApp] so this function stays under the LongMethod limit.
            setContent { MountedApp(app, onCloseRequest, shortcutDispatch) }

            // The owner of this invocation's directories. It is created once, before the
            // retry loop: the retries of one invocation share a directory tree, and the
            // next invocation gets its own.
            val dirs = dirsFactory(currentTestClassSimpleName())

            // Step recorder lives across retries so the full step history is available on failure.
            val recorder = StepRecorder()
            setStepRecorder(recorder)

            // Read retry policy from system properties (passed via -D from gradle, e.g.
            // -Dretry.maxAttempts=2 -Dretry.failOnPassedAfterRetry=false). When not set,
            // defaults to one attempt with strict failure reporting (no masking).
            //
            // coerceAtLeast(1) is load-bearing. repeat(0) never runs the test body, so
            // lastThrowable stays null and every UI test failed with
            // IllegalStateException("unreachable") — a message naming neither the test
            // nor the cause. CI did exactly that: the push event passed
            // -Dretry.maxAttempts=0 where "no retry" was meant, and all 45 desktopApp
            // tests failed on every push while the pull_request event, using 2, stayed
            // green and hid it.
            val requestedAttempts = (System.getProperty(RETRY_ATTEMPTS_PROPERTY) ?: "1").toIntOrNull() ?: 1
            val maxAttempts = requestedAttempts.coerceAtLeast(1)
            val failOnPassedAfterRetry = (System.getProperty("retry.failOnPassedAfterRetry") ?: "true").toBoolean()

            try {
                val outcome =
                    runRetryLoop(
                        test = test,
                        app = app.koin,
                        dirs = dirs,
                        recorder = recorder,
                        ringBuffer = ringBuffer,
                        bundleCollector = bundleCollector,
                        checkA11y = checkA11y,
                        maxAttempts = maxAttempts,
                        failOnPassedAfterRetry = failOnPassedAfterRetry,
                        beforeRetry = beforeRetry,
                    )

                if (outcome.interrupted) {
                    interruptedFailure = true
                }
                if (!outcome.passed) {
                    val failure = outcome.failure ?: error("the retry loop ended without a failure to report")
                    originalFailure = failure
                    throw failure
                }
            } finally {
                clearStepRecorder()
            }
        }
    } catch (thrown: Throwable) {
        throwTheFailure(originalFailure, thrown)
    } finally {
        DesktopWindowShortcuts.dispatch = null
        // What the teardown left behind. The teardown of the Compose test
        // framework talks to the AWT event queue, and an interrupt flag set
        // before it makes the framework report its own InterruptedException
        // instead of the failure of the test. The flag has to be off here.
        InterruptProbe.flagAfterTeardown = Thread.currentThread().isInterrupted
        if (interruptedFailure) {
            // The flag goes back on here: the teardown of the framework is
            // done, and the failure that carries the interrupt is on its way
            // to the caller.
            Thread.currentThread().interrupt()
        }
    }
}

/**
 * Throws the failure the caller gets.
 *
 * The coroutine machinery copies an exception on its way out of the
 * coroutine: the copy keeps the message and the stack trace, but it does NOT
 * keep the suppressed exceptions — and the suppressed exceptions are where the
 * diagnostics of the failure live (the artifacts, the steps, the semantics
 * tree). A copy would leave the report with a failure and without the evidence
 * that explains it.
 *
 * So the original is thrown instead: it is the failure the test raised, with
 * everything the diagnostics hung on it. The copy is recognized by its cause —
 * the copy carries the original as its cause — and anything else is thrown as
 * it is: a cancellation, a failure of the framework's own, a failure the
 * harness never saw.
 */
private fun throwTheFailure(
    original: Throwable?,
    thrown: Throwable,
): Nothing {
    if (original != null && thrown !== original && thrown.cause === original) {
        throw original
    }
    throw thrown
}

/**
 * What the retry loop decided.
 *
 * @param passed        Whether the test body passed on some attempt.
 * @param failure       The failure that ended the loop, if any.
 * @param passedOnRetry Whether the pass happened on an attempt after the first.
 * @param interrupted   Whether the failure was an interrupt — the flag goes back on
 *                      after the framework's teardown.
 */
private class RetryOutcome(
    val passed: Boolean,
    val failure: Throwable?,
    val passedOnRetry: Boolean,
    val interrupted: Boolean,
)

/**
 * The outcome of the retry loop, with the interrupt flag of the thread taken into account.
 *
 * The flag is cleared here and reported as an interrupt: the teardown of the
 * framework breaks when the flag is set, and the harness puts the flag back
 * after the teardown — the failure that carries the interrupt is on its way to
 * the caller by then.
 *
 * An interrupt that arrives at *any* moment of the loop is reported here: it
 * arrived between two attempts, or at the end of the last one, and in both
 * cases the next attempt must not start on a thread that was told to stop.
 *
 * An interrupt is never a pass. A test whose thread was interrupted did not
 * succeed, and reporting it as a success would hide the interrupt from the
 * report altogether — the flag would come back, the test would be green, and
 * the run would look clean. So an interrupt turns the outcome into a failure,
 * with the failure of the test when there is one, and with an
 * [InterruptedException] of its own when the test did not fail at all.
 */
private fun retryOutcome(
    passed: Boolean,
    failure: Throwable?,
    passedOnRetry: Boolean,
    interrupted: Boolean,
): RetryOutcome {
    val flagSet = Thread.currentThread().isInterrupted
    if (!flagSet) {
        return RetryOutcome(
            passed = passed,
            failure = failure,
            passedOnRetry = passedOnRetry,
            interrupted = interrupted,
        )
    }

    // The flag is cleared: the teardown of the framework breaks when it is
    // set, and the harness puts it back after the teardown.
    Thread.interrupted()

    return RetryOutcome(
        passed = false,
        failure = failure ?: InterruptedException("the test thread was interrupted"),
        passedOnRetry = passedOnRetry,
        interrupted = true,
    )
}

/**
 * What one attempt did.
 *
 * The failure of an attempt is decided by [FailureClassification]: an interrupt,
 * a cancellation and a fatal error are not retried, and a cancellation and a
 * fatal error are not collected either.
 */
private sealed interface AttemptOutcome {
    /** The body passed. */
    data object Passed : AttemptOutcome

    /** The body failed. */
    data class Failed(val failure: Throwable, val interrupted: Boolean) : AttemptOutcome
}

/**
 * The retry loop of [runDesktopAppTest] — the only retry layer that is left.
 *
 * The JUnit extension that used to sit above it is gone (#3433): it called
 * `invocation.proceed()` a second time, which JUnit forbids, so a failing test
 * reported the framework's complaint instead of its own failure. What is left is
 * this loop, and it classifies the failure before it decides anything — see
 * [FailureClassification].
 */
@OptIn(ExperimentalTestApi::class)
@Suppress("LongParameterList") // The retry loop keeps each policy seam visible at the call site.
private suspend fun DesktopComposeUiTest.runRetryLoop(
    test: suspend DesktopComposeUiTest.(Koin) -> Unit,
    app: Koin,
    dirs: DiagnosticsDirs,
    recorder: StepRecorder,
    ringBuffer: RingBufferLogWriter,
    bundleCollector: FailureBundleCollector,
    checkA11y: Boolean,
    maxAttempts: Int,
    failOnPassedAfterRetry: Boolean,
    beforeRetry: (Int) -> Unit,
): RetryOutcome {
    var lastThrowable: Throwable? = null
    var passedOnRetry = false
    var outcome: RetryOutcome? = null

    for (attemptIndex in 0 until maxAttempts) {
        val currentAttempt = 1 + attemptIndex

        // A retry must not start on a thread that was told to stop.
        //
        // The flag is *checked*, not cleared: an interrupt that arrived
        // between the attempts ends the loop here. It used to be cleared
        // instead, which threw away an interrupt nobody had handled — the
        // next attempt then ran on a thread that was supposed to be stopped.
        //
        // The flag is cleared all the same — [retryOutcome] does it — because
        // the teardown of the framework breaks when it is set, and the harness
        // puts it back after the teardown.
        if (attemptIndex > 0 && Thread.currentThread().isInterrupted) {
            outcome =
                retryOutcome(
                    passed = false,
                    failure =
                        lastThrowable ?: error(
                            "the thread was interrupted between the attempts, but no failure was recorded",
                        ),
                    passedOnRetry = passedOnRetry,
                    interrupted = true,
                )
        } else {
            val attempt =
                runAttempt(
                    attempt = currentAttempt,
                    isLastAttempt = attemptIndex >= maxAttempts - 1,
                    test = test,
                    app = app,
                    dirs = dirs,
                    recorder = recorder,
                    ringBuffer = ringBuffer,
                    bundleCollector = bundleCollector,
                    checkA11y = checkA11y,
                )

            when (attempt) {
                AttemptOutcome.Passed -> {
                    if (currentAttempt > 1) passedOnRetry = true
                    outcome =
                        retryOutcome(
                            passed = true,
                            failure = null,
                            passedOnRetry = passedOnRetry,
                            interrupted = false,
                        )
                }

                is AttemptOutcome.Failed -> {
                    lastThrowable = attempt.failure

                    // An interrupt, a cancellation and a fatal error are not retried:
                    // the failure leaves the harness as it is, and the interrupt flag
                    // goes back on after the framework's teardown. An interrupt that
                    // happened *inside* the diagnostics counts too: the thread was
                    // interrupted, and a retry would run the next attempt on a
                    // thread that is still coming out of it.
                    if (!FailureClassification.isRetryable(attempt.failure) ||
                        attempt.interrupted ||
                        attemptIndex >= maxAttempts - 1
                    ) {
                        outcome =
                            retryOutcome(
                                passed = false,
                                failure = attempt.failure,
                                passedOnRetry = passedOnRetry,
                                interrupted = attempt.interrupted,
                            )
                    } else {
                        // The next attempt starts here. The seam is that moment: a
                        // test has to be able to interrupt the thread between the
                        // attempts, and the interrupt has to end the loop instead of
                        // being cleared away at the boundary.
                        beforeRetry(currentAttempt)
                    }
                }
            }
        }

        if (outcome != null) break
    }

    if (outcome != null) {
        return outcome
    }

    return exhaustedOutcome(passedOnRetry, lastThrowable, maxAttempts, failOnPassedAfterRetry)
}

/**
 * The verdict of a run whose attempts ran out without a definitive pass or fail.
 *
 * A test that passed on a retry is green unless the policy says otherwise. An
 * interrupt that arrived at the end of the last attempt is an interrupt of the
 * thread all the same — [retryOutcome] sees the flag and reports it, and the
 * harness puts the flag back after the teardown of the framework.
 */
private fun exhaustedOutcome(
    passedOnRetry: Boolean,
    lastThrowable: Throwable?,
    maxAttempts: Int,
    failOnPassedAfterRetry: Boolean,
): RetryOutcome {
    if (passedOnRetry && !failOnPassedAfterRetry) {
        return retryOutcome(
            passed = true,
            failure = null,
            passedOnRetry = true,
            interrupted = false,
        )
    }
    return retryOutcome(
        passed = false,
        failure =
            lastThrowable ?: error(
                "the harness ran $maxAttempts attempt(s) but neither executed the test body " +
                    "nor recorded a failure.",
            ),
        passedOnRetry = passedOnRetry,
        interrupted = false,
    )
}

/**
 * One attempt of the retry loop: the body, the diagnostics of a success and the
 * artifacts of a failure.
 *
 * The artifacts are collected here, while the scene is still alive — the
 * screenshot of a failure is the picture of a live window — and inside the
 * frame-clock scope, so that the frozen clock of the photograph is the clock the
 * restore puts back.
 */
@OptIn(ExperimentalTestApi::class)
@Suppress("LongParameterList") // One attempt needs the body and the diagnostics it owns.
private suspend fun DesktopComposeUiTest.runAttempt(
    attempt: Int,
    isLastAttempt: Boolean,
    test: suspend DesktopComposeUiTest.(Koin) -> Unit,
    app: Koin,
    dirs: DiagnosticsDirs,
    recorder: StepRecorder,
    ringBuffer: RingBufferLogWriter,
    bundleCollector: FailureBundleCollector,
    checkA11y: Boolean,
): AttemptOutcome {
    // The frame clock as this attempt found it. The failure path freezes it
    // to photograph the last frame, and the value is restored at the end of
    // the attempt — a retry that inherits a frozen clock waits for a frame
    // that never comes, and fails for a reason the diagnostics introduced.
    val autoAdvance = mainClock.autoAdvance
    var failure: Throwable? = null
    var outcome: AttemptOutcome? = null

    withRestoredFrameClock(
        autoAdvance = autoAdvance,
        restore = { mainClock.autoAdvance = it },
        report = { error ->
            failure?.addSuppressed(error)
                ?: println("[desktop-harness] the frame clock was not restored: $error")
        },
    ) {
        try {
            test(app)
            runPostBodyDiagnostics(
                test = this,
                checkA11y = checkA11y,
                dirs = dirs,
                currentAttempt = attempt,
                recorder = recorder,
            )
            outcome = AttemptOutcome.Passed
        } catch (e: CancellationException) {
            // A cancellation is not a failure of the test: it leaves the
            // harness as it is, and the bundle is not collected for it.
            throw e
        } catch (t: Throwable) {
            failure = t

            // The classification decides whether the bundle is collected at all
            // — a cancelled test and a fatal error are not collected.
            val interrupted = FailureClassification.isInterrupt(t)

            // The interrupt flag is cleared before the harness's own
            // failure-bundle work: the bundle interrupts this thread itself (the
            // watchdog), and a flag left set makes every blocking call inside the
            // bundle fail at once.
            if (interrupted) {
                Thread.interrupted()
            }

            // An interrupt that happens *inside* the diagnostics is an interrupt
            // of the thread all the same — the test is not retried because of
            // it, and the flag goes back on after the teardown.
            var interruptedByDiagnostics = false
            if (FailureClassification.collectsBundle(t)) {
                interruptedByDiagnostics =
                    collectFailureArtifacts(
                        failure = t,
                        testInstance = this,
                        app = app,
                        dirs = dirs,
                        attempt = attempt,
                        ringBuffer = ringBuffer,
                        recorder = recorder,
                        bundleCollector = bundleCollector,
                        attachToAllure = isLastAttempt,
                    )
            }
            // What the diagnostics left behind: the collection clears the flag
            // when an artifact is interrupted, so it has to be off here.
            InterruptProbe.flagAfterBundle = Thread.currentThread().isInterrupted

            outcome = AttemptOutcome.Failed(t, interrupted || interruptedByDiagnostics)
        }
    }

    return outcome ?: AttemptOutcome.Failed(
        error("the attempt ended without reporting a failure"),
        interrupted = false,
    )
}

/**
 * The artifacts of one failed attempt, collected while the scene is still alive.
 *
 * The bundle explains the failure and never replaces it: the failure keeps its
 * own type and message, and the artifacts ride along as suppressed exceptions.
 *
 * An interrupt of the diagnostics is reported and not thrown: the flag is
 * cleared for the teardown of the framework, the attempt is not retried, and
 * the harness puts the flag back after the teardown.
 *
 * @return Whether the collection was interrupted.
 */
@OptIn(ExperimentalTestApi::class)
@Suppress("LongParameterList") // Artifact collection receives every live scene resource once.
private suspend fun collectFailureArtifacts(
    failure: Throwable,
    testInstance: DesktopComposeUiTest,
    app: Koin,
    dirs: DiagnosticsDirs,
    attempt: Int,
    ringBuffer: RingBufferLogWriter,
    recorder: StepRecorder,
    bundleCollector: FailureBundleCollector,
    attachToAllure: Boolean,
): Boolean {
    // Bundle first: screenshot, FakeAppDatabase state and the Kermit ring-buffer,
    // written to the attempt's own directory.
    val bundle =
        bundleCollector.collect(
            dirs = dirs,
            testInstance = testInstance,
            app = app,
            attempt = attempt,
            kermitBuffer = ringBuffer,
            steps = recorder,
            highlightTag = recorder.lastFailedStepDetail(),
        )
    // The rest of the diagnostics hang on the failure. They are best-effort in
    // the same sense as the artifacts: an ordinary failure of one of them is a
    // gap in the report, and the report of the test still goes out. An
    // interrupt is not ordinary — it is an interrupt of the thread, and it is
    // reported rather than thrown: the flag is cleared for the teardown, the
    // attempt is not retried, and the flag goes back on after the teardown.
    var interrupted = bundle.interrupted
    try {
        bundle.addSuppressedTo(failure)

        // Last steps summary rides on the failure for CI visibility without
        // opening the bundle directory.
        val lastSteps = recorder.summary()
        if (lastSteps.isNotEmpty()) {
            failure.addSuppressed(AssertionError("Last steps:\n$lastSteps"))
        }

        // Then the semantics tree, attached to the failure rather than printed.
        // A `println` lands in stdout and gets lost when only the XML report is
        // read; a suppressed exception rides along with the stack trace in every
        // runner, which is the difference between re-running with a flag and
        // reading the report the run already produced.
        failure.addSuppressed(testInstance.semanticsTreeAtFailure())

        // If this is the attempt the report will show, its bundle is the one Allure
        // carries. Earlier attempts stay on disk only: a retry that passed must not
        // leave a failure attachment behind.
        if (attachToAllure) {
            // Best-effort: an ordinary failure of an attachment is a gap in the
            // report, and the report of the test still goes out. A cancellation
            // and an interrupt are not ordinary failures — they are not gaps.
            runBestEffortDiagnostic { bundle.attachToAllure() }
        }
    } catch (cancellation: CancellationException) {
        // The run was called off: a cancellation is not swallowed.
        throw cancellation
    } catch (diagnosticsFailure: Exception) {
        // An interrupt that escaped the diagnostics is an interrupt of the
        // thread all the same: the flag is cleared for the teardown, the
        // attempt is not retried, and the failure of the test stays the
        // failure of the test.
        if (!FailureClassification.isInterrupt(diagnosticsFailure)) {
            throw diagnosticsFailure
        }
        interrupted = true
        Thread.interrupted()
    }

    return interrupted
}

/**
 * Diagnostics that run after the test body succeeds, while the scene is alive.
 *
 * Extracted from [runDesktopAppTest] to keep the harness function readable; both
 * halves are best-effort — a diagnostics problem must not fail a passing test
 * (except the explicit opt-in fatal a11y mode).
 *
 * The best-effort policy is one policy: [runBestEffortDiagnostic] swallows an
 * ordinary failure and lets a cancellation, an `Error` and an interrupt
 * through. An interrupt that is swallowed here would report a test as passed
 * while the thread was interrupted — and the interrupt flag would reach the
 * teardown of the framework, which breaks when it is set.
 *
 * The accessibility check is intentionally non-fatal by default; violations go to
 * stdout and `a11y.txt`, and become fatal only with `-Dsingularity.test.a11y=fail`.
 *
 * The opt-in step-duration write (`-Dsingularity.test.steps=true`) records steps.txt
 * for passing tests too, so the timing profile covers the whole suite instead of
 * only failures.
 */
@OptIn(ExperimentalTestApi::class)
private fun runPostBodyDiagnostics(
    test: DesktopComposeUiTest,
    checkA11y: Boolean,
    dirs: DiagnosticsDirs,
    currentAttempt: Int,
    recorder: StepRecorder,
) {
    if (checkA11y) {
        val violations = runBestEffortDiagnostic { A11yChecker(test).scan() } ?: emptyList()
        if (violations.isNotEmpty()) {
            val a11yMessage =
                "A11y violations (${violations.size}):\n" +
                    violations.joinToString("\n")
            println(a11yMessage)
            // Write to diagnostics directory so it is available post-run.
            runBestEffortDiagnostic {
                val bundleDir = dirs.prepareAttemptDir(currentAttempt)
                java.io.File(bundleDir, "a11y.txt").writeText(a11yMessage)
            }
            // Re-throw as fatal if the system property demands it.
            if (System.getProperty("singularity.test.a11y") == "fail") {
                throw AssertionError(a11yMessage)
            }
        }
    }

    if (System.getProperty("singularity.test.steps") == "true") {
        runBestEffortDiagnostic {
            val dir = dirs.prepareAttemptDir(currentAttempt)
            java.io.File(dir, "steps.txt").writeText(recorder.format())
        }
    }

    // Opt-in regression baseline (-Dsingularity.test.baseline=true): on a PASSING
    // run, snapshot the screen + tag inventory as "last known good". The failure
    // path in FailureBundle then diffs against it. best-effort.
    if (System.getProperty("singularity.test.baseline") == "true") {
        runBestEffortDiagnostic {
            test.writeBaseline(dirs.baselineDir)
        }
    }
}
