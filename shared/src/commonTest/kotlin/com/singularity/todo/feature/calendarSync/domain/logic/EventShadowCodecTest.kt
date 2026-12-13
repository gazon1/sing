package com.singularity.todo.feature.calendarSync.domain.logic

import com.singularity.todo.feature.calendarSync.domain.model.EventBoundary
import com.singularity.todo.feature.calendarSync.domain.model.GoogleEvent
import com.singularity.todo.feature.calendarSync.domain.model.GoogleEventId
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The shadow is the merge's common ancestor, so a lossy round trip does not merely lose
 * data — it changes what the merge *concludes*. These tests therefore assert equality
 * after a round trip, not just that something came back.
 */
@Tag("fast")
class EventShadowCodecTest {
    private val t0 = Instant.fromEpochMilliseconds(1_700_000_000_000)
    private val t1 = Instant.fromEpochMilliseconds(1_700_003_600_000)

    private fun roundTrip(shadow: EventShadow): EventShadow =
        EventShadowCodec.decodeOrEmpty(EventShadowCodec.encode(shadow))

    @Test
    fun `a fully populated shadow round-trips`() {
        val shadow =
            EventShadow(
                title = "Dentist",
                description = "bring the card",
                startsAt = EventBoundary.Moment(t0),
                endsAt = EventBoundary.Moment(t1),
                location = "12 High Street",
                recurrenceRule = "FREQ=WEEKLY;INTERVAL=2;COUNT=10;UNTIL=20270101T000000Z",
            )
        assertEquals(shadow, roundTrip(shadow))
    }

    /**
     * "Never looked" and "looked, and there was nothing" are different facts, and the
     * merge acts on the difference: an unknown base refuses to push, a known-empty one may
     * conclude the user deleted something.
     */
    @Test
    fun `an empty shadow stays known-but-empty after a round trip`() {
        val shadow = EventShadow()
        val decoded = roundTrip(shadow)
        assertEquals(shadow, decoded)
        assertFalse(decoded.isKnown, "an all-absent shadow written and read back is still 'known'")
    }

    @Test
    fun `an unreadable value decodes to an unknown shadow, not an empty one`() {
        // The point is `isKnown == false`: this is "we cannot tell", which must not be
        // confused with "everything is absent".
        listOf(null, "", "   ", "not json", "[1,2,3]", "{\"title\": ").forEach { raw ->
            val decoded = EventShadowCodec.decodeOrEmpty(raw)
            assertFalse(decoded.isKnown, "\"$raw\" decoded to a known shadow: $decoded")
        }
    }

    @Test
    fun `a partial shadow keeps its absent fields absent`() {
        val shadow = EventShadow(title = "only a title")
        val decoded = roundTrip(shadow)
        assertEquals("only a title", decoded.title)
        assertNull(decoded.description)
        assertNull(decoded.startsAt)
        assertNull(decoded.recurrenceRule)
        assertTrue(decoded.isKnown)
    }

    @Test
    fun `a rule the app cannot express survives byte-identical`() {
        // The repository has no RFC 5545 implementation, so a Google rule is the only copy.
        // Any normalisation here would silently change a series the user depends on.
        val exotic = "FREQ=MONTHLY;INTERVAL=2;BYDAY=1FR;UNTIL=20270101T000000Z;WKST=SU"
        val decoded = roundTrip(EventShadow(recurrenceRule = exotic))
        assertEquals(exotic, decoded.recurrenceRule)
    }

    @Test
    fun `text with quotes and separators survives`() {
        val awkward = "a \"quoted\" note, with: colons and \\ backslashes and 日本語"
        assertEquals(awkward, roundTrip(EventShadow(description = awkward)).description)
    }

    @Test
    fun `an all-day event is not confused with a timed one`() {
        val allDay =
            roundTrip(
                EventShadow(
                    startsAt = EventBoundary.Day(LocalDate.parse("2026-10-06")),
                    endsAt = EventBoundary.Day(LocalDate.parse("2026-10-07")),
                ),
            )
        assertEquals(EventBoundary.Day(LocalDate.parse("2026-10-06")), allDay.startsAt)
        assertEquals(EventBoundary.Day(LocalDate.parse("2026-10-07")), allDay.endsAt)
        val timed = roundTrip(EventShadow(startsAt = EventBoundary.Moment(t0)))
        assertEquals(EventBoundary.Moment(t0), timed.startsAt)
    }

    /**
     * A day survives as a day, and the day it names is the day that goes in.
     *
     * The shadow used to store instants, and a day read back as an instant is a day that
     * slides to its neighbour in every zone but UTC.
     */
    @Test
    fun `a calendar day keeps its kind and its date`() {
        val decoded =
            roundTrip(
                EventShadow(
                    startsAt = EventBoundary.Day(LocalDate.parse("2026-10-06")),
                    endsAt = EventBoundary.Day(LocalDate.parse("2026-10-07")),
                ),
            )
        val start = decoded.startsAt
        assertTrue(start is EventBoundary.Day, "a day must not come back as a moment: $start")
        assertEquals(LocalDate.parse("2026-10-06"), (start as EventBoundary.Day).date)
    }

    @Test
    fun `an empty string is not confused with absent`() {
        val decoded = roundTrip(EventShadow(title = ""))
        assertEquals("", decoded.title, "an emptied title must not read as absent")
    }

    @Test
    fun `the shadow of a written event is a fixed point`() {
        val event =
            GoogleEvent(
                id = GoogleEventId("evt_1"),
                calendarId = "cal1",
                title = "Standup",
                description = null,
                startsAt = EventBoundary.Moment(t0),
                endsAt = EventBoundary.Moment(t1),
                location = "Room 2",
                recurrenceRule = "FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR",
            )
        val once = event.toShadow()
        val twice = EventShadowCodec.decodeOrEmpty(EventShadowCodec.encode(once))
        assertEquals(once, twice, "reading back a written event's shadow must not drift")
    }

    /**
     * A row written before the typed form is still read.
     *
     * The old rows held epoch millis and an `allDay` flag beside them. An installed app
     * has rows like that, and they must not become unreadable — and an all-day event must
     * not come back as a timed one, which would make the app rewrite it as an appointment
     * at midnight.
     */
    @Test
    fun `a legacy row is still read`() {
        val legacy =
            """
            {"title":"Dentist","description":null,
             "startsAt":${Instant.parse("2026-10-06T00:00:00Z").toEpochMilliseconds()},
             "endsAt":${Instant.parse("2026-10-07T00:00:00Z").toEpochMilliseconds()},
             "allDay":true,"location":null,"recurrenceRule":null}
            """.trimIndent()

        val decoded = EventShadowCodec.decodeOrEmpty(legacy)

        assertEquals("Dentist", decoded.title)
        assertEquals(
            EventBoundary.Day(LocalDate.parse("2026-10-06")),
            decoded.startsAt,
            "a legacy all-day row must not come back as a timed boundary",
        )
        assertEquals(
            EventBoundary.Day(LocalDate.parse("2026-10-07")),
            decoded.endsAt,
        )
    }

    /** A legacy timed row keeps its moment. */
    @Test
    fun `a legacy timed row keeps its moment`() {
        val legacy =
            """
            {"title":"Standup","description":null,
             "startsAt":${t0.toEpochMilliseconds()},
             "endsAt":${t1.toEpochMilliseconds()},
             "allDay":false,"location":null,"recurrenceRule":null}
            """.trimIndent()

        val decoded = EventShadowCodec.decodeOrEmpty(legacy)

        assertEquals(EventBoundary.Moment(t0), decoded.startsAt)
        assertEquals(EventBoundary.Moment(t1), decoded.endsAt)
    }
}
