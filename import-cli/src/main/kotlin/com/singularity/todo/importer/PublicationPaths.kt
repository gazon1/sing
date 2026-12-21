package com.singularity.todo.importer

import com.singularity.todo.core.files.FileSystem
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.UUID

/**
 * The paths a publication writes to before it publishes.
 *
 * They live apart from the publisher because they are a separate thing: the
 * names a publication uses while it is staging, and the cleanup that removes
 * them afterwards. Every one of them carries a UUID, so a run never touches a
 * file another run is using.
 */
internal object PublicationPaths {
    /**
     * The suffix of the file that is written before it is moved into place.
     *
     * Not the suffix of the archive itself: a scan of the directory must not
     * find a half-written archive under the name of a finished one.
     */
    private const val TEMPORARY_SUFFIX = ".tmp"

    /** The suffix of the file a copy of a published file is kept at. */
    private const val BACKUP_SUFFIX = ".backup"

    /**
     * The path a file is written to before it is moved into place.
     *
     * The name is unique per invocation: two runs that publish to the same
     * destination must not stage into the same file.
     */
    fun temporarySiblingOf(destination: String): String = destination + "." + UUID.randomUUID() + TEMPORARY_SUFFIX

    /** The path the copy of a published file is kept at. */
    fun backupPathOf(destination: String): String = destination + "." + UUID.randomUUID() + BACKUP_SUFFIX

    /** The directory a published file lives in. */
    fun parentDirOf(destination: String): String = File(destination).absoluteFile.parent ?: "."

    /**
     * The physical path a publication path names.
     *
     * Two paths that name one file are one destination, however they are
     * written: `..` is resolved, a relative name is made absolute, a
     * symlinked parent directory is resolved through `toRealPath()`, and a file
     * that is itself a symlink is resolved to the file it points at. Two paths
     * that come back the same are two names of one file — and a publication
     * that writes both of them writes one file twice, the second time with
     * the other half of the pair in it.
     *
     * A path that is not there yet is resolved through the parts of it that
     * are: the nearest ancestor that exists is resolved through `toRealPath()`
     * — symlinks and all — and the parts that are missing are put back on top
     * of it, in the order they were written in. Resolving only the immediate
     * parent would not do: a parent that is not there yet hides the symlink
     * above it, and two paths that differ only in that symlink would be two
     * paths for one file that is not there yet either.
     */
    fun physicalPathOf(path: String): String {
        val file = File(path).absoluteFile.normalize()
        val existing = runCatching { file.toPath().toRealPath().toString() }.getOrNull()
        if (existing != null) return existing
        val missing = mutableListOf<String>()
        var ancestor: File? = file.parentFile
        while (ancestor != null && !existsAsEntry(ancestor)) {
            missing.add(ancestor.name)
            ancestor = ancestor.parentFile
        }
        val root = ancestor ?: return file.path
        val resolvedRoot =
            runCatching { root.toPath().toRealPath().toString() }.getOrNull() ?: root.absolutePath
        return missing.asReversed().plus(file.name).fold(resolvedRoot) { soFar, name ->
            File(soFar, name).path
        }
    }

    /**
     * Whether the directory holds an entry by this name.
     *
     * A symlink is an entry of its own: a link that points nowhere is still
     * there, and a path that goes through it is a path through that link.
     */
    private fun existsAsEntry(file: File): Boolean = Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    /**
     * Whether two paths name one file.
     *
     * Two files that are there are compared the way the filesystem compares
     * them: `Files.isSameFile` asks the provider, and the provider is the one
     * that knows whether the names it holds differ only in case. A name that
     * differs from another only in case is one file on a filesystem that does
     * not tell the case apart and two files on a filesystem that does, and the
     * code does not have to guess which of the two it is on.
     *
     * Two files that are not there yet cannot be asked about, so they are
     * compared as the paths they are: normalized, absolute, with the parent
     * directory resolved through the symlinks on the way to it. Two names of
     * one file that is not there yet are one file only when they are one path;
     * the question of a filesystem that does not tell the case of the names
     * apart cannot be answered without a file to ask about.
     */
    fun isSameFile(
        first: String,
        second: String,
    ): Boolean {
        val firstPath = runCatching { Path.of(first).toAbsolutePath().normalize() }.getOrNull()
        val secondPath = runCatching { Path.of(second).toAbsolutePath().normalize() }.getOrNull()
        if (firstPath != null && secondPath != null && bothExist(firstPath, secondPath)) {
            return runCatching { Files.isSameFile(firstPath, secondPath) }.getOrDefault(firstPath == secondPath)
        }
        return physicalPathOf(first) == physicalPathOf(second)
    }

    /** Whether the filesystem holds both of the files. */
    private fun bothExist(
        first: Path,
        second: Path,
    ): Boolean = Files.exists(first) && Files.exists(second)

    /** A file inside a staged directory. */
    fun fileIn(
        directory: String,
        name: String,
    ): String = File(directory, name).path

    /**
     * Deletes the staged paths of this invocation.
     *
     * The port deletes a file or an empty directory; a staged dataset
     * directory holds the files this invocation wrote, so it goes as a tree.
     * The failure of one path does not stop the others: every path of this
     * invocation is cleaned, and the first failure is what the caller reads.
     *
     * A path that is still there after the cleanup is a failure, not a detail:
     * the staged bytes of this invocation are still on the disk, and a run
     * that leaves them behind without saying so is the run the next reader
     * trips over. The failure of the cleanup is added beside the failure that
     * caused it, so the original error stays the one the caller reads.
     */
    suspend fun deleteStaged(
        fs: FileSystem,
        vararg paths: String?,
        removeTree: (String) -> Boolean = { File(it).deleteRecursively() },
    ) {
        var failure: Throwable? = null
        paths.forEach { path ->
            if (path == null) return@forEach
            val outcome =
                captureFailure {
                    if (!fs.delete(path)) {
                        removeTree(path)
                        if (File(path).exists()) {
                            throw IOException("the staged path could not be removed: " + path)
                        }
                    }
                }
            val error = outcome.exceptionOrNull()
            if (error != null) {
                val first = failure
                if (first == null) {
                    failure = error
                } else {
                    first.addSuppressed(error)
                }
            }
        }
        failure?.let { throw it }
    }
}
