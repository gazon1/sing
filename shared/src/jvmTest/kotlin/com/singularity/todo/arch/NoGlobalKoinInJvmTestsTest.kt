@file:OptIn(kotlin.io.path.ExperimentalPathApi::class)

package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * No test may touch the process-global Koin context.
 *
 * The suite reuses JVMs across classes (`forkEvery = 0`) and runs classes
 * concurrently, so a global `startKoin()` in one class is visible to every class
 * sharing that JVM. That was papered over by a global teardown extension that called
 * `stopKoin()` after every class — a cleanup callback whose result depended on which
 * class finished last.
 *
 * The extension is gone. What replaces it is this guard: a test that reaches for the
 * global context is rejected, rather than cleaned up after. Every test builds its own
 * `koinApplication { … }` graph, which is local to that test.
 *
 * Both test roots are scanned — `commonTest` and `jvmTest` — because a global call
 * written in `commonTest` runs in the JVM suite just as much as one written in
 * `jvmTest`.
 *
 * The scan reads the Kotlin SYNTAX TREE ([KoinGlobalCallScanner]), not the text: a
 * comment, a string or a URL that names a global API is not a call to it, and a call
 * behind a fully qualified name or an alias import is caught even though no plain
 * name appears in the text.
 */
@Tag("fast")
class NoGlobalKoinInJvmTestsTest {
    @Test
    fun `no test source touches the global Koin context`() {
        val offenders = testSourceRoots().flatMap { root -> globalKoinOffenders(root) }

        assertTrue(
            offenders.isEmpty(),
            "These test files touch the global Koin context, which is process-wide " +
                "state in a suite that runs classes concurrently in one JVM: $offenders",
        )
    }

    /**
     * The positive control: a guard that never fires is not a guard.
     */
    @Test
    fun `the guard detects a global Koin call`() {
        val root = createTempDirectory("global-koin-guard")
        try {
            root
                .resolve("Offender.kt")
                .writeText(
                    "import org.koin.core.context.startKoin\n\n" +
                        "fun boot() = startKoin { }\n",
                )
            root
                .resolve("Clean.kt")
                .writeText(
                    "import org.koin.dsl.koinApplication\n\n" +
                        "fun graph() = koinApplication { }\n",
                )

            val offenders = globalKoinOffenders(root)

            assertEquals(1, offenders.size, "expected exactly the offender, got $offenders")
            assertTrue(offenders.single().startsWith("Offender.kt"), offenders.toString())
        } finally {
            root.deleteRecursively()
        }
    }

    /** A KDoc that mentions a call is not a call. */
    @Test
    fun `a mention of a global call in a comment is not an offence`() {
        val root = createTempDirectory("global-koin-guard-comment")
        try {
            root
                .resolve("Mention.kt")
                .writeText(
                    "// a global startKoin() here would be wrong\n" +
                        "/* and so would a global stopKoin() */\n" +
                        "fun ok() = Unit\n",
                )

            assertEquals(emptyList(), globalKoinOffenders(root))
        } finally {
            root.deleteRecursively()
        }
    }

    /** A name inside a string is text, not a reference. */
    @Test
    fun `a name inside a string is not an offence`() {
        val source =
            "val url = \"https://example.com/startKoin\"\n" +
                "val documentation = \"Do not call startKoin() in tests\"\n" +
                "fun ok() = Unit\n"

        assertEquals(emptyList(), KoinGlobalCallScanner.offencesIn(source))
    }

    /** A line comment does not hide the call that follows it. */
    @Test
    fun `a line comment does not hide the call on the next line`() {
        val source =
            "val url = \"https://example.com\"\n" +
                "import org.koin.core.context.startKoin\n" +
                "fun boot() = startKoin { }\n"

        assertEquals(1, KoinGlobalCallScanner.offencesIn(source).size)
    }

    /** Kotlin nests block comments; a mention inside one is still just a mention. */
    @Test
    fun `a nested block comment is not an offence`() {
        val source =
            "/* outer /* inner startKoin() */ still a comment */\n" +
                "fun ok() = Unit\n"

        assertEquals(emptyList(), KoinGlobalCallScanner.offencesIn(source))
    }

    /** A fully qualified call needs no import to reach the global context. */
    @Test
    fun `a fully qualified global call is an offence`() {
        val source =
            "fun boot() = org.koin.core.context.startKoin { }\n" +
                "fun other() = org.koin.core.context.GlobalContext.get()\n" +
                "fun tools() = org.koin.mp.KoinPlatformTools.get()\n"

        val offences = KoinGlobalCallScanner.offencesIn(source)
        assertEquals(3, offences.size, "offences = $offences")
    }

    /** An alias import reaches the same global context under a different name. */
    @Test
    fun `an alias import of a global call is an offence`() {
        val source =
            "import org.koin.core.context.startKoin as boot\n\n" +
                "fun start() = boot { }\n"

        assertEquals(1, KoinGlobalCallScanner.offencesIn(source).size)
    }

    /** The global context is reachable through more than one API. */
    @Test
    fun `the global context APIs are all offences`() {
        val source =
            "import org.koin.core.context.GlobalContext\n" +
                "import org.koin.core.context.stopKoin\n" +
                "import org.koin.core.context.loadKoinModules\n" +
                "import org.koin.mp.KoinPlatformTools\n" +
                "fun ok() = Unit\n"

        assertEquals(4, KoinGlobalCallScanner.offencesIn(source).size)
    }

    /** A local Koin graph is the supported way to build a context in a test. */
    @Test
    fun `a local koinApplication graph is not an offence`() {
        val source =
            "import org.koin.dsl.koinApplication\n" +
                "fun graph() = koinApplication { modules(emptyList()) }\n"

        assertEquals(emptyList(), KoinGlobalCallScanner.offencesIn(source))
    }
}

/**
 * The test roots of this module, derived from the `commonMain.root` system property
 * the build publishes.
 */
private fun testSourceRoots(): List<Path> {
    val commonMain =
        System.getProperty("commonMain.root")
            ?: error("commonMain.root system property is not set — see shared/build.gradle.kts")
    val moduleDir =
        Path
            .of(commonMain)
            .toAbsolutePath()
            .normalize()
            .parent
            ?.parent
            ?.parent
            ?: error("Could not derive the module directory from commonMain.root=$commonMain")

    return listOf("src/commonTest/kotlin", "src/jvmTest/kotlin")
        .map { moduleDir.resolve(it) }
        .filter { it.exists() }
}

/** The files under [root] that reach for the process-global Koin context. */
private fun globalKoinOffenders(root: Path): List<String> {
    if (!root.exists()) return emptyList()
    val files =
        Files.walk(root).use { stream ->
            stream
                .filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }
                .toList()
        }
    return files.flatMap { file ->
        KoinGlobalCallScanner
            .offencesIn(file.toFile())
            .map { offence -> "${file.fileName}: $offence" }
    }
}
