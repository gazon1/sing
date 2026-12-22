package com.singularity.todo.pkl

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File
import java.util.Properties

class DaemonJvmParityTest {
    @Test
    fun `root and nested daemon criteria agree`() {
        val root = loadPolicy("root", ROOT_POLICY)
        val nested = loadPolicy("nested", NESTED_POLICY)

        val vendor = "toolchainVendor"
        val version = "toolchainVersion"
        assertPresentAndNonBlank(root, "root", vendor)
        assertPresentAndNonBlank(nested, "nested", vendor)
        assertPresentAndNonBlank(root, "root", version)
        assertPresentAndNonBlank(nested, "nested", version)

        val rootUrls = urlEntries(root)
        val nestedUrls = urlEntries(nested)
        assertFalse(rootUrls.isEmpty(), "root policy has no toolchainUrl.* entries")
        assertFalse(nestedUrls.isEmpty(), "nested policy has no toolchainUrl.* entries")

        assertEquals(root.getProperty(vendor), nested.getProperty(vendor))
        assertEquals(root.getProperty(version), nested.getProperty(version))
        assertEquals(rootUrls, nestedUrls)
    }

    @Test
    fun `missing policy file reports which file is absent`() {
        val missing = File(repositoryRoot(), "gradle/does-not-exist.properties")
        val failure = assertThrows<AssertionError> { readPolicyFile("root", missing) }

        assertTrue(
            failure.message!!.contains("root"),
            "the failure does not name the policy: ${failure.message}",
        )
        assertTrue(
            failure.message!!.contains(missing.path),
            "the failure does not name the missing file: ${failure.message}",
        )
    }

    @Test
    fun `unreadable policy file reports which file cannot be read`() {
        val unreadable = File.createTempFile("daemon-jvm", ".properties")
        try {
            unreadable.setReadable(false)
            if (unreadable.canRead()) {
                // Some environments ignore chmod; skip rather than claim behavior.
                return
            }
            val failure = assertThrows<AssertionError> { readPolicyFile("nested", unreadable) }
            assertTrue(
                failure.message!!.contains("nested"),
                "the failure does not name the policy: ${failure.message}",
            )
            assertTrue(
                failure.message!!.contains(unreadable.path),
                "the failure does not name the unreadable file: ${failure.message}",
            )
        } finally {
            unreadable.setReadable(true)
            unreadable.delete()
        }
    }

    private fun loadPolicy(
        name: String,
        relative: String,
    ): Properties {
        val file = repositoryRoot().resolve(relative)
        return readPolicyFile(name, file)
    }

    internal fun readPolicyFile(
        name: String,
        file: File,
    ): Properties {
        if (!file.isFile) {
            throw AssertionError("$name daemon JVM policy file is missing or not a file: ${file.path}")
        }
        return try {
            Properties().apply { file.inputStream().use { load(it) } }
        } catch (e: Exception) {
            throw AssertionError(
                "$name daemon JVM policy file cannot be read: ${file.path} (${e.message})",
            )
        }
    }

    private fun assertPresentAndNonBlank(
        properties: Properties,
        name: String,
        key: String,
    ) {
        assertTrue(properties.containsKey(key), "$name policy lacks $key")
        assertFalse(properties.getProperty(key).isNullOrBlank(), "$name policy has empty $key")
    }

    private fun urlEntries(properties: Properties): Map<String, String> =
        properties
            .stringPropertyNames()
            .filter { it.startsWith("toolchainUrl.") }
            .sorted()
            .associateWith { properties.getProperty(it) }

    companion object {
        private const val ROOT_POLICY = "gradle/gradle-daemon-jvm.properties"
        private const val NESTED_POLICY = "build-logic/pkl/gradle/gradle-daemon-jvm.properties"

        /**
         * The repository root.
         *
         * The test runs both from the root build and standalone via
         * `-p build-logic/pkl`; the working directory is not assumed. The
         * stable marker is `build-logic/pkl/settings.gradle.kts` — it exists in
         * this repository and names the included build the test belongs to.
         */
        internal fun repositoryRoot(): File {
            var dir = File(System.getProperty("user.dir")).absoluteFile
            while (true) {
                if (dir.resolve("build-logic/pkl/settings.gradle.kts").isFile) return dir
                dir = dir.parentFile ?: break
            }
            throw AssertionError(
                "cannot locate repository root from ${System.getProperty("user.dir")}: " +
                    "no ancestor contains build-logic/pkl/settings.gradle.kts",
            )
        }
    }
}
