package com.singularity.todo.arch

import java.io.File

/**
 * Every production source the architecture gates read.
 *
 * ## Two trees, one list
 *
 * - the `commonMain` roots of every production module, through the shared
 *   Konsist scope ([CommonMainKonsistScope]);
 * - the platform production roots — `:shared`'s `jvmMain`, `androidMain` and
 *   `jvmAndroidMain`, and `:desktopApp`'s `main` — which the build declares as
 *   `platformProductionRoots`.
 *
 * A gate that reads one tree says nothing about the other, and the platform
 * roots hold feature code too: a screen that lives in `jvmMain` is feature UI
 * like any other. A gate that watched the shared sources only would miss it.
 *
 * ## What a source carries
 *
 * Its path — for the report — and its text, which is parsed once by
 * [KotlinReferences]. The parse is the expensive part, and the tree does not
 * change while the run is going, so it is kept with the source.
 */
internal object ProductionSources {
    /** The `commonMain` roots of every production module. */
    fun common(): List<ProductionSource> =
        CommonMainKonsistScope.scope.files.map { file ->
            ProductionSource(path = file.path, text = file.text)
        }

    /**
     * The platform production roots, read as sources.
     *
     * The roots are a parameter so that a control can point the same reading at
     * a directory of its own — the platform scan is the same scan, and a control
     * that could only prove the shared scan would prove nothing about it.
     */
    fun platform(roots: List<String> = platformRoots()): List<ProductionSource> =
        roots.flatMap { root ->
            File(root)
                .walkTopDown()
                .filter { file -> file.isFile && file.extension == "kt" }
                .map { file -> ProductionSource(path = file.path, text = file.readText()) }
                .toList()
        }

    /** Every production source: the shared roots and the platform roots. */
    fun all(): List<ProductionSource> = (common() + platform()).distinctBy { source -> source.path }

    /**
     * The platform production roots, as the build declares them.
     *
     * From the build, not from an assumption: a root that is not declared is a
     * root that is not read, and a scan of less code reports green exactly like a
     * scan of all of it.
     */
    fun platformRoots(): List<String> =
        (System.getProperty("platformProductionRoots") ?: "")
            .split(File.pathSeparator)
            .filter { root -> root.isNotBlank() }
}

/**
 * One production source: where it is, and what it says.
 *
 * The package the file declares is what it is filed as — a file whose path does
 * not mirror its package is still in the package it declares, and a gate that
 * classified it by its path would classify it wrongly.
 */
internal class ProductionSource(val path: String, val text: String) {
    /** The names the file uses, read from its syntax tree. */
    val references: References by lazy { KotlinReferences.of(text, File(path).name) }

    /** The package the file declares. */
    val packageName: String get() = references.packageName
}
