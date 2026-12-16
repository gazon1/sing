package com.singularity.todo.core.database

import androidx.sqlite.execSQL
import com.singularity.todo.core.sync.ProfileLifecycleOutboxEntity
import com.singularity.todo.core.sync.ProfileLifecycleStateEntity
import com.singularity.todo.core.sync.ProfileTombstoneEntity
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

@Tag("slow")
@Tag("slow:migration")
class Migration59To60Test {
    @Test
    fun `profile rows survive and the lifecycle tables are usable`() =
        runTest {
            DatabaseTestFixture.onDisk().use { fixture ->
                fixture.connect().use { connection ->
                    applyExportedSchema(59, connection)
                    connection.execSQL(
                        "INSERT INTO profiles " +
                            "(id, name, emoji, color_idx, is_default, created_at, updated_at, user_id) " +
                            "VALUES ('p1', 'Work', '💼', 1, 0, 10, 20, 'owner-1')",
                    )
                }

                val db = fixture.database()
                assertEquals("Work", db.profileDao().getById("p1")?.name)

                db.profileLifecycleOutboxDao().insert(
                    ProfileLifecycleOutboxEntity(
                        operationId = "op-1",
                        ownerId = "owner-1",
                        profileId = "p1",
                        operation = "upsert",
                        payload = "{}",
                        createdAt = 1,
                    ),
                )
                db.profileLifecycleStateDao().insertIfAbsent(ProfileLifecycleStateEntity("owner-1"))
                assertEquals(1, db.profileLifecycleStateDao().advance("owner-1", 5))
                db.profileTombstoneDao().upsert(ProfileTombstoneEntity("owner-1", "p2", 30, 5, 2))

                assertEquals(1, db.profileLifecycleOutboxDao().countForOwner("owner-1"))
                assertEquals(5L, db.profileLifecycleStateDao().get("owner-1")?.lastLsn)
                assertEquals(2, db.profileTombstoneDao().get("owner-1", "p2")?.recoveredPatchCount)
            }
        }
}
