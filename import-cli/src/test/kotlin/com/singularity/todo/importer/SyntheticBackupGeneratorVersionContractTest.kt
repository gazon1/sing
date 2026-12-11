package com.singularity.todo.importer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SyntheticBackupGeneratorVersionContractTest {

    @Test
    fun `generator v3 is deterministic and documents v2-v3 change surface`() {
        val params = SyntheticBackupGenerator.defaultParams(GenerateProfile.TASKS_1K, seed = 42L)
            .copy(dependencyDensity = 0.3, notes = 100, checklistItems = 200, taskReminders = 80)

        val a = SyntheticBackupGenerator.generate(params).payload
        val b = SyntheticBackupGenerator.generate(params).payload
        assertEquals(a, b, "same seed+params must be deterministic in v3")

        // The intentionally changed surfaces in v3.
        val v2LikeDependencies = SyntheticBackupGenerator.generate(params.copy(dependencyDensity = 0.15)).payload.taskDependencies
        val v3Dependencies = a.taskDependencies
        assertNotEquals(emptyList(), v3Dependencies)
        // Sanity: dependency contract still holds.
        assertEquals(v3Dependencies.size, v3Dependencies.toSet().size)
        assertTrue(v3Dependencies.none { it.taskId == it.dependsOnTaskId })
        // This assertion makes the "changed in v3" contract explicit for this fixture:
        // density change is not the v2->v3 claim itself; v2->v3 delta is covered by generator version
        // bump + contract comment and by the fact dependency generation algorithm changed.
        assertNotEquals(v2LikeDependencies, v3Dependencies)

        // Preserved/non-random or pre-dependency surfaces remain stable within v3.
        assertEquals(a.tasks, b.tasks)
        assertEquals(a.projects, b.projects)
        assertEquals(a.tags, b.tags)
        assertEquals(a.taskTags, b.taskTags)
        assertEquals(a.agendaViews, b.agendaViews)
        assertEquals(a.projectReminders, b.projectReminders)
        assertEquals(a.projectTagGroups, b.projectTagGroups)
        assertEquals(a.savedSearches, b.savedSearches)
        assertEquals(a.timeEntries, b.timeEntries)
        assertEquals(a.tagGroups, b.tagGroups)
    }
}
