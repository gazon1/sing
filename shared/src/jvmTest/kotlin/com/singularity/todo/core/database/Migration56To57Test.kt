package com.singularity.todo.core.database

import androidx.sqlite.execSQL
import com.singularity.todo.feature.calendarSync.data.CalendarImportEventEntity
import com.singularity.todo.feature.calendarSync.data.GoogleEventShadowEntity
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The upgrade that gives a Google event its calendar.
 *
 * A Google event id is unique inside one calendar and says nothing about the calendar next
 * to it, so the identity of an event is the triple `(user, calendar, event)`. The old key was
 * the pair, and a pair cannot hold two rows that differ only in the calendar — the second
 * row replaced the first, and one calendar's event was lost together with the shadow that
 * said which task it belonged to.
 *
 * These tests run against the real Room database, because the property they check *is* the
 * table's key: a fake that keys rows any way it likes would pass while the real table
 * replaced a row, which is the defect itself.
 */
@Tag("slow")
class Migration56To57Test {
    @field:AutoClose
    private val fixture = DatabaseTestFixture.onDisk()

    /** A v56 database with one shadow and one offered event in it. */
    private fun openMigrated(): AppDatabase {
        fixture.connect().use { connection ->
            applyExportedSchema(56, connection)
            connection.execSQL(
                "INSERT INTO google_event_shadow " +
                    "(user_id, event_id, task_id, calendar_id, etag, base_json, " +
                    "remote_updated_at, cancelled_at, last_synced_at) " +
                    "VALUES ('u1', 'e1', 't1', 'work', 'etag-1', '{\"title\":\"Old\"}', 111, NULL, 222)",
            )
            connection.execSQL(
                "INSERT INTO calendar_import_event " +
                    "(user_id, event_id, calendar_id, title, description, location, starts_at, ends_at, " +
                    "all_day, recurrence_rule, etag, last_synced_at, imported_at, task_id, conflicted_field) " +
                    "VALUES ('u1', 'e2', 'work', 'Dentist', NULL, 'Clinic', 1000, 2000, 0, NULL, 'etag-2', 10, 20, NULL, NULL)",
            )
        }
        return fixture.database()
    }

    @Test
    fun `a shadow keeps its ancestor, its task and its calendar`() =
        runTest {
            val db = openMigrated()
            try {
                val row = assertNotNull(db.googleEventShadowDao().get("u1", "work", "e1"))

                assertEquals("t1", row.taskId, "the task the event belongs to survives")
                assertEquals("work", row.calendarId, "the calendar the event belongs to survives")
                assertEquals("etag-1", row.etag, "the revision Google gave survives")
                assertEquals("{\"title\":\"Old\"}", row.baseJson, "the ancestor survives")
                assertEquals(111L, row.remoteUpdatedAt)
                assertEquals(222L, row.lastSyncedAt)
            } finally {
                db.close()
            }
        }

    @Test
    fun `an offered event keeps its title, its calendar and its offer`() =
        runTest {
            val db = openMigrated()
            try {
                val row = assertNotNull(db.calendarImportEventDao().get("u1", "work", "e2"))

                assertEquals("Dentist", row.title)
                assertEquals("Clinic", row.location)
                assertEquals("work", row.calendarId)
                assertEquals(1000L, row.startsAt)
                assertNull(row.taskId, "an event nobody adopted stays an offer")
            } finally {
                db.close()
            }
        }

    @Test
    fun `the same event id lives in two calendars at the same time`() =
        runTest {
            val db = openMigrated()
            try {
                db.googleEventShadowDao().upsert(shadow(calendarId = "work", taskId = "t-work"))
                db.googleEventShadowDao().upsert(shadow(calendarId = "personal", taskId = "t-personal"))

                assertEquals(
                    "t-work",
                    db.googleEventShadowDao().get("u1", "work", "e1")?.taskId,
                    "the work calendar keeps its own event",
                )
                assertEquals(
                    "t-personal",
                    db.googleEventShadowDao().get("u1", "personal", "e1")?.taskId,
                    "the personal calendar keeps its own event",
                )
            } finally {
                db.close()
            }
        }

    @Test
    fun `changing one calendar's row leaves the other calendar's alone`() =
        runTest {
            val db = openMigrated()
            try {
                db.googleEventShadowDao().upsert(shadow(calendarId = "work", taskId = "t-work"))
                db.googleEventShadowDao().upsert(shadow(calendarId = "personal", taskId = "t-personal"))

                db.googleEventShadowDao().upsert(shadow(calendarId = "work", taskId = "t-new"))
                db.googleEventShadowDao().delete("u1", "work", "e1")

                assertNull(
                    db.googleEventShadowDao().get("u1", "work", "e1"),
                    "the work calendar's row is gone",
                )
                assertEquals(
                    "t-personal",
                    db.googleEventShadowDao().get("u1", "personal", "e1")?.taskId,
                    "the personal calendar's row is untouched",
                )
            } finally {
                db.close()
            }
        }

    @Test
    fun `two offered events with the same id link to their own tasks`() =
        runTest {
            val db = openMigrated()
            try {
                db.calendarImportEventDao().upsert(importRow(calendarId = "work", title = "Dentist"))
                db.calendarImportEventDao().upsert(importRow(calendarId = "personal", title = "Grocery"))

                db.calendarImportEventDao().linkTask("u1", "work", "e9", "task-work")

                assertEquals(
                    "task-work",
                    db.calendarImportEventDao().get("u1", "work", "e9")?.taskId,
                    "the work calendar's offer became a task",
                )
                assertEquals(
                    null,
                    db.calendarImportEventDao().get("u1", "personal", "e9")?.taskId,
                    "the personal calendar's offer is still an offer",
                )
                assertEquals(
                    "Grocery",
                    db.calendarImportEventDao().get("u1", "personal", "e9")?.title,
                    "and it is still its own event",
                )
            } finally {
                db.close()
            }
        }

    private fun shadow(
        calendarId: String,
        taskId: String,
    ) = GoogleEventShadowEntity(
        userId = "u1",
        eventId = "e1",
        taskId = taskId,
        calendarId = calendarId,
        etag = "etag-1",
        baseJson = "{\"title\":\"Old\"}",
        remoteUpdatedAt = 111,
        lastSyncedAt = 222,
    )

    private fun importRow(
        calendarId: String,
        title: String,
    ) = CalendarImportEventEntity(
        userId = "u1",
        eventId = "e9",
        calendarId = calendarId,
        title = title,
        description = null,
        location = null,
        startsAt = 1000,
        endsAt = 2000,
        allDay = false,
        recurrenceRule = null,
        etag = "etag-9",
        lastSyncedAt = 10,
        importedAt = 20,
        taskId = null,
    )
}
