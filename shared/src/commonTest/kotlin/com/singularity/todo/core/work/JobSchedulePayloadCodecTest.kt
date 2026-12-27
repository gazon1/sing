package com.singularity.todo.core.work

import kotlinx.datetime.DayOfWeek
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration

/**
 * The payload codec is the contract between the scheduler that arms a registration and
 * the worker that runs it, so its round trip is worth a test on both platforms.
 */
@Tag("fast")
class JobSchedulePayloadCodecTest {
    @Test
    fun dailyRoundTrip() {
        val payload = JobSchedulePayload(JobSchedule.Daily(3, 30), 1_700_000_000_000)
        val decoded = JobSchedulePayloadCodec.decode(JobSchedulePayloadCodec.encode(payload))
        assertEquals(JobSchedule.Daily(3, 30), decoded.schedule)
        assertEquals(1_700_000_000_000, decoded.boundaryEpochMillis)
    }

    @Test
    fun weeklyRoundTrip() {
        val payload = JobSchedulePayload(JobSchedule.Weekly(DayOfWeek.MONDAY, 9, 5), 42)
        val decoded = JobSchedulePayloadCodec.decode(JobSchedulePayloadCodec.encode(payload))
        assertEquals(JobSchedule.Weekly(DayOfWeek.MONDAY, 9, 5), decoded.schedule)
        assertEquals(42, decoded.boundaryEpochMillis)
    }

    @Test
    fun periodicRoundTrip() {
        val payload = JobSchedulePayload(JobSchedule.Periodic(Duration.parse("15m")), null)
        val decoded = JobSchedulePayloadCodec.decode(JobSchedulePayloadCodec.encode(payload))
        assertEquals(JobSchedule.Periodic(Duration.parse("15m")), decoded.schedule)
        assertNull(decoded.boundaryEpochMillis)
    }

    @Test
    fun onDemandRoundTrip() {
        val payload = JobSchedulePayload(JobSchedule.OnDemand, null)
        val decoded = JobSchedulePayloadCodec.decode(JobSchedulePayloadCodec.encode(payload))
        assertEquals(JobSchedule.OnDemand, decoded.schedule)
        assertNull(decoded.boundaryEpochMillis)
    }

    @Test
    fun anUnreadablePayloadIsAnOnDemandWithoutABoundary() {
        // A decode failure inside a worker is a crash loop with no route out, so the
        // codec is total: an unreadable string runs the job once and arms nothing.
        val decoded = JobSchedulePayloadCodec.decode("not-a-schedule")
        assertEquals(JobSchedule.OnDemand, decoded.schedule)
        assertNull(decoded.boundaryEpochMillis)
    }

    @Test
    fun aPayloadWithoutASeparatorHasNoBoundary() {
        val decoded = JobSchedulePayloadCodec.decode(JobScheduleCodec.encode(JobSchedule.Daily(3, 30)))
        assertEquals(JobSchedule.Daily(3, 30), decoded.schedule)
        assertNull(decoded.boundaryEpochMillis)
    }

    @Test
    fun theGenerationSurvivesTheRoundTrip() {
        // The generation is what tells the chains of a job apart, and it travels with the
        // payload: the worker has to know which chain it belongs to when it arms the
        // successor.
        val payload = JobSchedulePayload(JobSchedule.Periodic(Duration.parse("15m")), 1_700_000_000_000, 7)
        val decoded = JobSchedulePayloadCodec.decode(JobSchedulePayloadCodec.encode(payload))
        assertEquals(JobSchedule.Periodic(Duration.parse("15m")), decoded.schedule)
        assertEquals(1_700_000_000_000, decoded.boundaryEpochMillis)
        assertEquals(7, decoded.generation)
    }

    @Test
    fun aPayloadWithoutAGenerationDecodesToTheGenerationZero() {
        // A payload written before the generation was part of the grammar. Zero is the
        // generation of a registration that is not a chain: it arms nothing.
        val decoded = JobSchedulePayloadCodec.decode("daily:3:30|1700000000000")
        assertEquals(JobSchedule.Daily(3, 30), decoded.schedule)
        assertEquals(1_700_000_000_000, decoded.boundaryEpochMillis)
        assertEquals(0, decoded.generation)
    }

    @Test
    fun anOnDemandPayloadHasNoGeneration() {
        // The immediate run is not a chain: it never continues itself.
        val decoded =
            JobSchedulePayloadCodec.decode(
                JobSchedulePayloadCodec.encode(JobSchedulePayload(JobSchedule.OnDemand)),
            )
        assertEquals(JobSchedule.OnDemand, decoded.schedule)
        assertNull(decoded.boundaryEpochMillis)
        assertEquals(0, decoded.generation)
    }
}
