package com.singularity.todo.importer

import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * Holds the file lock of a publication for as long as its standard input is
 * open.
 *
 * The lock of a publication is a lock of the operating system, and a lock that
 * one JVM holds cannot be taken by it again: the second attempt fails with an
 * `OverlappingFileLockException` instead of waiting. The contention a
 * publication has to wait for therefore comes from another process, and this
 * is that process — it takes the lock of the given file, says so on the
 * standard output, and holds it until the standard input is closed.
 */
fun main(args: Array<String>) {
    val lockPath = Path.of(args.getOrElse(0) { error("the lock file is required") })
    val channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
    try {
        val lock = channel.lock()
        println("locked")
        System.`in`.readBytes()
        lock.release()
    } finally {
        channel.close()
    }
}
