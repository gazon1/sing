package com.singularity.todo.dependencyusage

import java.io.File

/**
 * The two files the gate reads beside the tree.
 *
 * The allowlist holds the findings the project accepts, and the ceiling is
 * the line count at the moment the gate landed: lowering it is the point. The
 * list is debt, and a rule that only stops new entries is a rule that lets the
 * debt be extended indefinitely by paperwork.
 *
 * The known-used file is the bar a scan has to clear. If the scan cannot see
 * one of these as used, the scan is blind — not lucky. A scan that reports
 * nothing looks exactly like a scan that is right.
 */
object GateData {
    /** Accepted findings, and the ceiling on how many there may be. */
    data class Allowlist(
        val entries: Set<String>,
        val ceiling: Int?,
    )

    /**
     * The accepted findings, and the ceiling.
     *
     * Comments and blank lines are not entries: the file is mostly prose
     * explaining *why* each dependency is exempt, and a parser that counted
     * that prose would report a ceiling nobody set.
     */
    fun allowlist(root: File): Allowlist {
        val path = File(root, "scripts/dependency-usage-allowlist.txt")
        val entries = mutableSetOf<String>()
        if (path.isFile) {
            path.readLines().forEach { line ->
                val entry = line.substringBefore("#").trim()
                if (entry.isNotEmpty()) entries += entry
            }
        }
        val ceilingFile = File(root, "scripts/dependency-usage-allowlist.ceiling")
        val ceiling =
            if (ceilingFile.isFile) {
                ceilingFile.readText().trim().toInt()
            } else {
                null
            }
        return Allowlist(entries, ceiling)
    }

    /**
     * The dependencies the project claims to use, and the evidence for the
     * claim.
     *
     * The format is `<coordinate> | <source set> | <evidence>`. Comments and
     * blank lines are not records.
     */
    fun knownUsed(root: File): Map<String, String> {
        val path = File(root, "scripts/dependency-usage-known-used.txt")
        if (!path.isFile) return emptyMap()
        val records = mutableMapOf<String, String>()
        path.readLines().forEach { line ->
            val text = line.substringBefore("#").trim()
            if (text.isEmpty()) return@forEach
            val parts = text.split("|").map { it.trim() }
            if (parts.isEmpty() || parts[0].isEmpty()) return@forEach
            records[parts[0]] = if (parts.size > 2) parts[2] else ""
        }
        return records
    }
}
