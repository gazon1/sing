package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `user.home` is a fact about the process, and it is read in ONE place.
 *
 * ## The defect this exists to prevent
 *
 * The JVM secure store resolved the user's home inside its own constructor, so the
 * store it belonged to was chosen by a property rather than by the graph it was part
 * of. `user.home` is process-global and the suite runs classes concurrently in one
 * JVM, so a test that wanted a store of its own had to change that property — and
 * changed it for every other test in the same JVM at the same time. The CI failure
 * that started this was exactly that: `JvmSecureStorageKeyringTest` wrote a value,
 * another class redirected the home, the read that followed derived a different key,
 * and the store reported corruption where there was none.
 *
 * The fix was to make the directory an argument: the composition root reads the
 * property, every component below it is told where it writes, and two stores in one
 * JVM never share a directory. This gate keeps that shape from being undone.
 *
 * ## What is allowed
 *
 * - ONE resolver of the property, at the composition root
 *   (`resolveApplicationRoot`), and the host-environment adapter whose whole job is to
 *   report the host's home (`JvmHostEnvironment`);
 * - one recorded debt entry (the ACP client, whose agent working directory is still
 *   the user's home) — a debt entry is a promise to move it, not a licence to add more;
 * - NO test may change the property at all. A test that changes it changes the JVM
 *   for every other test running in it, and there is no way to undo that safely.
 *
 * ## The positive control
 *
 * This is a scan over the syntax tree. A scan that quietly stops matching reports
 * success having checked nothing, which is the failure mode this project has paid
 * for before. The controls below feed the scanner sources that DO read and DO write
 * the property and assert that it says so.
 */
@Tag("fast")
class UserHomeGlobalStateTest {
    /**
     * The production files allowed to name the property, and why each one is allowed.
     *
     * A path is relative to the repository root and uses forward slashes.
     */
    private val allowedProductionReaders =
        mapOf(
            "shared/src/jvmMain/kotlin/com/singularity/todo/core/di/ApplicationRoot.kt" to
                "the composition root's resolver — the ONE place that reads the property",
            "core-base/src/jvmMain/kotlin/com/singularity/todo/core/platform/JvmHostEnvironment.kt" to
                "the host-environment adapter — reporting the host's home is its whole job",
            "shared/src/jvmMain/kotlin/com/singularity/todo/feature/ai/acp/AcpClient.kt" to
                "DEBT: the agent's working directory is still the user's home; " +
                "the ACP launcher is an object singleton and needs its own root to be passed in",
        )

    @Test
    fun `no production file reads the global home outside the allowed adapters`() {
        val offenders =
            productionSources()
                .filter { it.mentionsTheProperty() }
                .filterNot { it.relativePath() in allowedProductionReaders }
                .filter { file -> UserHomeAccessScanner.accessesIn(file.readText(), file.name).isNotEmpty() }
                .map { it.relativePath() }
                .sorted()

        assertEquals(
            emptyList(),
            offenders,
            "these production files read the process-global user.home. The directory " +
                "a component writes in is an argument, chosen by the composition root: " +
                "`resolveApplicationRoot()` in shared/src/jvmMain/.../core/di/ApplicationRoot.kt " +
                "is the one place that reads the property. A component that resolves it " +
                "itself can only ever point at one directory per JVM, and a test that " +
                "changes the property changes the JVM for every other test in it. " +
                "Offenders: $offenders",
        )
    }

    @Test
    fun `no test changes the global home`() {
        val offenders =
            testSources()
                .filter { it.mentionsTheProperty() }
                .filter { file ->
                    UserHomeAccessScanner
                        .accessesIn(file.readText(), file.name)
                        .any { it == UserHomeAccessScanner.Access.WRITE }
                }.map { it.relativePath() }
                .sorted()

        assertEquals(
            emptyList(),
            offenders,
            "these tests write the process-global user.home. A test that changes it " +
                "changes the JVM for every other test running in it — the failure this " +
                "guard exists to prevent. Pass a directory to the component instead: " +
                "the graph takes an application root, and a store takes its directory. " +
                "Offenders: $offenders",
        )
    }

    @Test
    fun `the allowlist has no dead entries`() {
        val readers =
            productionSources()
                .filter { it.mentionsTheProperty() }
                .filter { UserHomeAccessScanner.accessesIn(it.readText(), it.name).isNotEmpty() }
                .map { it.relativePath() }
                .toSet()

        val dead = allowedProductionReaders.keys - readers

        assertEquals(
            emptySet(),
            dead,
            "these allowlist entries name a file that no longer reads the property. " +
                "A stale entry is a hole in the rule: the next file to read it would " +
                "be allowed without anybody deciding that it may. Dead entries: $dead",
        )
    }

    @Test
    fun `the guard detects a read`() {
        val source =
            "fun home(): String = System.getProperty(\"user.home\")\n"

        assertEquals(
            listOf(UserHomeAccessScanner.Access.READ),
            UserHomeAccessScanner.accessesIn(source),
        )
    }

    @Test
    fun `the guard detects a write`() {
        val source =
            "fun redirect(path: String) {\n" +
                "    System.setProperty(\"user.home\", path)\n" +
                "    System.clearProperty(\"user.home\")\n" +
                "}\n"

        assertEquals(
            listOf(UserHomeAccessScanner.Access.WRITE, UserHomeAccessScanner.Access.WRITE),
            UserHomeAccessScanner.accessesIn(source),
        )
    }

    @Test
    fun `a fully qualified call is detected`() {
        val source =
            "fun home(): String = java.lang.System.getProperty(\"user.home\")\n"

        assertEquals(
            listOf(UserHomeAccessScanner.Access.READ),
            UserHomeAccessScanner.accessesIn(source),
        )
    }

    @Test
    fun `a mention of the property is not an access`() {
        val source =
            "// the old code read System.getProperty(\"user.home\") here\n" +
                "val documentation = \"user.home\"\n" +
                "val other = System.getProperty(\"java.io.tmpdir\")\n" +
                "fun ok() = Unit\n"

        assertEquals(
            emptyList(),
            UserHomeAccessScanner.accessesIn(source),
        )
    }

    @Test
    fun `a file under a plain test source set is a test source`() {
        // The build-logic and the tool modules keep their tests in `src/test`.
        // A file under it is a test that lives outside the app modules, and
        // reading it as production holds the production rule against it.
        assertTrue(
            isTestSourcePath("build-logic/pkl/src/test/kotlin/com/singularity/todo/pkl/PklCodegenPluginTest.kt"),
        )
    }

    @Test
    fun `a file under a named test source set is a test source`() {
        assertTrue(
            isTestSourcePath("shared/src/jvmTest/kotlin/com/singularity/todo/arch/UserHomeGlobalStateTest.kt"),
        )
    }

    @Test
    fun `a production source set is not a test source`() {
        assertFalse(
            isTestSourcePath("shared/src/jvmMain/kotlin/com/singularity/todo/core/di/ApplicationRoot.kt"),
        )
    }

    /** The repository root, published by the build. */
    private fun repoRoot(): File =
        File(
            System.getProperty("repo.root")
                ?: error(
                    "repo.root system property is not set — see the jvmTest task config in shared/build.gradle.kts",
                ),
        )

    /** Every Kotlin source file in the repository — production and tests alike. */
    private fun kotlinSources(): List<File> =
        repoRoot()
            .walkTopDown()
            .onEnter { dir -> !dir.isExcluded() }
            .filter { it.isFile && it.extension == "kt" }
            .toList()

    /** The production sources among them. */
    private fun productionSources(): List<File> = kotlinSources().filterNot { it.isTestSource() }

    /** The test sources among them. */
    private fun testSources(): List<File> = kotlinSources().filter { it.isTestSource() }

    /** A file under a `src/<name>Test` source set is a test source. */
    private fun File.isTestSource(): Boolean = isTestSourcePath(path)

    /**
     * Whether the path names a source set that holds tests.
     *
     * The plain `test` source set counts, and not only the `<name>Test` ones:
     * the build-logic and the tool modules keep their tests in `src/test`, and
     * a file under it is a test that happens to live outside the app modules.
     * Reading such a file as production held the PRODUCTION rule against a
     * test that has every right to read the machine's home - and the CI
     * failure that came of it was exactly that: a build-logic test that
     * looked for a second JDK under `~/.gradle/jdks` was reported as a
     * production file reading the global home.
     */
    private fun isTestSourcePath(path: String): Boolean {
        val normalised = path.replace('\\', '/')
        val sourceSet = normalised.substringAfterLast("/src/", "").substringBefore('/')
        return sourceSet.endsWith("Test") || sourceSet.equals("test", ignoreCase = true)
    }

    /** The file's path relative to the repository root, with forward slashes. */
    private fun File.relativePath(): String =
        path.replace('\\', '/').removePrefix(repoRoot().path.replace('\\', '/') + "/")

    /**
     * Whether the file's text names the property at all.
     *
     * The pre-filter that keeps the scan affordable: parsing every Kotlin file in the
     * repository with the compiler's parser would cost minutes, and a file that does
     * not even mention the property cannot have a call about it. A file that mentions
     * it in a comment is still parsed — that is what the syntax tree is for.
     */
    private fun File.mentionsTheProperty(): Boolean = readText().contains(UserHomeAccessScanner.PROPERTY)

    /** The directories that hold no source of the repository. */
    private fun File.isExcluded(): Boolean =
        name in EXCLUDED_DIRECTORIES ||
            name.startsWith(".") ||
            path.replace('\\', '/').contains("/build/")

    private companion object {
        /** Directories that are not the repository's own sources. */
        private val EXCLUDED_DIRECTORIES = setOf("build", "node_modules")
    }
}
