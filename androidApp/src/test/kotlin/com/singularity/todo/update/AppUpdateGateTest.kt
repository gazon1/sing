@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.update

import com.singularity.todo.core.config.RemoteConfigPort
import com.singularity.todo.core.config.RemoteConfigSnapshot
import com.singularity.todo.core.config.UpdateStoreType
import com.singularity.todo.test.fakes.RecordingCrashReportingPort
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock

private const val RELEASES_URL = "https://github.com/gazon1/sing/releases"

/**
 * The gate's decision, exercised without Play Core and without an Activity.
 *
 * Every collaborator is a fake, and the Play fake answers with a suspending
 * call — because the defect these tests cover was a Task that had not
 * completed being read as an answer of "no update".
 *
 * The work is driven with `runCurrent()`, not `advanceUntilIdle()`: the gate's
 * scope is the background scope, and under coroutines-test 1.11
 * `advanceUntilIdle()` runs only the foreground events — it returns at once
 * when the only pending work is the background scope's. The failure mode is
 * silent: nothing throws, the assertion just sees nothing that happened.
 * `docs/decisions/coroutines-test-background-work-advance-until-idle.md`.
 *
 * The tests run on a scheduler of their own — see [gateTest]. `runTest`
 * without a context takes the scheduler of the mocked `Dispatchers.Main`, and
 * `UpdateDiGraphTest` mocks it for the whole class.
 */
@Tag("fast")
@ResourceLock(MAIN_DISPATCHER_LOCK)
class AppUpdateGateTest {
    // ── The happy path ────────────────────────────────────────────────────────

    @Test
    fun `an available update is offered and starts the cooldown`() =
        gateTest {
            val play = FakePlayClient(available = true)
            val host = FakePlayHost()
            val cooldown = FakeCooldown()
            val gate = gate(play, cooldown, scope = backgroundScope)

            gate.tryOfferUpdate(host)
            runCurrent()

            assertEquals(1, host.flowRequests)
            assertEquals(1, cooldown.records)
        }

    @Test
    fun `an update that may not run as a flexible one is not offered`() =
        gateTest {
            val play = FakePlayClient(available = true, flexible = false)
            val host = FakePlayHost()
            val gate = gate(play, FakeCooldown(), scope = backgroundScope, sideloadUpdateUrl = null)

            assertFalse(gate.checkAndOfferUpdate(host))
            assertEquals(0, host.flowRequests)
        }

    // ── Nothing to offer ──────────────────────────────────────────────────────

    @Test
    fun `a Play build with no update offers nothing`() =
        gateTest {
            val play = FakePlayClient(available = false)
            val host = FakePlayHost()
            val cooldown = FakeCooldown()
            val gate = gate(play, cooldown, scope = backgroundScope, sideloadUpdateUrl = null)

            gate.tryOfferUpdate(host)
            runCurrent()

            assertEquals(0, host.flowRequests)
            assertEquals(0, cooldown.records)
        }

    @Test
    fun `a sideload build falls back to the releases page`() =
        gateTest {
            val play = FakePlayClient(available = false)
            val host = FakePlayHost()
            val directUrl = FakeDirectUrlStore()
            val gate = gate(play, FakeCooldown(), directUrl = directUrl, scope = backgroundScope)

            assertTrue(gate.checkAndOfferUpdate(host))
            assertEquals(RELEASES_URL, directUrl.opened)
            assertEquals(0, host.flowRequests)
        }

    @Test
    fun `the cooldown keeps the offer away until it expires`() =
        gateTest {
            val play = FakePlayClient(available = true)
            val host = FakePlayHost()
            // A priority below the immediate threshold, and a cooldown that has
            // not expired: nothing is offered, and the cooldown is not touched.
            val cooldown = FakeCooldown(days = 1)
            val gate =
                gate(
                    play,
                    cooldown,
                    scope = backgroundScope,
                    priority = AppUpdateGate.SHOW_IMMEDIATELY_THRESHOLD - 1,
                )

            gate.tryOfferUpdate(host)
            runCurrent()

            assertEquals(0, host.flowRequests)
            assertEquals(0, cooldown.records)
        }

    // ── The Task has not answered ─────────────────────────────────────────────

    @Test
    fun `a check that is still pending is not read as no update`() =
        gateTest {
            val answer = CompletableDeferred<Unit>()
            val play = FakePlayClient(available = true, pending = answer)
            val host = FakePlayHost()
            val gate = gate(play, FakeCooldown(), scope = backgroundScope, sideloadUpdateUrl = null)

            val offer = async { gate.checkAndOfferUpdate(host) }
            runCurrent()

            // The check has not answered yet, so nothing is offered — and
            // nothing is refused either.
            assertEquals(0, host.flowRequests)

            answer.complete(Unit)
            assertTrue(offer.await())
            assertEquals(1, host.flowRequests)
        }

    @Test
    fun `a failed check offers nothing and is retried`() =
        gateTest {
            val play = FakePlayClient(failure = IllegalStateException("the Play Task failed"))
            val host = FakePlayHost()
            val cooldown = FakeCooldown()
            val gate = gate(play, cooldown, scope = backgroundScope, sideloadUpdateUrl = null)

            gate.tryOfferUpdate(host)
            runCurrent()

            assertEquals(0, host.flowRequests)
            assertEquals(0, cooldown.records)

            // The next resume checks again: the failure was not remembered as
            // an answer.
            gate.tryOfferUpdate(host)
            runCurrent()
            assertEquals(2, play.stateRequests)
        }

    @Test
    fun `the resume does not wait for the answer Play has not given yet`() =
        gateTest {
            val answer = CompletableDeferred<Unit>()
            val play = FakePlayClient(available = true, pending = answer)
            val host = FakePlayHost()
            val gate = gate(play, FakeCooldown(), scope = backgroundScope, sideloadUpdateUrl = null)

            // The Activity's resume asks and carries on. The check is a Task,
            // and the caller is not held while Play thinks: the check used to
            // be read through `Task.result`, which blocks the thread it is
            // read on until the Task completes — on the main thread, on every
            // resume.
            gate.tryOfferUpdate(host)
            runCurrent()

            // The answer has not come, so there is nothing to offer yet.
            assertEquals(0, host.flowRequests)

            // It comes, and the offer is made then — after the resume, not
            // during it.
            answer.complete(Unit)
            runCurrent()
            assertEquals(1, host.flowRequests)
        }

    // ── The failure nobody would see ─────────────────────────────────────────

    @Test
    fun `a failed check reaches crash reporting in the build that ships`() =
        gateTest {
            // The shipped build: it carries the sideload fallback URL, so the
            // log line is a debug one — and a failure that only ever reaches
            // a debug line is a failure nobody fixes. The report does not
            // depend on the channel the build happens to use.
            val play = FakePlayClient(failure = IllegalStateException("the Play Task failed"))
            val reporter = RecordingCrashReportingPort()
            val gate =
                gate(
                    play,
                    FakeCooldown(),
                    scope = backgroundScope,
                    crashReporter = reporter,
                )

            gate.tryOfferUpdate(FakePlayHost())
            runCurrent()

            assertEquals(1, reporter.reports.size)
            assertEquals(AppUpdateGate.PLAY_CHECK_FAILED_ISSUE_KEY, reporter.reports.first().second)
            // The original throwable travels whole: the stack trace is what
            // makes the report worth reading.
            assertTrue(reporter.reports.first().first is IllegalStateException)
        }

    @Test
    fun `a failed check is reported once per process`() =
        gateTest {
            // The check is retried on every resume, and the sideload build's
            // check fails on every one of them. One report per process is
            // what makes the failure visible without turning every resume
            // into an event.
            val play = FakePlayClient(failure = IllegalStateException("the Play Task failed"))
            val reporter = RecordingCrashReportingPort()
            val gate =
                gate(
                    play,
                    FakeCooldown(),
                    scope = backgroundScope,
                    crashReporter = reporter,
                )

            gate.tryOfferUpdate(FakePlayHost())
            runCurrent()
            gate.tryOfferUpdate(FakePlayHost())
            runCurrent()

            assertEquals(2, play.stateRequests)
            assertEquals(1, reporter.reports.size)
        }

    @Test
    fun `a failed check on a Play build is reported too`() =
        gateTest {
            val play = FakePlayClient(failure = IllegalStateException("the Play Task failed"))
            val reporter = RecordingCrashReportingPort()
            val gate =
                gate(
                    play,
                    FakeCooldown(),
                    scope = backgroundScope,
                    sideloadUpdateUrl = null,
                    crashReporter = reporter,
                )

            gate.tryOfferUpdate(FakePlayHost())
            runCurrent()

            assertEquals(1, reporter.reports.size)
            assertEquals(AppUpdateGate.PLAY_CHECK_FAILED_ISSUE_KEY, reporter.reports.first().second)
        }

    // ── The Activity went away ───────────────────────────────────────────────

    @Test
    fun `a destroyed Activity is not offered the flow`() =
        gateTest {
            val play = FakePlayClient(available = true)
            val dead = FakePlayHost(isAlive = false)
            val cooldown = FakeCooldown()
            val gate = gate(play, cooldown, scope = backgroundScope, sideloadUpdateUrl = null)

            gate.tryOfferUpdate(dead)
            runCurrent()

            assertEquals(0, dead.flowRequests)
            assertEquals(0, cooldown.records)
        }

    @Test
    fun `the offer reaches the Activity that is alive after a recreation`() =
        gateTest {
            val play = FakePlayClient(available = true)
            val gate = gate(play, FakeCooldown(), scope = backgroundScope, sideloadUpdateUrl = null)

            // The first Activity is gone by the time the check answers.
            val dead = FakePlayHost(isAlive = false)
            assertFalse(gate.checkAndOfferUpdate(dead))

            // The recreated Activity is offered the update.
            val alive = FakePlayHost()
            assertTrue(gate.checkAndOfferUpdate(alive))
            assertEquals(1, alive.flowRequests)
        }

    // ── The offer itself ──────────────────────────────────────────────────────

    @Test
    fun `a refused offer starts the cooldown — the dialog was shown`() =
        gateTest {
            val play = FakePlayClient(available = true)
            val host = FakePlayHost(result = PlayUpdateFlowResult.Declined)
            val cooldown = FakeCooldown()
            val gate = gate(play, cooldown, scope = backgroundScope, sideloadUpdateUrl = null)

            gate.tryOfferUpdate(host)
            runCurrent()

            assertEquals(1, host.flowRequests)
            // The dialog was in front of the user. Asking again on the next
            // resume is the re-prompt loop the cooldown exists to prevent.
            assertEquals(1, cooldown.records)
        }

    @Test
    fun `a flow that never started does not start the cooldown`() =
        gateTest {
            val play = FakePlayClient(available = true)
            val host = FakePlayHost(result = PlayUpdateFlowResult.Failed)
            val cooldown = FakeCooldown()
            val gate = gate(play, cooldown, scope = backgroundScope, sideloadUpdateUrl = null)

            gate.tryOfferUpdate(host)
            runCurrent()

            assertEquals(1, host.flowRequests)
            // Nothing was shown, so nothing is owed a cooldown.
            assertEquals(0, cooldown.records)
        }

    // ── The dialog and the session ─────────────────────────────────────────────────────────

    @Test
    fun `an offer made in this session is not made again`() =
        gateTest {
            val play = FakePlayClient(available = true)
            val host = FakePlayHost()
            val cooldown = FakeCooldown()
            // The default priority is the immediate one — the priority that
            // skips the cooldown.
            val gate = gate(play, cooldown, scope = backgroundScope, sideloadUpdateUrl = null)

            assertTrue(gate.checkAndOfferUpdate(host))
            assertEquals(1, host.flowRequests)
            assertEquals(1, cooldown.records)

            // The next resume asks again. The user has just closed the dialog,
            // and asking them again is the re-prompt loop the cooldown is
            // there to prevent — the immediate priority does not override it.
            assertFalse(gate.checkAndOfferUpdate(host))
            assertEquals(1, host.flowRequests)
            assertEquals(1, cooldown.records)
        }

    @Test
    fun `an offer that is on the screen is not joined by a second one`() =
        gateTest {
            val play = FakePlayClient(available = true)
            val dialog = CompletableDeferred<Unit>()
            val host = FakePlayHost(pending = dialog)
            val cooldown = FakeCooldown()
            val gate = gate(play, cooldown, scope = backgroundScope, sideloadUpdateUrl = null)

            val first = async { gate.checkAndOfferUpdate(host) }
            runCurrent()
            assertEquals(1, host.flowRequests)

            // The app resumes while Play's dialog is still on the screen: the
            // first flow has not answered yet, so the cooldown it will record
            // is not there to keep the second dialog away.
            assertFalse(gate.checkAndOfferUpdate(host))
            assertEquals(1, host.flowRequests)

            dialog.complete(Unit)
            assertTrue(first.await())
            assertEquals(1, cooldown.records)
        }

    // ── The channel that could have answered ────────────────────────────────────────

    @Test
    fun `a build Play did not install has no Play state to fail`() =
        gateTest {
            // The sideload build: the configuration may well name Play, but
            // Play installed nothing and has no state to report. Its check
            // fails on every resume, and that is not a failure to warn about.
            val gate = gate(FakePlayClient(), FakeCooldown(), scope = backgroundScope)

            assertFalse(gate.playCouldHaveAnswered())
        }

    @Test
    fun `a build Play installed could have answered even with a sideload fallback`() =
        gateTest {
            // The fallback URL says what this build does when Play has
            // nothing to offer; it does not say who installed it. A build
            // that Play installed can carry a fallback all the same, and its
            // failing check is a failure worth a warning.
            val gate =
                gate(
                    FakePlayClient(),
                    FakeCooldown(),
                    scope = backgroundScope,
                    installSource = FakeInstallSource(byPlay = true),
                )

            assertTrue(gate.playCouldHaveAnswered())
        }

    @Test
    fun `the build that ships answers the question`() =
        gateTest {
            // The configuration that ships: the sideload fallback URL is
            // there, and the package manager says who installed the build.
            // The fallback URL is not the answer — the install source is —
            // so the branch that warns about a failed Play check is
            // reachable in this configuration too.
            val gate =
                gate(
                    FakePlayClient(),
                    FakeCooldown(),
                    scope = backgroundScope,
                    storeType = UpdateStoreType.GOOGLE_PLAY,
                    sideloadUpdateUrl = RELEASES_URL,
                    installSource = FakeInstallSource(byPlay = true),
                )

            assertTrue(gate.playCouldHaveAnswered())
        }

    @Test
    fun `the configured channel does not say who installed the build`() =
        gateTest {
            // The configuration names the channel a new offer goes to. It
            // says nothing about what can be read from Play: a build that
            // Play installed can be configured to offer through another
            // store, and its failing Play check is still worth a warning.
            val gate =
                gate(
                    FakePlayClient(),
                    FakeCooldown(),
                    scope = backgroundScope,
                    storeType = UpdateStoreType.RUSTORE,
                    installSource = FakeInstallSource(byPlay = true),
                )

            assertTrue(gate.playCouldHaveAnswered())
        }

    // ── The stores other than Play ────────────────────────────────────────────

    @Test
    fun `a RuStore offer starts the cooldown`() =
        gateTest {
            val store = FakeStore()
            val cooldown = FakeCooldown()
            val gate =
                gate(
                    FakePlayClient(),
                    cooldown,
                    scope = backgroundScope,
                    storeType = UpdateStoreType.RUSTORE,
                    store = store,
                )

            assertTrue(gate.checkAndOfferUpdate(FakePlayHost()))

            assertEquals(1, store.offers)
            // The store opened the page: the user was offered the update.
            assertEquals(1, cooldown.records)
        }

    @Test
    fun `an offer the RuStore store could not make does not start the cooldown`() =
        gateTest {
            val store = FakeStore(result = false)
            val cooldown = FakeCooldown()
            val gate =
                gate(
                    FakePlayClient(),
                    cooldown,
                    scope = backgroundScope,
                    storeType = UpdateStoreType.RUSTORE,
                    store = store,
                )

            assertFalse(gate.checkAndOfferUpdate(FakePlayHost()))

            assertEquals(1, store.offers)
            // No page was opened, so nothing was shown to the user and
            // nothing is owed a cooldown.
            assertEquals(0, cooldown.records)
        }

    @Test
    fun `a page that did not open does not start the cooldown`() =
        gateTest {
            val directUrl = FakeDirectUrlStore(result = false)
            val cooldown = FakeCooldown()
            val gate =
                gate(
                    FakePlayClient(),
                    cooldown,
                    scope = backgroundScope,
                    storeType = UpdateStoreType.DIRECT_URL,
                    directUrl = directUrl,
                )

            assertFalse(gate.checkAndOfferUpdate(FakePlayHost()))

            assertEquals(RELEASES_URL, directUrl.opened)
            // The browser never opened, so no offer was made.
            assertEquals(0, cooldown.records)
        }

    @Test
    fun `a sideload fallback page that did not open does not start the cooldown`() =
        gateTest {
            // The shipped build's own path: the configuration names Play,
            // Play has nothing for this build, and the releases page is the
            // fallback. When the browser does not open it, no page was shown
            // — and nothing is owed a cooldown.
            val play = FakePlayClient(available = false)
            val directUrl = FakeDirectUrlStore(result = false)
            val cooldown = FakeCooldown()
            val gate =
                gate(
                    play,
                    cooldown,
                    scope = backgroundScope,
                    directUrl = directUrl,
                )

            assertFalse(gate.checkAndOfferUpdate(FakePlayHost()))

            assertEquals(RELEASES_URL, directUrl.opened)
            assertEquals(0, cooldown.records)
        }

    // ── The download finished ─────────────────────────────────────────────────

    @Test
    fun `a downloaded update is completed so the user can install it`() =
        gateTest {
            val play = FakePlayClient(available = true, downloaded = true)
            val host = FakePlayHost()
            val gate = gate(play, FakeCooldown(), scope = backgroundScope, sideloadUpdateUrl = null)

            gate.checkAndOfferUpdate(host)

            assertEquals(1, play.completions)
            // The install prompt and a new offer are two dialogs competing
            // for the same attention; the completion is the one the user is
            // waiting for.
            assertEquals(0, host.flowRequests)
        }

    @Test
    fun `a downloaded update is completed even when the priority forbids an offer`() =
        gateTest {
            val play = FakePlayClient(available = true, downloaded = true)
            val host = FakePlayHost()
            val gate =
                gate(
                    play,
                    FakeCooldown(),
                    scope = backgroundScope,
                    priority = AppUpdateGate.SHOW_IMMEDIATELY_THRESHOLD - 1,
                    sideloadUpdateUrl = null,
                )

            gate.checkAndOfferUpdate(host)

            // The download is the end of an offer the user already accepted;
            // the priority governs new offers, not finishing that one.
            assertEquals(1, play.completions)
            assertEquals(0, host.flowRequests)
        }

    @Test
    fun `a downloaded update is completed even while the cooldown is running`() =
        gateTest {
            val play = FakePlayClient(available = true, downloaded = true)
            val host = FakePlayHost()
            val gate =
                gate(
                    play,
                    FakeCooldown(days = 1),
                    scope = backgroundScope,
                    priority = AppUpdateGate.SHOW_IMMEDIATELY_THRESHOLD - 1,
                    sideloadUpdateUrl = null,
                )

            gate.checkAndOfferUpdate(host)

            assertEquals(1, play.completions)
        }

    @Test
    fun `an update that did not download is not completed`() =
        gateTest {
            val play = FakePlayClient(available = true, downloaded = false)
            val host = FakePlayHost()
            val gate = gate(play, FakeCooldown(), scope = backgroundScope, sideloadUpdateUrl = null)

            gate.checkAndOfferUpdate(host)

            assertEquals(0, play.completions)
        }

    @Test
    fun `a downloaded update is completed whatever store the configuration names`() =
        gateTest {
            val play = FakePlayClient(available = true, downloaded = true)
            val host = FakePlayHost()
            val directUrl = FakeDirectUrlStore()
            val gate =
                gate(
                    play,
                    FakeCooldown(),
                    scope = backgroundScope,
                    storeType = UpdateStoreType.DIRECT_URL,
                    directUrl = directUrl,
                )

            gate.checkAndOfferUpdate(host)

            // The store type says where a *new* offer goes. It does not say
            // whether the offer the user already accepted can be finished:
            // a build that Play installed has to be able to complete the
            // download Play made, whatever the configuration points at today.
            assertEquals(1, play.completions)
            // The install prompt and a new offer are two dialogs competing
            // for the same attention.
            assertEquals(0, host.flowRequests)
            assertEquals(null, directUrl.opened)
        }

    // ── The scheduler the test runs on ────────────────────────────────────────

    @Test
    fun `the gate test does not take the scheduler of the mocked main dispatcher`() {
        val main = StandardTestDispatcher()
        Dispatchers.setMain(main)
        try {
            var scopeScheduler: TestCoroutineScheduler? = null
            gateTest { scopeScheduler = testScheduler }

            assertNotSame(main.scheduler, scopeScheduler)
        } finally {
            Dispatchers.resetMain()
        }
    }

    // ── The fakes ─────────────────────────────────────────────────────────────

    /**
     * The test's own scheduler.
     *
     * `runTest` without a context takes the scheduler of the mocked
     * `Dispatchers.Main` — under coroutines-test 1.11 `StandardTestDispatcher`
     * with no scheduler of its own adopts `TestMainDispatcher`'s current one,
     * which is the scheduler of whichever dispatcher `Dispatchers.setMain`
     * was given. `UpdateDiGraphTest` mocks it for the whole class, and
     * JUnit runs the two classes at the same time, so the gate's background
     * work lands in the *other* test's queue: the other thread can take the
     * event and run it while this thread asserts, and the assertion then sees
     * an offer that had not happened yet.
     *
     * The failure is intermittent and it reads like a broken gate — the CI
     * run of 2026-12-11 failed exactly that way, with the offer missing and
     * nothing thrown.
     *
     * Pinning the scheduler makes the test independent of the global state:
     * a dispatcher that is given a scheduler of its own never consults the
     * global one, so the gate's work stays in this test's queue whatever
     * `Dispatchers.Main` is mocked to. The lock on the class keeps the mocked
     * main dispatcher from being replaced under another test's feet.
     */
    private fun gateTest(body: suspend TestScope.() -> Unit) {
        val scheduler = TestCoroutineScheduler()
        runTest(StandardTestDispatcher(scheduler)) { body() }
    }

    private fun gate(
        play: FakePlayClient,
        cooldown: FakeCooldown,
        scope: CoroutineScope,
        priority: Int = AppUpdateGate.SHOW_IMMEDIATELY_THRESHOLD,
        storeType: UpdateStoreType = UpdateStoreType.GOOGLE_PLAY,
        sideloadUpdateUrl: String? = RELEASES_URL,
        directUrl: FakeDirectUrlStore = FakeDirectUrlStore(),
        store: FakeStore = FakeStore(),
        installSource: FakeInstallSource = FakeInstallSource(),
        crashReporter: RecordingCrashReportingPort = RecordingCrashReportingPort(),
    ): AppUpdateGate =
        AppUpdateGate(
            playClient = play,
            ruStore = store,
            directUrlStore = directUrl,
            remoteConfigPort = FakeRemoteConfig(snapshot(priority, storeType)),
            cooldown = cooldown,
            installSource = installSource,
            crashReporter = crashReporter,
            scope = scope,
            sideloadUpdateUrl = sideloadUpdateUrl,
        )

    private fun snapshot(
        priority: Int,
        storeType: UpdateStoreType,
    ): RemoteConfigSnapshot =
        RemoteConfigSnapshot(
            schemaVersion = RemoteConfigSnapshot.CURRENT_SCHEMA_VERSION,
            fetchedAtEpochMillis = 0L,
            minSupportedVersion = null,
            maintenanceBanner = null,
            updatePriority = priority,
            updateStoreType = storeType,
        )
}

private class FakePlayClient(
    private val available: Boolean = false,
    private val flexible: Boolean = true,
    private val downloaded: Boolean = false,
    private val failure: Throwable? = null,
    private val pending: CompletableDeferred<Unit>? = null,
) : PlayUpdateClient {
    var stateRequests = 0
        private set

    var completions = 0
        private set

    override suspend fun updateState(): PlayUpdateState {
        stateRequests++
        pending?.await()
        failure?.let { throw it }
        return PlayUpdateState(
            updateAvailable = available,
            flexibleAllowed = flexible,
            downloadCompleted = downloaded,
        )
    }

    override suspend fun completeDownloadedUpdate() {
        completions++
    }
}

private class FakePlayHost(
    override val isAlive: Boolean = true,
    private val result: PlayUpdateFlowResult = PlayUpdateFlowResult.Accepted,
    private val pending: CompletableDeferred<Unit>? = null,
) : PlayUpdateHost {
    var flowRequests = 0
        private set

    override suspend fun startUpdateFlow(): PlayUpdateFlowResult {
        flowRequests++
        pending?.await()
        return result
    }
}

private class FakeCooldown(private val days: Long = Long.MAX_VALUE) : UpdateCooldown {
    var records = 0
        private set

    override fun daysSinceLastOffer(): Long = days

    override fun recordUpdateOffered() {
        records++
    }
}

private class FakeStore(private val result: Boolean = true) : UpdateStorePort {
    var offers = 0
        private set

    override suspend fun offerUpdate(): Boolean {
        offers++
        return result
    }
}

private class FakeDirectUrlStore(private val result: Boolean = true) : DirectUrlStore {
    var opened: String? = null
        private set

    override fun open(url: String): Boolean {
        opened = url
        return result
    }
}

/** The install source, as the package manager would answer it. */
private class FakeInstallSource(private val byPlay: Boolean = false) : InstallSourcePort {
    override fun installedByPlay(): Boolean = byPlay
}

private class FakeRemoteConfig(private val snapshot: RemoteConfigSnapshot) : RemoteConfigPort {
    private val state = MutableStateFlow(snapshot)

    override suspend fun snapshot(): RemoteConfigSnapshot = snapshot

    override suspend fun refresh(): Result<RemoteConfigSnapshot> = Result.success(snapshot)

    override fun observe(): StateFlow<RemoteConfigSnapshot> = state
}
