package com.singularity.todo.core.tree

/**
 * Looks up the nearest non-null value of [extract] along the ancestor chain of [startNode],
 * walking upward via [parentOf].
 *
 * Analog of `org-entry-get` with `org-agenda-use-tag-inheritance` in Org-mode.
 *
 * ## Algorithm
 *
 * Walks from [startNode] to root collecting visited keys in a `LinkedHashSet`.
 * If the same key appears twice (cycle), throws [IllegalStateException].
 * The first non-null [extract] result that satisfies [stopOn] is returned.
 *
 * ## What the default says
 *
 * [stopOn] defaults to a predicate that rejects every value, so a call without a
 * predicate walks the whole chain and answers `null`: the answer is the first
 * value that *counts*, and the default says that none of them counts. A caller
 * that wants the nearest value says so — `stopOn = { true }`.
 *
 * The default is a public contract of this function, and it is left as it is:
 * changing it would change the behaviour of every caller that relies on it,
 * which is a change of its own decision and not a package move. The predicate
 * that answers "the nearest one" belongs to the rule that wants it.
 *
 * ## Usage
 *
 * ```kotlin
 * // Inherit a value up the ancestor chain of any node type
 * val color = tasks.cascadeUp(
 *     startNode = task,
 *     keyOf = { it.id },
 *     parentOf = { it.parentId },
 *     extract = { t -> t.projectId?.let { projectColors[it] } },
 *     stopOn = { true }, // the nearest value on the way up is the answer
 * )
 * ```
 *
 * @param startNode The node to start the cascade from.
 * @param keyOf Returns the key (identity) of a node.
 * @param parentOf Returns the parent's key of a node, or `null` if the node is a root.
 * @param extract Returns the value to inherit, or `null` if this node has none.
 * @param stopOn Optional predicate — the first non-null value that satisfies it is
 *   the answer. The default rejects every value, so the walk answers `null`
 *   unless the caller says which values count.
 * @return The first non-null [extract] result satisfying [stopOn], or `null` if none found.
 *
 * @throws IllegalStateException if a cycle is detected (same key visited twice).
 */
inline fun <T, K, V> List<T>.cascadeUp(
    startNode: T,
    keyOf: (T) -> K,
    parentOf: (T) -> K?,
    extract: (T) -> V?,
    stopOn: (V) -> Boolean = { false },
): V? {
    val index = associateBy(keyOf)
    val visited = LinkedHashSet<K>()
    var currentKey: K? = keyOf(startNode)

    while (currentKey != null) {
        if (!visited.add(currentKey)) {
            throw IllegalStateException("Cycle detected in cascade chain at key: $currentKey")
        }
        val node = index[currentKey] ?: break
        val value = extract(node)
        if (value != null && stopOn(value)) {
            return value
        }
        currentKey = parentOf(node)
    }
    return null
}
