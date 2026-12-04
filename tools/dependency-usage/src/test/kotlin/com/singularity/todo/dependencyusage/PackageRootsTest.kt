package com.singularity.todo.dependencyusage

import org.junit.jupiter.api.Tag
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What an artifact contributes is read from its contents, not from its name.
 *
 * The shape that made every KMP dependency look package-free is the link data:
 * a KMP library's compiled code reaches the classpath as a `.klib`, packaged
 * inside the metadata jar as `linkdata/package_<fqcn>/`. Reading the JVM
 * class layout alone would have made the gate green over an unexamined
 * majority — and every wrong answer (compose, koin, markdown, okio) is a KMP
 * library.
 */
@Tag("fast")
class PackageRootsTest {
    private val tmp: File = File.createTempFile("package-roots", "").let { file ->
        file.delete()
        file.mkdirs()
        file
    }

    @Test
    fun reads_the_jvm_class_layout() {
        val jar =
            jar(
                tmp.resolve("a.jar"),
                listOf("com/example/Foo.class", "com/example/Bar.class", "META-INF/MANIFEST.MF"),
            )
        assertEquals(setOf("com.example"), PackageRoots.of(jar))
    }

    @Test
    fun reads_the_kmp_link_data() {
        val jar =
            jar(
                tmp.resolve("k.jar"),
                listOf(
                    "META-INF/kotlin-project-structure-metadata.json",
                    "commonMain/default/linkdata/package_com.mikepenz.markdown.m3/0_m3.knm",
                ),
            )
        assertEquals(setOf("com.mikepenz.markdown.m3"), PackageRoots.of(jar))
    }

    @Test
    fun reads_the_classes_jar_of_an_aar() {
        val aar = aar(tmp.resolve("b.aar"), listOf("androidx/backup/Thing.class"))
        assertEquals(setOf("androidx.backup"), PackageRoots.of(aar))
    }

    @Test
    fun a_missing_file_is_empty_and_not_an_error() {
        assertEquals(emptySet(), PackageRoots.of(tmp.resolve("nope.jar")))
    }

    @Test
    fun a_file_that_is_not_an_archive_is_empty_and_not_a_crash() {
        val corrupt = tmp.resolve("corrupt.jar")
        corrupt.writeText("not a zip at all")
        assertEquals(emptySet(), PackageRoots.of(corrupt))
    }

    /** An archive holding exactly [entries]. */
    private fun jar(
        file: File,
        entries: List<String>,
    ): File {
        ZipOutputStream(file.outputStream()).use { archive ->
            entries.forEach { name ->
                archive.putNextEntry(ZipEntry(name))
                archive.write("x".toByteArray())
                archive.closeEntry()
            }
        }
        return file
    }

    /** An Android archive whose `classes.jar` holds [entries]. */
    private fun aar(
        file: File,
        entries: List<String>,
    ): File {
        val inner = jar(tmp.resolve("inner.jar"), entries)
        ZipOutputStream(file.outputStream()).use { archive ->
            archive.putNextEntry(ZipEntry("AndroidManifest.xml"))
            archive.write("x".toByteArray())
            archive.closeEntry()
            archive.putNextEntry(ZipEntry("classes.jar"))
            archive.write(inner.readBytes())
            archive.closeEntry()
        }
        return file
    }
}
