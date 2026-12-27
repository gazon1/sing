package com.singularity.todo.core.work

import kotlinx.datetime.DayOfWeek
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration

/**
 * The payload codec is the contract between the scheduler that arms a registration and
 * the worker that runs it, so its round trip is worth a test on both platforms.
 *
 * ## Why the damaged readings are in here
 *
 * The payload of a registration is *persisted* state: it was written days ago, by a
 * build that may have been a different one, and it may be damaged. The old reading — an
 * unreadable payload is an on-demand run without a boundary — turned damage into work:
 * a registration nobody could read would run the job outside the schedule it was armed
 * for, and would arm nothing to replace it. The work would happen, and the schedule
 * would be gone, and nothing would say so.
 *
 * So the codec says what it cannot read, and these tests are the proof that it does.
 */
@Tag("fast")
class JobSchedulePayloadCodecTest {
    @Test
    fun dailyRoundTrip() {
        val payload = JobSchedulePayload(JobSchedule.Daily(3, 30), 1_700_000_000_000)
        val decoded = decode(JobSchedulePayloadCodec.encode(payload))
        assertEquals(JobSchedule.Daily(3, 30), decoded.schedule)
        assertEquals(1_700_000_000_000, decoded.boundaryEpochMillis)
    }

    @Test
    fun weeklyRoundTrip() {
        val payload = JobSchedulePayload(JobSchedule.Weekly(DayOfWeek.MONDAY, 9, 5), 42)
        val decoded = decode(JobSchedulePayloadCodec.encode(payload))
        assertEquals(JobSchedule.Weekly(DayOfWeek.MONDAY, 9, 5), decoded.schedule)
        assertEquals(42, decoded.boundaryEpochMillis)
    }

    @Test
    fun periodicRoundTrip() {
        val payload = JobSchedulePayload(JobSchedule.Periodic(Duration.parse("15m")), 1_700_000_000_000)
        val decoded = decode(JobSchedulePayloadCodec.encode(payload))
        assertEquals(JobSchedule.Periodic(Duration.parse("15m")), decoded.schedule)
        assertEquals(1_700_000_000_000, decoded.boundaryEpochMillis)
    }

    @Test
    fun onDemandRoundTrip() {
        val payload = JobSchedulePayload(JobSchedule.OnDemand, null)
        val decoded = decode(JobSchedulePayloadCodec.encode(payload))
        assertEquals(JobSchedule.OnDemand, decoded.schedule)
        assertNull(decoded.boundaryEpochMillis)
    }

    @Test
    fun anUnreadablePayloadIsNotAnOnDemand() {
        // The reading that is safe for persisted state: a payload nobody can read is
        // damage, and damage is not a schedule. It is not an on-demand run either — that
        // would run the job outside the schedule it was armed for.
        val decoded = JobSchedulePayloadCodec.decode("not-a-schedule")
        assertIs<DecodedJobSchedulePayload.Invalid>(decoded)
    }

    @Test
    fun anUnknownFormatIsNotDecoded() {
        // A format of a build that is not ours: the schedule of the future, say. It is
        // not read as an on-demand run, because it is not one.
        val decoded = JobSchedulePayloadCodec.decode("hourly:60|1700000000000|1")
        assertIs<DecodedJobSchedulePayload.Invalid>(decoded)
    }

    @Test
    fun aDamagedBoundaryIsNotDecoded() {
        val decoded = JobSchedulePayloadCodec.decode("daily:3:30|not-a-number|1")
        assertIs<DecodedJobSchedulePayload.Invalid>(decoded)
    }

    @Test
    fun aDamagedGenerationIsNotDecoded() {
        // A generation that is not a number is not the generation zero: the generation is
        // what tells the chains of a job apart, and a chain that cannot prove it is the
        // current one may neither continue itself nor do the work.
        val decoded = JobSchedulePayloadCodec.decode("daily:3:30|1700000000000|not-a-generation")
        assertIs<DecodedJobSchedulePayload.Invalid>(decoded)
    }

    @Test
    fun aNegativeGenerationIsNotDecoded() {
        val decoded = JobSchedulePayloadCodec.decode("daily:3:30|1700000000000|-1")
        assertIs<DecodedJobSchedulePayload.Invalid>(decoded)
    }

    @Test
    fun aChainWithoutABoundaryIsNotDecoded() {
        // A chain registration that does not say when it fires cannot continue itself:
        // the successor is derived from the boundary that just fired.
        val decoded = JobSchedulePayloadCodec.decode("daily:3:30")
        assertIs<DecodedJobSchedulePayload.Invalid>(decoded)
    }

    @Test
    fun anOnDemandPayloadWithoutASeparatorHasNoBoundary() {
        // The on-demand run is the one schedule that needs no boundary: it runs once, at
        // once, and it arms nothing.
        val decoded = decode(JobScheduleCodec.encode(JobSchedule.OnDemand))
        assertEquals(JobSchedule.OnDemand, decoded.schedule)
        assertNull(decoded.boundaryEpochMillis)
    }

    @Test
    fun theGenerationSurvivesTheRoundTrip() {
        // The generation is what tells the chains of a job apart, and it travels with the
        // payload: the worker has to know which chain it belongs to when it arms the
        // successor.
        val payload = JobSchedulePayload(JobSchedule.Periodic(Duration.parse("15m")), 1_700_000_000_000, 7)
        val decoded = decode(JobSchedulePayloadCodec.encode(payload))
        assertEquals(JobSchedule.Periodic(Duration.parse("15m")), decoded.schedule)
        assertEquals(1_700_000_000_000, decoded.boundaryEpochMillis)
        assertEquals(7, decoded.generation)
    }

    @Test
    fun aPayloadWithoutAGenerationDecodesToTheGenerationZero() {
        // A payload written before the generation was part of the grammar. Zero is the
        // generation of a registration that is not a chain: it arms nothing, and the
        // generation fence refuses it — the chain it belonged to was replaced, and a chain
        // that cannot prove it is the current one may not continue itself.
        val decoded = decode("daily:3:30|1700000000000")
        assertEquals(JobSchedule.Daily(3, 30), decoded.schedule)
        assertEquals(1_700_000_000_000, decoded.boundaryEpochMillis)
        assertEquals(0, decoded.generation)
    }

    @Test
    fun anOnDemandPayloadHasNoGeneration() {
        // The immediate run is not a chain: it never continues itself.
        val decoded =
            decode(
                JobSchedulePayloadCodec.encode(JobSchedulePayload(JobSchedule.OnDemand)),
            )
        assertEquals(JobSchedule.OnDemand, decoded.schedule)
        assertNull(decoded.boundaryEpochMillis)
        assertEquals(0, decoded.generation)
    }

    @Test
    fun anOutOfRangeWallClockScheduleIsNotDecoded() {
        // A schedule whose hour is out of range has no next occurrence at all: read
        // leniently, it would fire again and again, right now.
        assertIs<DecodedJobSchedulePayload.Invalid>(JobSchedulePayloadCodec.decode("daily:25:0|1700000000000|1"))
        assertIs<DecodedJobSchedulePayload.Invalid>(JobSchedulePayloadCodec.decode("daily:3:61|1700000000000|1"))
        assertIs<DecodedJobSchedulePayload.Invalid>(JobSchedulePayloadCodec.decode("weekly:0:3:61|1700000000000|1"))
    }

    @Test
    fun anOnDemandScheduleWithAnExtraPartIsNotDecoded() {
        // The grammar of a schedule is exact: `ondemand` and nothing else. A string that
        // carries more is a string this codec did not write, and a persisted string that
        // this codec did not write is damage.
        assertIs<DecodedJobSchedulePayload.Invalid>(
            JobSchedulePayloadCodec.decode("ondemand:unexpected|1700000000000|1"),
        )
    }

    @Test
    fun aPeriodicScheduleWithAnExtraPartIsNotDecoded() {
        assertIs<DecodedJobSchedulePayload.Invalid>(
            JobSchedulePayloadCodec.decode("periodic:60000:unexpected|1700000000000|1"),
        )
    }

    @Test
    fun aDailyScheduleWithAnExtraPartIsNotDecoded() {
        // A daily schedule that carries a fourth number is not a daily schedule: read as
        // one, it would fire at a time nobody asked for.
        assertIs<DecodedJobSchedulePayload.Invalid>(
            JobSchedulePayloadCodec.decode("daily:3:30:unexpected|1700000000000|1"),
        )
    }

    @Test
    fun aWeeklyScheduleWithAnExtraPartIsNotDecoded() {
        assertIs<DecodedJobSchedulePayload.Invalid>(
            JobSchedulePayloadCodec.decode("weekly:1:3:30:unexpected|1700000000000|1"),
        )
    }

    @Test
    fun everyScheduleOfTheGrammarIsStillDecoded() {
        // The strictness is about damage only: everything this codec writes is read.
        assertEquals(JobSchedule.OnDemand, decode("ondemand|1700000000000|1").schedule)
        assertEquals(JobSchedule.Periodic(Duration.parse("1m")), decode("periodic:60000|1700000000000|1").schedule)
        assertEquals(JobSchedule.Daily(3, 30), decode("daily:3:30|1700000000000|1").schedule)
        assertEquals(JobSchedule.Weekly(DayOfWeek.TUESDAY, 3, 30), decode("weekly:1:3:30|1700000000000|1").schedule)
    }

    /** The payload of a registration that was read. */
    private fun decode(encoded: String): JobSchedulePayload =
        assertIs<DecodedJobSchedulePayload.Valid>(JobSchedulePayloadCodec.decode(encoded)).payload
}
