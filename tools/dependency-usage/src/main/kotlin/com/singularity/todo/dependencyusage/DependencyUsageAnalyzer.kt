package com.singularity.todo.dependencyusage

import java.io.File

/** A declared dependency that contributes packages nothing imports. */
data class Finding(
    val coordinate: String,
    val roots: List<String>,
    val sourceSets: List<String>,
)

/**
 * What the gate has to say, and what it has to answer.
 *
 * The exit code is the answer: 0 is a clean tree, 1 is a finding, and 2 is a
 * measurement that failed. A gate that cannot measure must not report a pass —
 * "no findings" and "nothing was examined" look the same to the reader.
 */
data class Report(
    val exitCode: Int,
    val output: List<String>,
    val errors: List<String>,
) {
    companion object {
        /** No unused dependency. */
        const val OK = 0

        /** A declared dependency that nothing imports. */
        const val FINDINGS = 1

        /** The scan could not measure the tree. */
        const val COULD_NOT_MEASURE = 2
    }
}

/**
 * The comparison: what the tree declares against what the tree uses.
 *
 * The measurement is three things — the artifacts each source set resolved,
 * the packages those artifacts contribute, and the packages the tree's own
 * sources name. The verdict is the difference.
 */
object DependencyUsageAnalyzer {
    /** The floor below which a scan is a failure, not a pass. */
    const val MIN_ARTEFACTS = 50

    /** The resolved artifacts of the tree: the source set, the coordinate, the file. */
    data class Resolved(
        val sourceSet: String,
        val coordinate: String,
        val file: File,
    )

    /** The verdict of the gate over the tree at [root], given the resolution in [resolved]. */
    fun analyze(
        root: File,
        resolved: File,
        quiet: Boolean,
    ): Report {
        val rows = loadResolved(resolved)
        if (rows.isEmpty()) {
            return Report(
                Report.COULD_NOT_MEASURE,
                emptyList(),
                listOf("could not measure: resolved file not found or empty: $resolved"),
            )
        }

        // Coordinate → package roots, and coordinate → the source sets that resolved it.
        val roots = mutableMapOf<String, MutableSet<String>>()
        val sourceSets = mutableMapOf<String, MutableSet<String>>()
        rows.forEach { row ->
            roots.getOrPut(row.coordinate) { mutableSetOf() } += PackageRoots.of(row.file)
            sourceSets.getOrPut(row.coordinate) { mutableSetOf() } += row.sourceSet
        }

        // Positive control: a gate that scanned nothing reports "no findings",
        // which is indistinguishable from a clean tree.
        if (rows.size < MIN_ARTEFACTS) {
            return Report(
                Report.COULD_NOT_MEASURE,
                emptyList(),
                listOf(
                    "could not measure: only ${rows.size} artifacts resolved " +
                        "(floor $MIN_ARTEFACTS) — treating this as a scan failure, not a pass",
                ),
            )
        }

        val imports = SourceUsage.SOURCE_SETS.keys.associateWith { SourceUsage.importsFor(it, root) }
        val qualified = SourceUsage.qualifiedReferences(root)
        val declared = DeclaredDependencies.declared(root)
        val declaredModules = declared.values.toSet()

        val findings = mutableListOf<Finding>()
        roots.keys.sorted().forEach { coordinate ->
            val packageRoots = roots.getValue(coordinate)
            // A metadata-only artifact contributes no package; it cannot be
            // matched and is not evidence of anything.
            if (packageRoots.isEmpty()) return@forEach
            if (coordinate !in declaredModules) return@forEach
            val sets = sourceSets.getValue(coordinate)
            // A package named in code without an import is still a use — the DI
            // modules are full of fully-qualified names.
            val used =
                sets.any { set ->
                    imports[set].orEmpty().any { import ->
                        packageRoots.any { import == it || import.startsWith("$it.") }
                    }
                } || packageRoots.any { it in qualified }
            if (!used) {
                findings += Finding(coordinate, packageRoots.sorted().take(3), sets.sorted())
            }
        }

        // A declared dependency whose artifact never resolved at all is a
        // different failure — a typo'd coordinate, or a configuration that does
        // not cover it — and must not be read as "used".
        val unmeasured = declared.entries.filter { it.value !in roots }

        // The blind-spot check, before anything is reported. A dependency this
        // project demonstrably uses landing in the findings means the scan
        // cannot see it — which is a failure of the measurement, not a fact
        // about the dependency.
        val found = findings.map { it.coordinate }.toSet()
        val blind = mutableListOf<String>()
        GateData.knownUsed(root).entries.sortedBy { it.key }.forEach { (coordinate, evidence) ->
            when {
                coordinate !in declaredModules ->
                    blind +=
                        "$coordinate — the project no longer declares it; remove the " +
                            "claim from scripts/dependency-usage-known-used.txt"

                coordinate !in roots ->
                    blind +=
                        "$coordinate — it did not resolve in any source set this gate " +
                            "scans, so the scan cannot see it at all"

                coordinate in found ->
                    blind +=
                        "$coordinate — the scan reports it as unused, and the project " +
                            "uses it (${evidence.ifEmpty { "no evidence recorded" }})"
            }
        }
        if (blind.isNotEmpty()) {
            return Report(
                Report.COULD_NOT_MEASURE,
                emptyList(),
                buildList {
                    add("")
                    add("could not measure: the scan cannot see dependencies this project uses.")
                    add("A finding here would be a fact about the scan, not about the dependency:")
                    add("")
                    blind.forEach { add("  $it") }
                    add("")
                    add(
                        "Either the scan lost the ability to see a source set (a KMP module's " +
                            "commonMain does not reach a JVM-bytecode analysis), or the project " +
                            "stopped using the dependency — in which case remove the claim " +
                            "from scripts/dependency-usage-known-used.txt.",
                    )
                },
            )
        }

        val output = mutableListOf<String>()
        if (!quiet) {
            output +=
                "scanned ${rows.size} resolved artifacts across ${roots.size} coordinates; " +
                    "${declaredModules.size} of them declared by this project"
            if (unmeasured.isNotEmpty()) {
                output +=
                    "${unmeasured.size} declared dependencies resolve in other source sets " +
                        "only (tests, detekt, other modules) — not examined here"
            }
        }

        if (findings.isEmpty()) {
            if (!quiet) output += "no unused dependencies"
            return Report(Report.OK, output, emptyList())
        }

        val allowlist = GateData.allowlist(root)
        val unexpected = (found - allowlist.entries).sorted()
        val stale = (allowlist.entries - found).sorted()
        val errors = mutableListOf<String>()

        if (unexpected.isNotEmpty()) {
            errors += ""
            errors +=
                "${unexpected.size} declared dependencies contribute packages nothing " +
                    "imports and are not in the allowlist:"
            errors += ""
            unexpected.forEach { errors += "  $it" }
            errors += ""
            errors +=
                "Remove the dependency, or — if it is genuinely used through a reflection " +
                    "lookup, a service loader, or an annotation processor — add it to " +
                    "scripts/dependency-usage-allowlist.txt with the reason it cannot be " +
                    "seen by an import."
            return Report(Report.FINDINGS, output, errors)
        }

        val ceiling = allowlist.ceiling
        if (ceiling != null && allowlist.entries.size > ceiling) {
            errors += ""
            errors +=
                "the allowlist grew from $ceiling to ${allowlist.entries.size} entries. " +
                    "Exempting a dependency is not the same as removing it: either delete " +
                    "the dependency (and its line here), or state the exemption and raise " +
                    "scripts/dependency-usage-allowlist.ceiling in the same commit — with a " +
                    "reason, not a number."
            return Report(Report.FINDINGS, output, errors)
        }

        if (stale.isNotEmpty()) {
            // Not a failure: a dependency that became used again, or a typo'd
            // coordinate, should not hold the gate red. Worth saying out loud,
            // because a stale line is indistinguishable from a not-yet-checked one.
            errors += ""
            errors +=
                "note: ${stale.size} allowlist entries no longer match any finding — " +
                    "the dependency is now used, or the coordinate is wrong: " +
                    stale.joinToString(", ")
        }

        if (!quiet) {
            output +=
                "no unexpected unused dependencies " +
                    "(${findings.size} known, allowlisted, tracked in #211)"
        }
        return Report(Report.OK, output, errors)
    }

    /** The rows of the resolution manifest: the source set, the coordinate, the file. */
    private fun loadResolved(path: File): List<Resolved> {
        if (!path.isFile) return emptyList()
        return path.readLines().mapNotNull { line ->
            val parts = line.split("\t")
            if (parts.size != 3) return@mapNotNull null
            val sourceSet = parts[0]
            if (sourceSet !in SourceUsage.SOURCE_SETS) return@mapNotNull null
            Resolved(sourceSet, parts[1], File(parts[2]))
        }
    }
}
