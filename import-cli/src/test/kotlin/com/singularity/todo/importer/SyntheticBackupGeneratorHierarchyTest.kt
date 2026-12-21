package com.singularity.todo.importer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyntheticBackupGeneratorHierarchyTest {
    @Test
    fun `depth boundary detaches only overflow node and preserves detached subtree`() {
        val base = SyntheticBackupGenerator.defaultParams(GenerateProfile.TASKS_1K, seed = 1L)
        val params =
            base.copy(
                projects = 5,
                taskHierarchyDepth = 3,
                tasks = 10,
                notes = 0,
                checklistItems = 0,
                tags = 0,
                dependencyDensity = 0.0,
            )

        // A -> B -> C -> D -> E (depths 1..5). maxDepth=3 should detach D only.
        // D becomes a root and keeps E as child (E depth becomes 2).
        val seedProjects =
            listOf(
                project(id = "A", parentId = null),
                project(id = "B", parentId = "A"),
                project(id = "C", parentId = "B"),
                project(id = "D", parentId = "C"),
                project(id = "E", parentId = "D"),
            )

        val sanitized = invokeSanitize(seedProjects, maxDepth = 3)
        val byId = sanitized.associateBy { it.id }

        assertNull(byId.getValue("A").parentId)
        assertEquals("A", byId.getValue("B").parentId)
        assertEquals("B", byId.getValue("C").parentId)
        assertNull(byId.getValue("D").parentId, "overflow node at depth 4 must be detached")
        assertEquals("D", byId.getValue("E").parentId, "detached subtree must keep its internal edge")

        val depths =
            SyntheticBackupGraphs.depthsByParentChildBfs(
                SyntheticBackupGraphs.hierarchyGraph(byId.keys) { id -> byId[id]?.parentId },
            )
        assertEquals(1, depths.getValue("A"))
        assertEquals(2, depths.getValue("B"))
        assertEquals(3, depths.getValue("C"))
        assertEquals(1, depths.getValue("D"))
        assertEquals(2, depths.getValue("E"))
        assertTrue(depths.values.all { it <= 3 })
        // silence unused warning
        assertEquals(10, params.tasks)
    }

    private fun invokeSanitize(
        projects: List<com.singularity.todo.core.backup.ProjectDto>,
        maxDepth: Int,
    ): List<com.singularity.todo.core.backup.ProjectDto> {
        val m =
            SyntheticBackupGenerator::class.java.getDeclaredMethod(
                "sanitizeProjectHierarchy",
                List::class.java,
                Int::class.javaPrimitiveType,
            )
        m.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return m.invoke(
            SyntheticBackupGenerator,
            projects,
            maxDepth,
        ) as List<com.singularity.todo.core.backup.ProjectDto>
    }

    private fun project(
        id: String,
        parentId: String?,
    ): com.singularity.todo.core.backup.ProjectDto =
        com.singularity.todo.core.backup.ProjectDto(
            id = id,
            name = id,
            color = 0,
            description = "",
            createdAt = 0L,
            updatedAt = 0L,
            parentId = parentId,
            sortOrder = 0,
        )
}
