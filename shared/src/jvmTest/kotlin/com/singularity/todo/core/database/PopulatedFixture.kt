package com.singularity.todo.core.database

import java.io.File

/**
 * The rows a user of the oldest supported schema would have had — one file, two tiers.
 *
 * ## Why the file is not a list of strings
 *
 * The JVM tier and the Android tier both carry a populated database through the
 * whole chain, and both used to write their own copy of the rows. Two copies of
 * a fixture are two answers to "what did the database hold", and only one of
 * them gets updated when the answer changes — the tier whose copy was not
 * updated then proves something about a database nobody ever had.
 *
 * So the rows live in one file, `core-database/fixtures/oldest-v5.sql`, and both
 * tiers read it: the JVM tier from the repository, the Android tier from the
 * test APK's assets. The file is the fixture; this function only finds it and
 * splits it into statements.
 *
 * ## The format
 *
 * One statement per line, each ending with a semicolon; lines that start with
 * `--` are comments. The statements are plain INSERTs, so the columns they
 * name are exactly the columns the v5 export declares — the schema and the rows
 * cannot drift apart, because the rows are written against it.
 */
internal object PopulatedFixture {
    /** The name of the oldest fixture, which is also the name of the asset on the device. */
    const val FILE_NAME = "oldest-v5.sql"

    /**
     * The name of the relationship fixture, which is also the name of the asset on the device.
     *
     * The rows of the version that has the dependencies, the profiles and the note that points
     * at a task — the links the step that rebuilds the `tasks` table can lose.
     */
    const val RELATIONSHIP_FILE_NAME = "relationships-v45.sql"

    /**
     * The name of the fixture of the last published release, which is also the name of the
     * asset on the device.
     *
     * The rows of the schema the shipped release wrote (v54) — the version an existing
     * installation is sitting on when a newer build is installed over it.
     */
    const val RELEASED_FILE_NAME = "released-v54.sql"

    /** The file the rows live in, next to the exported schemas they belong to. */
    fun file(name: String = FILE_NAME): File {
        val root =
            System.getProperty("commonMain.root")
                ?: error("the commonMain.root system property is not set — see shared/build.gradle.kts")
        val module = File(root).parentFile.parentFile.parentFile
        return File(module, "../core-database/fixtures/$name")
    }

    /** The statements of the fixture, in the order they are planted. */
    fun statements(name: String = FILE_NAME): List<String> {
        val source = file(name)
        check(source.isFile) { "the populated fixture is missing at $source" }
        return source
            .readLines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("--") }
            .map { it.removeSuffix(";") }
    }
}
