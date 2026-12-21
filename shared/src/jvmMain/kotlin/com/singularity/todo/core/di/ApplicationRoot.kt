package com.singularity.todo.core.di

import java.io.File

/**
 * The directory the application roots its files at: the user's home.
 *
 * This is the ONE place in the codebase that reads the `user.home` system property,
 * and it exists so that there is exactly one.
 *
 * ## Why the property is not read where it is used
 *
 * `user.home` is process-global. A component that resolved it inside itself — a
 * store that decided "my directory is the user's home" — could only ever point at
 * ONE directory for the whole JVM, whatever root the graph it belongs to was built
 * on. A test that wanted its own store had to change that property, and two such
 * tests in the same JVM raced for it: the loser's store read a file the winner had
 * just encrypted under a different key, and reported corruption that was not there.
 *
 * The property is a fact about the *process*, so it is read at the composition root
 * and handed down as an argument: production passes the user's home, a test passes a
 * temporary directory. Every component below that line knows where it writes, and
 * two of them never share a directory.
 *
 * The guard that keeps it that way is `UserHomeGlobalStateTest` in the architecture
 * tests: this file and the host-environment adapter are the only places allowed to
 * name `user.home`, and no test may change the property at all.
 */
fun resolveApplicationRoot(): File = File(System.getProperty("user.home"))
