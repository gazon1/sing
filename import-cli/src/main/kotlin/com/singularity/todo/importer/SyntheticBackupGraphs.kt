package com.singularity.todo.importer

import com.singularity.todo.core.backup.BackupPayload
import org.jgrapht.Graph
import org.jgrapht.alg.cycle.CycleDetector
import org.jgrapht.graph.DefaultEdge
import org.jgrapht.graph.builder.GraphTypeBuilder
import org.jgrapht.traverse.BreadthFirstIterator

/**
 * Narrow adapter from synthetic-backup DTO collections to JGraphT graphs.
 *
 * This is the only place in :import-cli that imports JGraphT. DTOs and serialized backup
 * payloads stay the public boundary; JGraphT types do not leak into backup models or app code.
 *
 * Graph domains (three different semantics, never mixed):
 * - Project hierarchy: vertex = project id, edge = childProjectId -> parentProjectId.
 * - Task hierarchy:    vertex = task id,    edge = childTaskId   -> parentTaskId.
 * - Task dependencies:  vertex = task id,    edge = taskId        -> dependsOnTaskId
 *   (a task depends on / is blocked by dependsOnTaskId, matching TaskDependencyDto).
 *
 * Edge direction is documented and locked by tests. For hierarchies the child->parent
 * direction makes "follow the edge" mean "walk to parent", which is the same direction the
 * generator/validator used before this adapter existed.
 *
 * Cycle detection uses [CycleDetector]. In JGraphT 1.5.3 [CycleDetector.findCycles] uses
 * KosarajuStrongConnectivityInspector (iterative in 1.5.3) and reports vertices that participate
 * in directed cycles (SCC size > 1 or self-loop). We rely on this exact algorithm after verifying
 * it on 50k+ vertex deep chains in tests (see SyntheticBackupGraphAlgorithmsTest).
 */
internal object SyntheticBackupGraphs {

    /** Builds a child->parent graph for project hierarchy edges. */
    fun projectHierarchyGraph(payload: BackupPayload): Graph<String, DefaultEdge> {
        val parentById = HashMap<String, String?>(payload.projects.size * 2)
        payload.projects.forEach { parentById[it.id] = it.parentId }
        return hierarchyGraph(parentById.keys) { id -> parentById[id] }
    }

    /** Builds a child->parent graph for task hierarchy edges. */
    fun taskHierarchyGraph(payload: BackupPayload): Graph<String, DefaultEdge> {
        val parentById = HashMap<String, String?>(payload.tasks.size * 2)
        payload.tasks.forEach { parentById[it.id] = it.parentTaskId }
        return hierarchyGraph(parentById.keys) { id -> parentById[id] }
    }

    /**
     * Builds a child->parent hierarchy graph from ids and a parent lookup.
     *
     * Self-edges and edges to missing parents are ignored by edge creation only where the
     * referenced vertex is missing; a self-loop is represented faithfully so cycle detection can
     * see it. Domain validation reports missing references / self-parents separately.
     */
    fun hierarchyGraph(
        ids: Collection<String>,
        parentOf: (String) -> String?,
    ): Graph<String, DefaultEdge> {
        val graph = directedGraph<String>()
        ids.forEach { graph.addVertex(it) }
        ids.forEach { id ->
            val parent = parentOf(id) ?: return@forEach
            if (!graph.containsVertex(parent)) return@forEach
            if (parent == id) {
                // Self-loop: represent it faithfully so cycle detection can see it.
                graph.addEdge(id, id)
            } else {
                graph.addEdge(id, parent)
            }
        }
        return graph
    }

    /**
     * Builds a taskId -> dependsOnTaskId graph for task dependency edges.
     *
     * Only tasks present in [payload.tasks] are added as vertices; edges whose endpoints are
     * missing are ignored here because reference existence is validated separately by
     * [SyntheticBackupValidator].
     */
    fun taskDependencyGraph(payload: BackupPayload): Graph<String, DefaultEdge> {
        val graph = directedGraph<String>()
        payload.tasks.forEach { graph.addVertex(it.id) }
        payload.taskDependencies.forEach { dep ->
            if (!graph.containsVertex(dep.taskId) || !graph.containsVertex(dep.dependsOnTaskId)) return@forEach
            // Keep the first edge for a pair; uniqueness is validated separately.
            if (!graph.containsEdge(dep.taskId, dep.dependsOnTaskId)) {
                graph.addEdge(dep.taskId, dep.dependsOnTaskId)
            }
        }
        return graph
    }

    /**
     * Returns one vertex that participates in a directed cycle, or null when acyclic.
     *
     * Used for diagnostics. Picks the smallest vertex id (natural String order) from
     * cycle-participating vertices so error messages are deterministic.
     */
    fun findCycleVertex(graph: Graph<String, DefaultEdge>): String? =
        CycleDetector(graph).findCycles().minOrNull()

    /**
     * Returns all vertices participating in any directed cycle (SCC size > 1 or self-loop).
     * Empty when acyclic.
     */
    fun cycleVertices(graph: Graph<String, DefaultEdge>): Set<String> = CycleDetector(graph).findCycles()

    /**
     * Computes depths for a child->parent forest graph.
     *
     * Roots (no parent / out-degree 0) have depth 1. Children have parent depth + 1.
     * Uses JGraphT [BreadthFirstIterator] over a parent->children (edge-reversed) view, so
     * traversal is iterative and stack-safe. The graph must be acyclic.
     *
     * Returns a map containing every vertex present in [childToParentGraph].
     */
    fun depthsByParentChildBfs(childToParentGraph: Graph<String, DefaultEdge>): Map<String, Int> {
        val depths = HashMap<String, Int>(childToParentGraph.vertexSet().size * 2)
        val roots = childToParentGraph.vertexSet().filter { childToParentGraph.outDegreeOf(it) == 0 }.sorted()
        // Build a parent->children adjacency view by reversing edges.
        val parentToChildren = directedGraph<String>()
        childToParentGraph.vertexSet().forEach { parentToChildren.addVertex(it) }
        childToParentGraph.edgeSet().forEach { edge ->
            val child = childToParentGraph.getEdgeSource(edge)
            val parent = childToParentGraph.getEdgeTarget(edge)
            // edge in reversed view: parent -> child
            if (!parentToChildren.containsEdge(parent, child)) {
                parentToChildren.addEdge(parent, child)
            }
        }
        for (root in roots) {
            if (root in depths) continue
            depths[root] = 1
            val iterator = BreadthFirstIterator(parentToChildren, root)
            while (iterator.hasNext()) {
                val vertex = iterator.next()
                val vertexDepth = depths[vertex] ?: continue
                parentToChildren.outgoingEdgesOf(vertex).forEach { edge ->
                    val child = parentToChildren.getEdgeTarget(edge)
                    if (child !in depths) {
                        depths[child] = vertexDepth + 1
                    }
                }
            }
        }
        // Defensive: vertices not reachable from any root (should not happen in a forest) get depth 1.
        childToParentGraph.vertexSet().forEach { id -> depths.putIfAbsent(id, 1) }
        return depths
    }

    private fun <V> directedGraph(): Graph<V, DefaultEdge> =
        GraphTypeBuilder
            .directed<V, DefaultEdge>()
            .allowingMultipleEdges(false)
            .allowingSelfLoops(true) // self-loops are detected/reported; validator rejects them explicitly
            .edgeClass(DefaultEdge::class.java)
            .buildGraph()
}
