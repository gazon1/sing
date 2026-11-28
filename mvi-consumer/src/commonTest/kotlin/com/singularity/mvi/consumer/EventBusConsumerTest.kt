@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.mvi.consumer

import com.singularity.todo.core.ui.EventBus
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The bus's contract, seen from the consumer's side.
 *
 * The library's own suite covers the bus in depth; this is the one property a consumer
 * builds on and cannot read in the type system: **there is one consumer**. Two
 * collectors of the same bus *split* the events — each event reaches one of them,
 * never both. A consumer that assumes a broadcast writes a screen that shows every
 * snackbar twice, and the bus's own channel is the only thing that can say so.
 *
 * One test, not a suite: the point is the proof from the outside, not a second copy of
 * the library's coverage.
 */
class EventBusConsumerTest {
    @Test
    fun `two collectors split the events instead of both receiving them`() =
        runTest {
            val bus = EventBus<CounterEvent>()
            val first = mutableListOf<CounterEvent>()
            val second = mutableListOf<CounterEvent>()

            val collectors =
                listOf(
                    launch { bus.flow.collect { event -> first += event } },
                    launch { bus.flow.collect { event -> second += event } },
                )
            // Both collectors are waiting in the channel now, which is what makes the split
            // observable: an event handed to a waiting collector is not copied to the other.
            advanceUntilIdle()

            bus.emit(CounterEvent.Announced(1))
            bus.emit(CounterEvent.Announced(2))
            advanceUntilIdle()

            collectors.forEach { it.cancel() }

            assertEquals(1, first.size, "the first collector must have taken one of the two events")
            assertEquals(1, second.size, "the second collector must have taken the other one")
            assertEquals(
                2,
                (first + second).toSet().size,
                "every event reaches exactly one collector — a bus that broadcast would reach both",
            )
        }

    @Test
    fun `the events already sent are delivered after the close`() =
        runTest {
            val bus = EventBus<CounterEvent>()
            bus.emit(CounterEvent.Announced(7))
            bus.close()

            val received = bus.flow.toList()

            assertEquals(
                listOf(CounterEvent.Announced(7)),
                received,
                "a close is graceful: the events already in the buffer are still delivered",
            )
        }
}
