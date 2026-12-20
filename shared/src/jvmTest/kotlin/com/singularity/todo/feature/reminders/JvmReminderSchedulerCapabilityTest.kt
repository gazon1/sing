package com.singularity.todo.feature.reminders

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.notifications.JvmNotifier
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeNotifier
import com.singularity.todo.test.fakes.FakeReminderRepository
import com.singularity.todo.test.fakes.TestUsers
import com.singularity.todo.test.helpers.binaryIsOnPath
import com.singularity.todo.test.helpers.commandSucceeds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The Desktop reminder contract, on a host that has `systemd --user`.
 *
 * ## What changed and what did not
 *
 * The scheduler used to be three no-ops. It is now a real `systemd --user` backend, and
 * this file moved with it — but the *refusal* half of the contract is unchanged and is
 * the part worth reading twice, because it is now conditional rather than constant.
 *
 * `isSupported` was `false` on every Desktop, unconditionally. It is now the conjunction
 * of two host facts: a `systemd --user` session exists, and `notify-send` can display
 * something. A container, a CI runner, or an SSH session satisfies neither. If that
 * conjunction were ever collapsed to a constant, this file would be asserting a lie.
 *
 * ## The defect this still pins
 *
 * A caller that writes a reminder row and arms no timer has told the user a lie that the
 * UI renders as a working reminder forever. Two independent guards prevent it:
 * [isSupported], which callers are meant to read before persisting, and the throw from
 * [schedule], which they cannot miss silently if they forget. Both are tested here, and
 * the asymmetry between arming and cancelling is tested explicitly, because it is the
 * part most likely to be "tidied up" by someone assuming the three methods should match.
 */
@Tag("fast")
@Suppress("LargeClass")
class JvmReminderSchedulerCapabilityTest {
    private val clock = FakeClock()

    /** Records the argv it was handed; returns the exit code the scenario needs. */
    private class RecordingRunner(
        private val exit: Int = 0,
        private val exitFor: (List<String>, List<List<String>>) -> Int? = { _, _ -> null },
        /**
         * Optional suspendable gate invoked before a call is recorded. A test can park one
         * in-flight operation mid-sequence (e.g. after its stops, before its create) by awaiting a
         * [CompletableDeferred], without real delays. Gates must be non-blocking for every call the
         * test does not intend to hold.
         */
        private val onCall: (suspend (List<String>) -> Unit)? = null,
    ) {
        val calls = mutableListOf<List<String>>()

        suspend fun run(argv: List<String>): Int {
            onCall?.invoke(argv)
            val callsBefore = calls.toList()
            calls += argv
            return exitFor(argv, callsBefore) ?: exit
        }
    }

    /** Coarse call kind used to assert serialized stop/start ordering without brittleness. */
    private fun callLabel(argv: List<String>): String =
        when {
            argv.firstOrNull() == "systemd-run" -> "create"

            argv.take(3) == listOf("systemctl", "--user", "stop") &&
                argv.getOrNull(3)?.endsWith(".timer") == true -> "stop-timer"

            argv.take(3) == listOf("systemctl", "--user", "stop") &&
                argv.getOrNull(3)?.endsWith(".service") == true -> "stop-service"

            else -> argv.joinToString(" ")
        }

    private fun scheduler(
        runner: RecordingRunner = RecordingRunner(),
        systemdPresent: Boolean = true,
        notifier: FakeNotifier = FakeNotifier(supported = true),
        repo: FakeReminderRepository = FakeReminderRepository(),
    ) = JvmReminderScheduler(
        clock = clock,
        reminderRepo = repo,
        notifier = notifier,
        sessionBusAddress = "unix:path=/run/user/1000/bus",
        launcherPath = "/usr/bin/singularity-todo",
        runCommand = { argv -> runner.run(argv) },
        // Both halves of the scheduling capability. The binary is immutable and the user
        // manager is not, so they are injected separately — one flag for the host that
        // has systemd, one for the manager that answers.
        hostCapability =
            SystemdHostCapability(
                installed = { systemdPresent },
                managerReachable = { systemdPresent },
            ),
    )

    private fun reminder(
        fireAt: Long = clock.now().toEpochMilliseconds() + 3600_000L,
        taskId: TaskId = TaskId("t1"),
        userId: UserId = UserId("u1"),
    ) = Reminder(
        id = ReminderId.generate(),
        taskId = taskId,
        userId = userId,
        type = ReminderType.Gentle,
        offsetMinutes = 15,
        fireAt = fireAt,
        recurringPattern = null,
    )

    // ─── The conjunction ───────────────────────────────────────────────────────

    /**
     * Both halves are load-bearing.
     *
     * systemd alone would arm a timer whose `notify-send` finds no bus and exits
     * non-zero — a reminder that fires and displays nothing, which is worse than one that
     * never fires because the user at least knows it is missing. `notify-send` alone
     * cannot arm anything at all.
     */
    @Test
    fun `support requires both systemd and a working notifier`() {
        assertTrue(
            scheduler(systemdPresent = true, notifier = FakeNotifier(supported = true)).isSupported,
            "a normal desktop session must arm reminders",
        )
        assertFalse(
            scheduler(systemdPresent = false, notifier = FakeNotifier(supported = true)).isSupported,
            "without a systemd user session there is nothing to arm",
        )
        assertFalse(
            scheduler(systemdPresent = true, notifier = FakeNotifier(supported = false)).isSupported,
            "arming a timer nothing can display is the defect, not the fix",
        )
    }

    /**
     * The real capability probe must agree with the host it is talking about.
     *
     * Sibling to the notifier's host-probe check: the expected answer is derived by
     * lookup and by independent `--version` runs (a different mechanism than the
     * production probes, which go through [Subprocess.runQuietly]), so agreement is
     * evidence rather than a restatement. On a host with or without systemd / notify-send
     * the assertion still holds and still says something, so it skips nothing.
     */
    @Test
    fun `the real capability probe agrees with the host's systemd user manager and notifier`() {
        val expectedSystemd = systemdAvailable()
        val expectedNotifier = notifySendAvailable()
        val expected = expectedSystemd && expectedNotifier
        val probed =
            JvmReminderScheduler(
                clock = clock,
                reminderRepo = FakeReminderRepository(),
                notifier = JvmNotifier(),
            ).isSupported

        assertEquals(
            expected,
            probed,
            "the scheduler probe answered $probed but the host oracle answered " +
                "systemd=$expectedSystemd notifier=$expectedNotifier (combined=$expected). " +
                "Expected values are derived by PATH lookup and independent queries for " +
                "systemd-run (--user --version) plus systemctl --user show-environment, and " +
                "notify-send (--version), not by the production probe helper.",
        )
    }

    @Test
    fun `systemd binary without a usable user manager is not supported`() =
        runTest {
            val runner = RecordingRunner()
            val scheduler =
                JvmReminderScheduler(
                    clock = clock,
                    reminderRepo = FakeReminderRepository(),
                    notifier = FakeNotifier(supported = true),
                    sessionBusAddress = "unix:path=/run/user/1000/bus",
                    launcherPath = REMINDER_LAUNCHER_PATH,
                    runCommand = { argv -> runner.run(argv) },
                    // The binary is installed; the manager does not answer. The two halves
                    // have different lifetimes, so they are injected separately.
                    hostCapability =
                        SystemdHostCapability(
                            installed = { true },
                            managerReachable = {
                                probeUserManagerReachable { argv ->
                                    when (argv) {
                                        listOf("systemctl", "--user", "show-environment") -> 1
                                        else -> 1
                                    }
                                }
                            },
                        ),
                )

            assertFalse(
                scheduler.isSupported,
                "an installed systemd-run binary is not enough when the user manager is unavailable",
            )
            val thrown = assertFailsWith<RemindersUnsupportedException> { scheduler.schedule(reminder()) }
            assertEquals("schedule a reminder", thrown.operation)
            assertTrue(runner.calls.isEmpty(), "unsupported host must not arm timers")
        }

    /**
     * A hung user manager is a timeout, and a timeout is a failed probe — never a false
     * positive. The bounded runner reports the non-zero timeout sentinel (-1) when
     * `systemctl --user show-environment` does not answer and the child is destroyed; the
     * probe turns that into "unsupported" and the scheduler must not arm. The probe runner is
     * injected, so this needs no real systemd, D-Bus, notify-send or real delay.
     */
    @Test
    fun `a timed-out user manager probe is not treated as available`() =
        runTest {
            val runner = RecordingRunner()
            val scheduler =
                JvmReminderScheduler(
                    clock = clock,
                    reminderRepo = FakeReminderRepository(),
                    notifier = FakeNotifier(supported = true),
                    sessionBusAddress = "unix:path=/run/user/1000/bus",
                    launcherPath = REMINDER_LAUNCHER_PATH,
                    runCommand = { argv -> runner.run(argv) },
                    // The binary is installed; the manager does not answer in time.
                    hostCapability =
                        SystemdHostCapability(
                            installed = { true },
                            managerReachable = {
                                probeUserManagerReachable { argv ->
                                    when (argv) {
                                        listOf("systemctl", "--user", "show-environment") -> -1
                                        else -> -1
                                    }
                                }
                            },
                        ),
                )

            assertFalse(scheduler.isSupported, "a timed-out probe must not report the manager available")
            assertFailsWith<RemindersUnsupportedException> { scheduler.schedule(reminder()) }
            assertTrue(runner.calls.isEmpty(), "a timed-out host must not arm timers")
        }

    private fun systemdAvailable(): Boolean =
        binaryIsOnPath("systemd-run") &&
            binaryIsOnPath("systemctl") &&
            commandSucceeds("systemd-run", "--user", "--version") &&
            commandSucceeds("systemctl", "--user", "show-environment")

    private fun notifySendAvailable(): Boolean =
        binaryIsOnPath("notify-send") && commandSucceeds("notify-send", "--version")

    // ─── Refusal ───────────────────────────────────────────────────────────────

    /**
     * The declared flag is what callers are meant to read; the throw is the backstop for
     * the ones that forget.
     *
     * A host that cannot arm anything must still throw rather than return normally: a
     * caller that returns successfully believes it has scheduled something, and the user
     * gets a reminder that never fires with no indication anything is wrong.
     */
    @Test
    fun `schedule refuses rather than silently doing nothing`() =
        runTest {
            val runner = RecordingRunner()
            val scheduler = scheduler(runner = runner, systemdPresent = false)

            val thrown =
                assertFailsWith<RemindersUnsupportedException> {
                    scheduler.schedule(reminder())
                }

            assertEquals(
                "schedule a reminder",
                thrown.operation,
                "the exception must name the operation, so a caller can tell which seam was inert",
            )
            assertTrue(
                runner.calls.isEmpty(),
                "an unsupported host must not shell out and hope",
            )
        }

    /**
     * A `systemd-run` that fails is a reminder that was never armed.
     *
     * This is the case a naive implementation gets wrong in the most damaging direction:
     * it logs the non-zero exit and returns, and the caller reports success to a user who
     * is relying on the alarm. It is also the failure the deleted `at` backend used to
     * paper over by firing the reminder *immediately* instead.
     */
    @Test
    fun `a failed systemd-run throws rather than reporting a reminder as armed`() =
        runTest {
            // Only the arming (systemd-run) fails. The pre-arm stop/is-active calls model a
            // reachable manager (stop succeeds), so stopUnitOrThrow does not fail closed first.
            // A blunt `exit = 1` for every command would also make is-active look like manager
            // uncertainty and trip the fail-closed stop path instead of the arm-failure path.
            val runner =
                RecordingRunner(
                    exitFor = { argv, _ -> if (argv.firstOrNull() == "systemd-run") 1 else 0 },
                )
            val scheduler = scheduler(runner = runner)

            val thrown = assertFailsWith<IllegalStateException> { scheduler.schedule(reminder()) }

            assertTrue(
                thrown.message?.contains("was NOT scheduled") == true,
                "the message must say the reminder is not scheduled, got: ${thrown.message}",
            )
        }

    /**
     * Reschedule is not atomic: the old unit is stopped before the replacement is created.
     *
     * If the replacement `systemd-run` fails, the failure must propagate to the caller so
     * the caller does not report a successful arm. The code must not paper over it and
     * must not post an immediate notification.
     */
    @Test
    fun `failed reschedule propagates error after stopping the old unit`() =
        runTest {
            val runner =
                RecordingRunner(
                    exitFor = { argv, callsBefore ->
                        // First systemd-run succeeds (initial arm). Second fails (reschedule).
                        val isStart = argv.firstOrNull() == "systemd-run"
                        val startCount = callsBefore.count { it.firstOrNull() == "systemd-run" } + if (isStart) 1 else 0
                        if (isStart && startCount == 2) 1 else 0
                    },
                )
            val notifier = FakeNotifier(supported = true)
            val scheduler = scheduler(runner = runner, notifier = notifier)
            val reminder = reminder(fireAt = 1_800_000_000_000L)

            scheduler.schedule(reminder)

            val thrown =
                assertFailsWith<IllegalStateException> {
                    scheduler.schedule(reminder.copy(fireAt = 1_800_003_600_000L))
                }

            assertTrue(
                thrown.message?.contains("was NOT scheduled") == true,
                "failure must be explicit: ${thrown.message}",
            )
            assertRescheduleStopsBetweenArms(runner.calls, unitName(reminder.userId, reminder.id))
            val startCalls = runner.calls.filter { it.firstOrNull() == "systemd-run" }
            assertEquals(2, startCalls.size, "the replacement attempt must happen after stopping the old unit")
            assertTrue(
                startCalls[1].any { it == "--on-calendar=@1800003600" },
                "the failed attempt must be the new fire time, not the old one",
            )
            assertTrue(notifier.posts.isEmpty(), "a scheduling failure must not post an immediate notification")
        }

    /**
     * A failed stop that leaves the old unit active must fail closed rather than arming a
     * replacement: two live timers for the same reminder id would both fire.
     */
    @Test
    fun `a failed stop with the old unit still active fails closed and does not arm`() =
        runTest {
            val runner =
                RecordingRunner(
                    exitFor = { argv, _ ->
                        when {
                            argv.take(3) == listOf("systemctl", "--user", "stop") -> 1
                            argv.take(3) == listOf("systemctl", "--user", "is-active") -> 0
                            argv.firstOrNull() == "systemd-run" -> 0
                            else -> 0
                        }
                    },
                )
            val scheduler = scheduler(runner = runner)
            val reminder = reminder(fireAt = 1_800_000_000_000L)

            val thrown = assertFailsWith<IllegalStateException> { scheduler.schedule(reminder) }

            assertTrue(
                thrown.message?.contains("may still be armed") == true,
                "an active old unit must fail closed: ${thrown.message}",
            )
            assertTrue(
                runner.calls.none { it.firstOrNull() == "systemd-run" },
                "no replacement timer may be created while the old unit is still active",
            )
        }

    /**
     * An is-active query error (manager/transport unreachable, or the timeout/interrupt sentinel
     * -1) is not proof the old unit is gone. The old code read any non-zero is-active as
     * "inactive" and proceeded to arm; with the manager down that fails open and can resurrect a
     * unit the user cancelled. This must fail closed with the exit codes in the diagnostic.
     */
    @Test
    fun `manager uncertainty after a failed stop fails closed and does not create a replacement`() =
        runTest {
            val runner =
                RecordingRunner(
                    exitFor = { argv, _ ->
                        when {
                            argv.take(3) == listOf("systemctl", "--user", "stop") -> 1
                            argv.take(3) == listOf("systemctl", "--user", "is-active") -> 1
                            argv.firstOrNull() == "systemd-run" -> 0
                            else -> 1
                        }
                    },
                )
            val scheduler = scheduler(runner = runner)
            val reminder = reminder(fireAt = 1_800_000_000_000L)

            val thrown = assertFailsWith<IllegalStateException> { scheduler.schedule(reminder) }

            assertTrue(
                thrown.message?.contains("could not be confirmed") == true,
                "a manager/query error must not be read as proof the unit is gone: ${thrown.message}",
            )
            assertTrue(
                thrown.message?.contains("timerExit=1") == true &&
                    thrown.message?.contains("timerIsActiveExit=1") == true,
                "diagnostics must include the stop and is-active exit codes: ${thrown.message}",
            )
            assertTrue(
                runner.calls.none { it.firstOrNull() == "systemd-run" },
                "no replacement timer may be created when the old unit cannot be confirmed stopped",
            )
        }

    /**
     * The normal missing-unit case stays non-fatal: `stop` exits 5 ("unit not loaded") and a
     * reachable manager's `is-active` cleanly reports the unit absent (exit 4, "no such unit").
     * That is a confirmed stopped state, so the replacement is armed. This pins the boundary
     * between "confirmed absent" (3/4) and "query error" (1/-1) so the fail-closed change does not
     * turn an idempotent re-stop of a reaped unit into a hard failure.
     */
    @Test
    fun `a failed stop for an already-absent unit proceeds once is-active confirms it is gone`() =
        runTest {
            val runner =
                RecordingRunner(
                    exitFor = { argv, _ ->
                        when {
                            argv.take(3) == listOf("systemctl", "--user", "stop") -> 5
                            argv.take(3) == listOf("systemctl", "--user", "is-active") -> 4
                            argv.firstOrNull() == "systemd-run" -> 0
                            else -> 0
                        }
                    },
                )
            val scheduler = scheduler(runner = runner)
            val reminder = reminder(fireAt = 1_800_000_000_000L)

            scheduler.schedule(reminder)

            val startCalls = runner.calls.filter { it.firstOrNull() == "systemd-run" }
            assertEquals(1, startCalls.size, "the replacement must be armed once the old unit is confirmed absent")
        }

    /**
     * A reminder whose time has passed is refused with [ReminderNotArmedException], after any
     * stale same-name unit is stopped.
     *
     * The slot's early pre-write check is only fast user validation: time can pass between it
     * and the arm, so the scheduler re-checks. A normal return here would be a silent success
     * that leaves a false-active row with no timer — the exact "silently lies" case the throw
     * guards. No new timer is created, and the stale unit is still stopped so a past-due
     * reschedule cannot leave an old timer behind. This is the same error-signaling contract
     * Android uses; neither platform fires a past reminder immediately.
     */
    @Test
    fun `a reminder already due is not armed`() =
        runTest {
            val runner = RecordingRunner()
            val scheduler = scheduler(runner = runner)
            val pastDue = reminder(fireAt = clock.now().toEpochMilliseconds() - 1)

            val thrown =
                assertFailsWith<ReminderNotArmedException> {
                    scheduler.schedule(pastDue)
                }
            assertTrue(
                thrown.message?.contains("NOT scheduled") == true,
                "the refusal must say the reminder was not armed, got: ${thrown.message}",
            )

            val unit = unitName(pastDue.userId, pastDue.id)
            assertEquals(
                listOf(
                    listOf("systemctl", "--user", "stop", "$unit.timer"),
                    listOf("systemctl", "--user", "stop", "$unit.service"),
                ),
                runner.calls,
                "past-due scheduling must only remove any stale unit, never create a timer",
            )
            assertTrue(
                runner.calls.none { it.firstOrNull() == "systemd-run" },
                "a past-due arm must not create a replacement timer",
            )
        }

    @Test
    fun `rescheduling to a past-due time stops the old timer and does not create a new one`() =
        runTest {
            val runner = RecordingRunner()
            val scheduler = scheduler(runner = runner)
            val reminder = reminder(fireAt = 1_800_000_000_000L)

            scheduler.schedule(reminder)

            // The raced/past-due reschedule is an explicit refusal, not a silent success: the
            // old unit is still stopped, no replacement timer is created, and the exception
            // lets the slot roll the saved row back to the previous future reminder.
            val thrown =
                assertFailsWith<ReminderNotArmedException> {
                    scheduler.schedule(reminder.copy(fireAt = clock.now().toEpochMilliseconds() - 1))
                }
            assertTrue(
                thrown.message?.contains("NOT scheduled") == true,
                "the refusal must name the past-due arm, got: ${thrown.message}",
            )

            val unit = unitName(reminder.userId, reminder.id)
            val startIndices = runner.calls.indices.filter { runner.calls[it].firstOrNull() == "systemd-run" }
            assertEquals(1, startIndices.size, "only the original future reminder may be armed")
            val startIndex = startIndices.single()
            val stopsAfterStart =
                runner.calls.drop(startIndex + 1).filter {
                    it.take(3) == listOf("systemctl", "--user", "stop")
                }
            assertEquals(
                listOf(
                    listOf("systemctl", "--user", "stop", "$unit.timer"),
                    listOf("systemctl", "--user", "stop", "$unit.service"),
                ),
                stopsAfterStart,
                "the stale timer/service must be removed when the new time is already past due",
            )
        }

    /**
     * MAJOR-2: the past-due re-check must also run AFTER the blocking stop sequence, not only
     * before it. `stopUnitOrThrow` runs several bounded subprocess calls (stop timer/service, and
     * on failure is-active probes), each up to ~10s; a reminder that was future on entry can cross
     * its fireAt while those run. Arming `systemd-run --on-calendar=@<past>` would create a timer
     * for a moment that has already gone. The scheduler must refuse with
     * [ReminderNotArmedException], create no timer, and leave the old unit stopped; the slot's
     * schedule-failure compensation rolls the saved row back. The scheduler never notifies directly.
     */
    @Test
    fun `time crossing into the past during the stop sequence refuses without arming`() =
        runTest {
            // One minute in the future relative to the FakeClock start (epoch 0).
            val futureFireAt = clock.now().toEpochMilliseconds() + 60_000L
            val r = reminder(fireAt = futureFireAt)
            val runner =
                RecordingRunner(
                    exitFor = { argv, _ ->
                        if (argv.take(3) == listOf("systemctl", "--user", "stop")) {
                            // The wall clock advances while the old timer/service are stopped:
                            // after the first stop the reminder is already past its fireAt.
                            clock.advance(120.seconds)
                        }
                        // A reachable manager: every stop/is-active/create call succeeds.
                        0
                    },
                )
            val scheduler = scheduler(runner = runner)

            val thrown =
                assertFailsWith<ReminderNotArmedException> {
                    scheduler.schedule(r)
                }
            assertTrue(
                thrown.message?.contains("NOT scheduled") == true,
                "a fire time that passes during the stop sequence must be an explicit refusal: ${thrown.message}",
            )

            val unit = unitName(r.userId, r.id)
            // The old timer and service were stopped as part of the normal reschedule path ...
            assertTrue(
                runner.calls.any { it == listOf("systemctl", "--user", "stop", "$unit.timer") },
                "the old timer must be stopped before the post-stop refusal",
            )
            assertTrue(
                runner.calls.any { it == listOf("systemctl", "--user", "stop", "$unit.service") },
                "the old service must be stopped before the post-stop refusal",
            )
            // ... and no replacement/past calendar timer was created.
            assertTrue(
                runner.calls.none { it.firstOrNull() == "systemd-run" },
                "a reminder whose time passed during stop must not arm a past timer; calls=${runner.calls}",
            )
            // Both stops exit 0, so stopUnitOrThrow makes no is-active probes and returns; the
            // post-stop re-check then refuses. The complete call sequence is exactly two stops.
            assertEquals(
                listOf(
                    listOf("systemctl", "--user", "stop", "$unit.timer"),
                    listOf("systemctl", "--user", "stop", "$unit.service"),
                ),
                runner.calls,
                "the stop sequence runs, then the post-stop re-check refuses before systemd-run",
            )
        }

    /**
     * MEDIUM-3: schedule/cancel for the same unit must be serialized by a scheduler-owned Mutex.
     *
     * The slot's `reminderMutationMutex` does not cover this Koin singleton against
     * `JvmReminderRearm.run()`, the slot, `GoogleTaskApplier`, cancel/catch-up. This test parks
     * arm A between its stops and its create (a [CompletableDeferred] gate in the fake runner),
     * then launches a competing cancel B for the SAME unit and pumps the test dispatcher.
     *
     * Without the scheduler mutex, B is not held: its stop calls interleave before A's create
     * (A stop, A stop, B stop, B stop, A create pending) — the exact stop/create/cancel race.
     * With the mutex, B blocks on the lock while A holds it and proceeds only after A settles, so
     * the recorded order is a valid serialized sequence with no interleaving. No sleep/delay: the
     * gate is the only blocking point, and it is always released in `finally`.
     */
    @Test
    fun `concurrent schedule and cancel for one unit are serialized by the scheduler mutex`() =
        runTest {
            // Far future relative to FakeClock epoch 0, so no past-due refusal interferes.
            val r = reminder(fireAt = 1_800_000_000_000L)
            val unit = unitName(r.userId, r.id)

            // Gate only the FIRST create call. Stop/is-active calls and any later create pass
            // through ungated, so compensation/queued calls can never block on this latch.
            val aAtCreate = CompletableDeferred<Unit>()
            val releaseA = CompletableDeferred<Unit>()
            val runner =
                RecordingRunner(
                    exit = 0,
                    onCall = { argv ->
                        if (argv.firstOrNull() == "systemd-run" && !aAtCreate.isCompleted) {
                            aAtCreate.complete(Unit)
                            releaseA.await()
                        }
                    },
                )
            val scheduler = scheduler(runner = runner)

            val jobA = launch { scheduler.schedule(r) }
            // A runs its two stops, then parks inside its create call while holding the mutex.
            aAtCreate.await()

            // The create is gated before it is recorded, so A has exactly its two stops in flight.
            assertEquals(
                listOf(
                    listOf("systemctl", "--user", "stop", "$unit.timer"),
                    listOf("systemctl", "--user", "stop", "$unit.service"),
                ),
                runner.calls.toList(),
                "harness: A must be parked after its two stops and before its create",
            )

            try {
                // Competing cancel for the very same unit while A is parked mid-mutation.
                val jobB = launch { scheduler.cancel(r.id, r.userId) }
                // Pump until B either blocks on the mutex (serialized) or runs its stops (race).
                runCurrent()

                // Serialization invariant: while A holds the lock, B must not have mutated the unit.
                assertEquals(
                    2,
                    runner.calls.size,
                    "B interleaved with A's in-flight stop/create sequence; the scheduler mutex " +
                        "must serialize same-unit schedule/cancel. calls=${runner.calls}",
                )

                // Open A's gate and pump until both operations settle.
                releaseA.complete(Unit)
                advanceUntilIdle()

                assertTrue(jobA.isCompleted, "arm A must settle after the gate releases")
                assertTrue(jobB.isCompleted, "cancel B must settle once A releases the mutex")

                // Valid serialized order: A's full arm (stop, stop, create) completes before B's
                // cancel stops. No B stop may appear between A's stops and A's create.
                assertEquals(
                    listOf(
                        "stop-timer",
                        "stop-service",
                        "create",
                        "stop-timer",
                        "stop-service",
                    ),
                    runner.calls.map { callLabel(it) },
                    "same-unit mutations must be serialized; got ${runner.calls}",
                )
            } finally {
                // Always release the gate, including on a red assertion failure, so A never hangs.
                releaseA.complete(Unit)
            }
        }

    // ─── Cancelling stays silent ───────────────────────────────────────────────

    /**
     * Cancelling is deliberately *not* symmetric with scheduling.
     *
     * The state being asked for — "not armed" — is already true, so there is nothing to
     * report. Throwing here would break every cleanup path that runs on task deletion,
     * due-date removal, and Google import, and would leave a user unable to remove rows
     * written by a build whose units systemd has since reaped.
     */
    @Test
    fun `cancel and cancelByTask stay silent when nothing is armed`() =
        runTest {
            val runner = RecordingRunner(exit = 1)
            val scheduler = scheduler(runner = runner, systemdPresent = false)
            val reminder = reminder()

            scheduler.cancel(reminder.id, reminder.userId)
            scheduler.cancelByTask(reminder.taskId, reminder.userId)

            assertTrue(
                runner.calls.isEmpty(),
                "an unsupported host must not shell out at all, not even to stop nothing",
            )
            assertFalse(scheduler.isSupported, "cleanup must not change what the platform supports")
        }

    /**
     * On a supported host, cancelling targets **named** units.
     *
     * This is the containment property the deleted `at` backend lacked: it ran `atrm`
     * across every job on the host. Here every command names a unit this app created, so
     * a user's own systemd timers are structurally unreachable.
     */
    @Test
    fun `cancel stops only this app's own named units`() =
        runTest {
            val runner = RecordingRunner()
            val scheduler = scheduler(runner = runner)
            val reminder = reminder()

            scheduler.cancel(reminder.id, reminder.userId)

            val unit = unitName(reminder.userId, reminder.id)
            assertEquals(
                listOf(
                    listOf("systemctl", "--user", "stop", "$unit.timer"),
                    listOf("systemctl", "--user", "stop", "$unit.service"),
                ),
                runner.calls,
                "cancellation must be a targeted stop on names we chose, never an enumeration",
            )
            assertTrue(
                runner.calls.all { it.none { arg -> arg == "list-units" || arg == "list-timers" } },
                "enumerating system units is the failure that got at(1) deleted",
            )
        }

    // ─── Arming ────────────────────────────────────────────────────────────────

    /**
     * The argv is the whole contract with systemd, so it is asserted as a whole.
     *
     * Three details are load-bearing and each would be invisible to a smoke test:
     * `--` ends option parsing so a reminder id can never be read as a flag;
     * `DBUS_SESSION_BUS_ADDRESS` is set because a user unit does not inherit the graphical
     * session's bus and `notify-send` would otherwise exit non-zero having shown nothing;
     * `--on-calendar=@` is wall-clock, so a machine that suspends still fires on time.
     *
     * Scheduling first stops any existing unit with the same name, then creates the
     * transient timer. The stop is what makes rescheduling (same id, new fireAt) safe:
     * systemd-run refuses to create a unit whose name is already taken.
     */
    @Test
    fun `arming produces one transient timer that runs this app's own launcher`() =
        runTest {
            val runner = RecordingRunner()
            val scheduler = scheduler(runner = runner)
            val reminder = reminder(fireAt = 1_800_000_000_000L)

            scheduler.schedule(reminder)

            val unit = unitName(reminder.userId, reminder.id)
            assertEquals(
                listOf(
                    listOf("systemctl", "--user", "stop", "$unit.timer"),
                    listOf("systemctl", "--user", "stop", "$unit.service"),
                    listOf(
                        "systemd-run",
                        "--user",
                        "--unit=$unit",
                        "--on-calendar=@1800000000",
                        "--timer-property=AccuracySec=1s",
                        "--setenv=DBUS_SESSION_BUS_ADDRESS=unix:path=/run/user/1000/bus",
                        "--",
                        "/usr/bin/singularity-todo",
                        "fire-reminder",
                        reminder.id.value,
                        reminder.userId.value,
                        // The fire moment travels with the unit: the row it belongs to can
                        // move after the unit was armed, and the row keeps the same id — so
                        // the id alone cannot tell the delivery that this unit is no longer
                        // the unit the row has.
                        reminder.fireAt.toString(),
                    ),
                ),
                runner.calls,
            )
        }

    /**
     * The values the unit receives come from the database, and a shell would give them a
     * way out. The same rule `JvmNotifier.post` holds for the title.
     */
    @Test
    fun `ids stay separate argv elements and can never be read as flags`() =
        runTest {
            val runner = RecordingRunner()
            val scheduler = scheduler(runner = runner)
            val hostile = reminder(userId = UserId("u1; rm -rf ~"))

            scheduler.schedule(hostile)

            val argv = runner.calls.last()
            assertTrue("--" in argv, "option parsing must be terminated before the ids")
            assertTrue(
                hostile.userId.value in argv,
                "the hostile id must arrive as one opaque element, got $argv",
            )
        }

    /**
     * Rescheduling the same reminder (same id, new fireAt) must replace the old unit.
     *
     * The slot reuses the reminder id when the user changes the offset, so scheduling is
     * how an update is expressed. `systemd-run` refuses to create a unit whose name is
     * already taken; without the stop, the new time would never be armed.
     */
    @Test
    fun `rescheduling the same reminder replaces the existing unit`() =
        runTest {
            val runner = RecordingRunner()
            val scheduler = scheduler(runner = runner)
            val reminder = reminder(fireAt = 1_800_000_000_000L)

            scheduler.schedule(reminder)
            scheduler.schedule(reminder.copy(fireAt = 1_800_003_600_000L))

            val unit = unitName(reminder.userId, reminder.id)
            assertRescheduleStopsBetweenArms(runner.calls, unit)

            val startCalls = runner.calls.filter { it.firstOrNull() == "systemd-run" }
            assertEquals(2, startCalls.size, "both arms must be attempted")
            assertTrue(
                startCalls[0].any { it == "--on-calendar=@1800000000" },
                "the first arm must carry the original fire time",
            )
            assertTrue(
                startCalls[1].any { it == "--on-calendar=@1800003600" },
                "the replacement must carry the new fire time",
            )
            assertTrue(
                startCalls.all {
                    it.any { arg ->
                        arg == "--unit=$unit"
                    }
                },
                "both arms must target the same unit",
            )
        }

    private fun assertRescheduleStopsBetweenArms(
        calls: List<List<String>>,
        unit: String,
    ) {
        val startIndices = calls.indices.filter { calls[it].firstOrNull() == "systemd-run" }
        assertEquals(2, startIndices.size, "both arms must be attempted")
        val firstStart = startIndices[0]
        val secondStart = startIndices[1]

        val stopTimer = listOf("systemctl", "--user", "stop", "$unit.timer")
        val stopService = listOf("systemctl", "--user", "stop", "$unit.service")
        val between = calls.subList(firstStart + 1, secondStart)
        val timerIndex = between.indexOf(stopTimer)
        val serviceIndex = between.indexOf(stopService)
        assertTrue(
            timerIndex >= 0,
            "the old timer must be stopped after the first arm and before the replacement arm; got $calls",
        )
        assertTrue(
            serviceIndex >= 0,
            "the old service must be stopped after the first arm and before the replacement arm; got $calls",
        )
        assertTrue(
            timerIndex < serviceIndex,
            "timer stop must happen before service stop between the two arms; got $calls",
        )
    }

    /**
     * `cancelByTask` reaches every reminder on that task, through the repository.
     *
     * Pinned because the enumeration moved: there is no system-wide job list to scan
     * (that was the `at` bug), so this depends entirely on the repository returning them.
     */
    @Test
    fun `cancelByTask cancels every reminder the repository reports for the task`() =
        runTest {
            val repo = FakeReminderRepository()
            val taskId = TaskId("t-shared")
            // `TestUsers.DEFAULT`, not an arbitrary id: `watchByTask` is scoped to the active
            // user, so a reminder seeded under a different id is invisible by design.
            val mine = reminder(taskId = taskId, userId = TestUsers.DEFAULT)
            repo.seed(mine)
            val runner = RecordingRunner()
            val scheduler = scheduler(runner = runner, repo = repo)

            scheduler.cancelByTask(taskId, mine.userId)

            assertTrue(
                runner.calls.isNotEmpty(),
                "the seeded reminder should have produced a stop",
            )
            assertTrue(
                runner.calls.all { call -> call.any { it.startsWith(unitName(mine.userId, mine.id)) } },
                "every stop must name this reminder's own unit; got ${runner.calls}",
            )
        }

    /**
     * Reminders for another profile are left alone.
     *
     * Cross-profile safety is the reason every alarm key is scoped by `userId`, and it
     * applies to cancellation exactly as it does to arming.
     */
    @Test
    fun `cancelByTask ignores another profile's reminders`() =
        runTest {
            val repo = FakeReminderRepository()
            val taskId = TaskId("t-shared")
            val mine = reminder(taskId = taskId, userId = TestUsers.DEFAULT)
            repo.seed(mine)
            val runner = RecordingRunner()
            val scheduler = scheduler(runner = runner, repo = repo)

            scheduler.cancelByTask(taskId, UserId("someone-else"))

            assertTrue(
                runner.calls.isEmpty(),
                "another profile's unit must not be stopped; got ${runner.calls}",
            )
        }

    // A project reminder has no scheduler on *any* platform, so there is deliberately
    // no test here for it: the project UI is gated by the separate
    // `PROJECT_REMINDERS_SUPPORTED` constant rather than by this scheduler. The two
    // facts are easy to conflate, and the KDoc this file replaces conflated them.
}
