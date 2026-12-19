package com.singularity.todo.core.database

import androidx.sqlite.execSQL
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@Tag("slow")
@Tag("slow:migration")
class Migration60To61Test {
    @field:AutoClose
    private val fixture = DatabaseTestFixture.onDisk()

    @Test
    fun `an existing profile gets a durable token and a recreated profile gets a new token`() =
        runTest {
            fixture.connect().use { connection ->
                applyExportedSchema(60, connection)
                connection.execSQL(
                    "INSERT INTO profiles(id,name,emoji,color_idx,is_default,created_at,updated_at,user_id) " +
                        "VALUES ('profile','Work','',0,0,1,1,'owner')",
                )
            }
            val db = fixture.database()
            val profiles = db.profileDao()
            val original = assertNotNull(profiles.getById("profile"))
            val incarnation = assertNotNull(profiles.profileIncarnation(original.id))
            profiles.upsert(original.copy(name = "Renamed"))
            assertEquals(incarnation, profiles.profileIncarnation(original.id))
            db.close()
            val reopened = fixture.reopen().profileDao()
            assertEquals(incarnation, reopened.profileIncarnation(original.id))
            reopened.deleteById(original.id)
            assertNull(reopened.profileIncarnation(original.id))
            reopened.upsert(original)
            assertNotEquals(incarnation.token, assertNotNull(reopened.profileIncarnation(original.id)).token)
        }
}
