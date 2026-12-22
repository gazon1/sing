package com.singularity.todo.pkl

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.util.Properties

class DaemonJvmParityTest {
    @Test
    fun `root and nested daemon criteria agree`() {
        val root = readProperties("gradle/gradle-daemon-jvm.properties")
        val nested = readProperties("build-logic/pkl/gradle/gradle-daemon-jvm.properties")

        val vendor = "toolchainVendor"
        val version = "toolchainVersion"
        assertTrue(root.containsKey(vendor), "root policy lacks $vendor")
        assertTrue(nested.containsKey(vendor), "nested policy lacks $vendor")
        assertTrue(root.containsKey(version), "root policy lacks $version")
        assertTrue(nested.containsKey(version), "nested policy lacks $version")
        assertFalse(root.getProperty(vendor).isNullOrBlank(), "root $vendor is empty")
        assertFalse(nested.getProperty(vendor).isNullOrBlank(), "nested $vendor is empty")
        assertFalse(root.getProperty(version).isNullOrBlank(), "root $version is empty")
        assertFalse(nested.getProperty(version).isNullOrBlank(), "nested $version is empty")

        val rootUrls = root.toMap().filterKeys { it.toString().startsWith("toolchainUrl.") }
        val nestedUrls = nested.toMap().filterKeys { it.toString().startsWith("toolchainUrl.") }
        assertFalse(rootUrls.isEmpty(), "root policy has no toolchainUrl.* entries")
        assertFalse(nestedUrls.isEmpty(), "nested policy has no toolchainUrl.* entries")

        assertEquals(root[vendor], nested[vendor])
        assertEquals(root[version], nested[version])
        assertEquals(rootUrls, nestedUrls)
    }

    private fun readProperties(relative: String): Properties {
        var dir = File(System.getProperty("user.dir"))
        while (dir.parentFile != null && !dir.resolve(relative).exists()) {
            dir = dir.parentFile
        }
        val resolved = dir.resolve(relative)
        return Properties().apply { resolved.inputStream().use { load(it) } }
    }
}
