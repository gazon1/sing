package com.singularity.todo.pkl

import org.gradle.api.file.Directory
import org.gradle.api.file.RegularFile
import org.gradle.jvm.toolchain.JavaInstallationMetadata
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaLauncher
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class PklCodegenPluginIdentityTest {
    @Test
    fun `same vendor language and runtime yield the same identity`() {
        assertEquals(
            identity("Azul", 21, "21.0.3+9", "/jdk/a"),
            identity("Azul", 21, "21.0.3+9", "/jdk/b"),
        )
    }

    @Test
    fun `different vendor yields a different identity`() {
        assertNotEquals(
            identity("Azul", 21, "21.0.3+9", "/jdk/a"),
            identity("Eclipse Adoptium", 21, "21.0.3+9", "/jdk/a"),
        )
    }

    @Test
    fun `different language version yields a different identity`() {
        assertNotEquals(
            identity("Azul", 21, "21.0.3+9", "/jdk/a"),
            identity("Azul", 17, "21.0.3+9", "/jdk/a"),
        )
    }

    @Test
    fun `same language version but different runtime build yields a different identity`() {
        assertNotEquals(
            identity("Azul", 21, "21.0.3+9", "/jdk/a"),
            identity("Azul", 21, "21.0.4+7", "/jdk/a"),
        )
    }

    @Test
    fun `different installation path does not change the identity`() {
        assertEquals(
            identity("Azul", 21, "21.0.3+9", "/jdk/a"),
            identity("Azul", 21, "21.0.3+9", "/jdk/b"),
        )
    }

    @Test
    fun `identity carries vendor language version and runtime build`() {
        val value = identity("Azul", 21, "21.0.3+9", "/jdk/a")
        assertEquals("Azul:21:21.0.3+9", value)
        assertTrue(value.contains("Azul"))
        assertTrue(value.contains(":21:"))
        assertTrue(value.contains("21.0.3+9"))
    }

    private fun identity(
        vendor: String,
        language: Int,
        runtime: String,
        install: String,
    ): String = PklCodegenPlugin.identity(launcher(vendor, language, runtime, install))

    private fun launcher(
        vendor: String,
        language: Int,
        runtime: String,
        install: String,
    ): JavaLauncher =
        object : JavaLauncher {
            override fun getMetadata(): JavaInstallationMetadata =
                object : JavaInstallationMetadata {
                    override fun getLanguageVersion(): JavaLanguageVersion = JavaLanguageVersion.of(language)

                    override fun getJavaRuntimeVersion(): String = runtime

                    override fun getJvmVersion(): String = runtime

                    override fun getVendor(): String = vendor

                    override fun getInstallationPath(): Directory =
                        object : Directory {
                            override fun getAsFile(): File = File(install)

                            override fun getAsFileTree(): org.gradle.api.file.FileTree =
                                throw UnsupportedOperationException()

                            override fun dir(path: String): Directory = throw UnsupportedOperationException()

                            override fun dir(
                                path: org.gradle.api.provider.Provider<out CharSequence>,
                            ): org.gradle.api.provider.Provider<Directory> = throw UnsupportedOperationException()

                            override fun file(path: String): RegularFile = throw UnsupportedOperationException()

                            override fun file(
                                path: org.gradle.api.provider.Provider<out CharSequence>,
                            ): org.gradle.api.provider.Provider<RegularFile> = throw UnsupportedOperationException()

                            override fun files(vararg paths: Any?): org.gradle.api.file.FileCollection =
                                throw UnsupportedOperationException()
                        }

                    override fun isCurrentJvm(): Boolean = false
                }

            override fun getExecutablePath(): RegularFile =
                object : RegularFile {
                    override fun getAsFile(): File = File(install, "bin/java")
                }
        }
}
