package com.singularity.todo.core.seed

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The seed link keys: what they are and which of them remove instead of seed.
 *
 * Tag: `@Tag("fast")` — no coroutines, no clock, no repository, so it can never
 * outlive a second.
 */
@Tag("fast")
class SeedLinkKeysTest {
    @Test
    fun `the historical typo is unknown`() {
        assertEquals(
            listOf("dependsOn"),
            SeedLinkKeys.unknown(listOf(SeedLinkKeys.TASK, "dependsOn")),
        )
    }

    @Test
    fun `control keys are known`() {
        assertTrue(
            SeedLinkKeys
                .unknown(
                    listOf(SeedLinkKeys.RESET, SeedLinkKeys.CLEANUP, SeedLinkKeys.SESSION, SeedLinkKeys.COUNT),
                ).isEmpty(),
        )
    }

    @Test
    fun `delete keys are the two that remove instead of seed`() {
        assertEquals(
            setOf(SeedLinkKeys.RESET, SeedLinkKeys.CLEANUP),
            SeedLinkKeys.deleteKeys,
        )
    }

    @Test
    fun `every key has a kind`() {
        assertEquals(SeedLinkKeys.all, SeedLinkKeys.kinds.keys)
    }

    @Test
    fun `a reset without a target is the content reset`() {
        // The suite has always sent `reset=content`, and a link that says
        // `reset=` alone has always meant the same thing. The second target
        // was added beside it, not in place of it.
        assertEquals(SeedResetTargets.CONTENT, SeedResetTargets.parse(null))
        assertEquals(SeedResetTargets.CONTENT, SeedResetTargets.parse(""))
        assertEquals(SeedResetTargets.CONTENT, SeedResetTargets.parse(SeedResetTargets.CONTENT))
    }

    @Test
    fun `the device key is a reset target of its own`() {
        assertEquals(SeedResetTargets.BACKUP_KEY, SeedResetTargets.parse(SeedResetTargets.BACKUP_KEY))
    }

    @Test
    fun `an unknown reset target names no target`() {
        // A target nobody knows is a typo, and a typo that silently wiped the
        // rows of the profile would be worse than one that says so.
        assertEquals(null, SeedResetTargets.parse("backupKeys"))
        assertEquals(null, SeedResetTargets.parse("everything"))
    }

    @Test
    fun `every reset target is known`() {
        assertEquals(SeedResetTargets.all, setOf(SeedResetTargets.CONTENT, SeedResetTargets.BACKUP_KEY))
    }
}
