package com.singularity.todo.core.database

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The manual migrations, held to the versions they claim.
 *
 * ## What this is for
 *
 * A hand-written migration states the step it covers twice: in its name
 * (`Migration45To46`) and in the pair of versions it hands to `Migration` — which
 * Room exposes as `startVersion` and `endVersion`. The two can disagree, and
 * nothing else in the build notices: the class compiles, Room accepts it, and
 * the step it was supposed to cover is left uncovered until a user with a
 * database at that version opens the app.
 *
 * This test reads the versions off the instances Room is actually given —
 * `AppDatabaseFactory.manualMigrations` is the list the factory registers —
 * rather than off a source file. That is the difference between checking what
 * the program does and checking what a file says it does: a list the factory
 * does not register is a migration that does not exist, and no amount of
 * reading Kotlin sources proves otherwise.
 *
 * ## Why the name is part of the contract
 *
 * The class name says which step the migration covers, and the test holds the
 * two together: `Migration45To46` must cover `45 → 46`. The name is what the
 * Python gate reads too — it names the class of every manual step, and it
 * cannot read the versions out of a Kotlin declaration without becoming a
 * second parser of a language it does not own. So the convention is checked on
 * both sides: here, against the real instances, and there, against the list of
 * manual steps.
 */
@Tag("fast")
class ManualMigrationRegistrationTest {
    @Test
    fun `every manual migration covers the step its class is named for`() {
        for (migration in AppDatabaseFactory.manualMigrations) {
            val name = migration::class.simpleName
            assertNotNull(name, "${migration::class} has no name to check its versions against")
            assertEquals(
                "Migration${migration.startVersion}To${migration.endVersion}",
                name,
                "$name covers v${migration.startVersion} -> v${migration.endVersion}, but its name " +
                    "says it covers a different step",
            )
        }
    }

    @Test
    fun `no two manual migrations cover the same step`() {
        val steps = AppDatabaseFactory.manualMigrations.map { it.startVersion to it.endVersion }
        assertEquals(
            steps.size,
            steps.distinct().size,
            "the same step is migrated twice: $steps",
        )
    }

    @Test
    fun `every manual migration covers a step inside the supported range`() {
        for (migration in AppDatabaseFactory.manualMigrations) {
            val step = "v${migration.startVersion} -> v${migration.endVersion}"
            assertTrue(
                migration.startVersion < migration.endVersion,
                "$step is not a step: a migration has to move the schema forward",
            )
            assertTrue(
                migration.startVersion >= OLDEST_SUPPORTED_SCHEMA_VERSION,
                "$step starts below the supported floor (v$OLDEST_SUPPORTED_SCHEMA_VERSION). " +
                    "A database at that version would be upgradeable while the floor says it is not",
            )
            assertTrue(
                migration.endVersion <= SCHEMA_VERSION,
                "$step ends above the current schema version (v$SCHEMA_VERSION)",
            )
        }
    }
}
