package com.singularity.todo.dependencyusage

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * The package roots an artifact contributes, read from its contents.
 *
 * A Gradle coordinate does not determine an import package:
 * `org.jetbrains.compose.material3:material3` is imported as
 * `androidx.compose.material3`, and `io.insert-koin:koin-core` as
 * `org.koin.core`. So "is this dependency used?" cannot be answered from a
 * coordinate — it needs the packages an artifact actually ships.
 *
 * Two shapes of archive:
 *
 *  * a `.jar` — the class files are in it, and a KMP library's compiled code
 *    arrives as a `.klib` packaged inside the metadata jar as
 *    `linkdata/package_<fqcn>/`;
 *  * an `.aar` — an Android archive that wraps the code in `classes.jar`.
 *
 * Reading the JVM class layout alone would make every KMP dependency look
 * package-free, and that set is exactly the one that holds every wrong answer
 * (compose, koin, markdown, okio).
 */
object PackageRoots {
    /** A package-bearing class file: the package is every directory above the class. */
    private val CLASS_ENTRY = Regex("^((?:\\w+/)+)[\\w\$]+\\.class$")

    /** The link data of a KMP library: the package it contributes, inside the metadata jar. */
    private val LINK_DATA = Regex("(?:^|/)linkdata/package_([\\w.]+)/")

    /** The package roots the artifact at [file] contributes. */
    fun of(file: File): Set<String> {
        if (!file.exists()) return emptySet()
        return try {
            if (file.extension == "aar") rootsOfAar(file) else rootsOfNames(namesIn(file))
        } catch (e: IOException) {
            // A file that is not an archive contributes nothing. It is not an
            // error: an artifact that cannot be read is an artifact whose
            // packages are unknown, and "unknown" is not "unused".
            emptySet()
        }
    }

    /** The names inside the archive at [file]. */
    private fun namesIn(file: File): List<String> =
        ZipFile(file).use { archive ->
            archive.entries().asSequence().map { it.name }.toList()
        }

    /** The package roots the `classes.jar` of the Android archive at [file] contributes. */
    private fun rootsOfAar(file: File): Set<String> {
        val classes =
            ZipFile(file).use { archive ->
                // An .aar may carry no code at all (resources only) — then it
                // contributes no package, which is not an error.
                val entry = archive.getEntry("classes.jar") ?: return@use ByteArray(0)
                archive.getInputStream(entry).readBytes()
            }
        return rootsOfNames(namesInBytes(classes))
    }

    /** The names inside the archive held in [bytes]. */
    private fun namesInBytes(bytes: ByteArray): List<String> {
        val names = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { stream ->
            var entry = stream.nextEntry
            while (entry != null) {
                names += entry.name
                entry = stream.nextEntry
            }
        }
        return names
    }

    /** The package roots the entries named [names] contribute. */
    private fun rootsOfNames(names: List<String>): Set<String> {
        val roots = mutableSetOf<String>()
        names.forEach { name ->
            if (name.startsWith("META-INF")) return@forEach
            CLASS_ENTRY.find(name)?.let { match ->
                roots += match.groupValues[1].trimEnd('/').replace('/', '.')
            }
            LINK_DATA.find(name)?.let { match ->
                roots += match.groupValues[1]
            }
        }
        return roots
    }
}
