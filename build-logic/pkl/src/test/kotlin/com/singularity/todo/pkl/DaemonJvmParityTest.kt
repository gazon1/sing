package com.singularity.todo.pkl

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.File
import java.util.Properties

class DaemonJvmParityTest {
    @Test
    fun `root and nested daemon criteria agree`() {
        val root = readProperties("gradle/gradle-daemon-jvm.properties")
        val nested = readProperties("build-logic/pkl/gradle/gradle-daemon-jvm.properties")
        assertEquals(root["toolchainVendor"], nested["toolchainVendor"])
        assertEquals(root["toolchainVersion"], nested["toolchainVersion"])
        val rootUrls = root.toMap().filterKeys { it.toString().startsWith("toolchainUrl.") }
        val nestedUrls = nested.toMap().filterKeys { it.toString().startsWith("toolchainUrl.") }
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
