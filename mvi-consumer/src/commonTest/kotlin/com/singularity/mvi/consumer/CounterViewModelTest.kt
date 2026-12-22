@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.mvi.consumer

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The scope a consumer hands to its ViewModel, and the `Job` the ViewModel owns.
 *
 * The `Job` is an explicit child of the test's: `SupervisorJob(parent)`. The two
 * wrong shapes are both easy to write and both look right:
 *
 * - `SupervisorJob()` with no parent is not a child at all, so cancelling it is
 *   invisible to the test that waits for it;
 * - `scope.coroutineContext + Job()` *replaces* the context's `Job` rather than
 *   adding one, so the scope is not a child of anything either.
 *
 * A parented child is the shape the library's contract needs: clearing the
 * ViewModel cancels this `Job` and nothing else.
 */
private class OwnedScope(val job: Job, val scope: CoroutineScope)

private fun TestScope.ownedScope(): OwnedScope {
    val parent = checkNotNull(coroutineContext[Job]) { "runTest always provides a Job" }
    val job = SupervisorJob(parent)
    return OwnedScope(job, CoroutineScope(coroutineContext + job))
}

/**
 * Clears a ViewModel through the public lifecycle API.
 *
 * `ViewModel.clear()` is internal in the lifecycle library, so the teardown an owner
 * actually drives is the store: `ViewModelStore.clear()` resolves the stored
 * ViewModels and runs their clear — which cancels the `Job` the base registered.
 */
private fun clearThroughLifecycle(vm: ViewModel) {
    ViewModelStore().apply {
        put("counter", vm)
        clear()
    }
}

class CounterViewModelTest {
    @Test
    fun `the screen observes the state the ViewModel decided`() =
        runTest {
            val owned = ownedScope()
            val vm = CounterViewModel(RecordingDiagnostics(), owned.scope)

            try {
                assertEquals(CounterState.Idle, vm.stateFlow.value, "the initial state is what the ViewModel was given")

                // Through the typed dispatch wrapper, the way a screen would.
                vm.actions(CounterIntent.Increment)
                advanceUntilIdle()

                assertEquals(CounterState.Counting(1), vm.stateFlow.value, "the intent moved the state")
            } finally {
                // Every ViewModel leaves the screen, so every test ends with the
                // teardown the screen drives. It is also what stops the child `Job`
                // from outliving the test body.
                clearThroughLifecycle(vm)
            }
        }

    @Test
    fun `a one-shot event reaches the collector that is listening`() =
        runTest {
            val owned = ownedScope()
            val vm = CounterViewModel(RecordingDiagnostics(), owned.scope)

            val events = mutableListOf<CounterEvent>()
            val collector = launch { vm.events.collect { events += it } }
            advanceUntilIdle()

            try {
                vm.actions(CounterIntent.Increment)
                advanceUntilIdle()

                assertEquals(listOf<CounterEvent>(CounterEvent.Announced(1)), events)
            } finally {
                collector.cancel()
                clearThroughLifecycle(vm)
            }
        }

    @Test
    fun `a failure is classified by the consumer's own diagnostics and reaches the screen`() =
        runTest {
            val diagnostics = RecordingDiagnostics()
            val owned = ownedScope()
            val vm = CounterViewModel(diagnostics, owned.scope)

            val events = mutableListOf<CounterEvent>()
            val collector = launch { vm.events.collect { events += it } }
            advanceUntilIdle()

            try {
                vm.actions(CounterIntent.Fail)
                advanceUntilIdle()

                assertEquals(1, diagnostics.classified.size, "the consumer's diagnostics classified the failure")
                assertEquals(
                    "counter failed",
                    diagnostics.classified.single().issueKey,
                    "the call-site label is the key",
                )
                assertEquals(1, diagnostics.reported.size, "and the failure was reported")
                assertEquals(
                    listOf<CounterEvent>(CounterEvent.ShowError("the counter refused to count")),
                    events,
                    "the message the screen shows comes from the consumer's own classification",
                )
            } finally {
                collector.cancel()
                clearThroughLifecycle(vm)
            }
        }

    @Test
    fun `teardown cancels the ViewModel-owned child Job and leaves the parent test scope alive`() =
        runTest {
            val owned = ownedScope()
            val vm = CounterViewModel(RecordingDiagnostics(), owned.scope)
            val parent = checkNotNull(coroutineContext[Job])

            // Work in flight on the ViewModel's own scope.
            val gate = CompletableDeferred<Unit>()
            val inFlight = owned.scope.launch { gate.await() }
            runCurrent()
            assertFalse(inFlight.isCancelled, "the work is in flight before the teardown")

            clearThroughLifecycle(vm)
            runCurrent()

            assertTrue(owned.job.isCancelled, "the teardown cancels the Job the ViewModel owns")
            assertTrue(inFlight.isCancelled, "and the work that scope launched")
            assertFalse(parent.isCancelled, "the parent Job the child hangs off is untouched")

            // The parent scope is not merely uncancelled — it still runs work.
            var ranInParent = false
            launch { ranInParent = true }
            advanceUntilIdle()
            assertTrue(ranInParent, "the surrounding test scope keeps working after the teardown")
        }

    @Test
    fun `a parent's cancellation reaches the child Job the ViewModel owns`() =
        runTest {
            // An independent parent, so cancelling it exercises the parent -> child edge
            // and not `runTest`'s own cancellation.
            val parent = Job()
            val job = SupervisorJob(parent)
            val scope = CoroutineScope(coroutineContext + job)
            val vm = CounterViewModel(RecordingDiagnostics(), scope)

            val gate = CompletableDeferred<Unit>()
            val inFlight = scope.launch { gate.await() }
            runCurrent()
            assertFalse(inFlight.isCancelled, "the work is in flight before the parent is cancelled")

            // Cancelling a parent cancels its children. That is structured concurrency
            // working, and the contract does not forbid it — what the contract forbids is
            // the ViewModel cancelling a `Job` shared with an unrelated ViewModel.
            parent.cancel()
            runCurrent()

            assertTrue(job.isCancelled, "the child Job the ViewModel owns follows its parent")
            assertTrue(inFlight.isCancelled, "and so does the work that scope launched")

            clearThroughLifecycle(vm)
        }

    @Test
    fun `a scope without a Job is rejected at construction`() =
        runTest {
            // Built by hand rather than through `CoroutineScope(context)`: that factory
            // *adds* a `Job` when the context has none, so it cannot express the case.
            val jobless =
                object : CoroutineScope {
                    override val coroutineContext: CoroutineContext = EmptyCoroutineContext
                }

            val thrown =
                assertFailsWith<IllegalArgumentException> {
                    CounterViewModel(RecordingDiagnostics(), jobless)
                }
            assertTrue("Job" in thrown.message.orEmpty(), "the message says what is missing: ${thrown.message}")
        }
}
