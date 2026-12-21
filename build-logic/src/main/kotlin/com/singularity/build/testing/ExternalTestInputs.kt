package com.singularity.build.testing

import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileTree
import org.gradle.api.file.FileCollection
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.extra
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.withType
import java.io.File

// Bind the JVM path and its content fingerprint in one declaration. A raw
// checkout-external system property is rejected by verifyTestExternalInputs.
private fun Test.bindExternalTestPath(
    property: String,
    value: String,
    content: FileCollection,
) {
    systemProperty(property, value)
    inputs.files(content).withPropertyName("externalTestPath.$property").withPathSensitivity(PathSensitivity.RELATIVE)
    extra["externalTestPath.$property"] = value
}

fun Test.externalTestPath(
    property: String,
    locations: List<File>,
) = bindExternalTestPath(
    property,
    locations.joinToString(File.pathSeparator) { it.absolutePath },
    project.files(locations),
)

fun Test.externalTestPath(
    property: String,
    location: File,
) = externalTestPath(property, listOf(location))

// Classpath order determines which duplicate class or resource the JVM loads.
fun Test.externalTestClasspath(
    property: String,
    collection: FileCollection,
) = bindExternalTestPath(property, collection.asPath, collection)

// For a filtered scan, expose the tree's own base directory to the JVM and
// fingerprint the very same tree. The caller cannot supply an unrelated root.
fun Test.externalTestTree(
    property: String,
    tree: ConfigurableFileTree,
) = bindExternalTestPath(property, tree.dir.absolutePath, tree)

// The external test readers are declared together with the paths passed to their JVMs.
internal fun configureExternalTestInputs(project: Project) {
    with(project) {
        when (path) {
            ":shared" -> {
                val checkout = rootProject.projectDir
                tasks.withType<Test>().matching { it.name in setOf("jvmTest", "archTest") }.configureEach {
                    externalTestPath("mvi.root", checkout.resolve("mvi/src/commonMain/kotlin"))
                    externalTestPath("coreDomain.root", checkout.resolve("core-domain/src/commonMain/kotlin"))
                    externalTestPath("coreDatabase.root", checkout.resolve("core-database/src/commonMain/kotlin"))
                    externalTestPath("searchQueryGrammar.spec", checkout.resolve("docs/specs/search-query-grammar.md"))
                    externalTestPath("backupDoc", checkout.resolve("docs/architecture/backup.md"))
                    externalTestPath(
                        "backupBucketPolicy.migration",
                        checkout.resolve("infra/supabase/migrations/2026-10-24-backup_storage_bucket.sql"),
                    )
                    // JvmReminderSchedulerLauncherPathTest is in the regular JVM suite.
                    externalTestPath("desktopApp.buildScript", checkout.resolve("desktopApp/build.gradle.kts"))
                    if (name == "archTest") {
                        externalTestPath("adrCoreCommonMain.root", checkout.resolve("adr-core/src/commonMain/kotlin"))
                        externalTestPath("desktopAppJvmTest.root", checkout.resolve("desktopApp/src/jvmTest/kotlin"))
                        externalTestPath("maestro.root", checkout.resolve("Maestro"))
                        externalTestPath("skills.root", checkout.resolve(".agents/skills"))
                        externalTestPath(
                            "platformProductionRoots",
                            listOf(
                                "shared/src/androidMain/kotlin",
                                "shared/src/jvmMain/kotlin",
                                "shared/src/jvmAndroidMain/kotlin",
                                "desktopApp/src/main/kotlin",
                            ).map(checkout::resolve),
                        )
                        // KoogRemovalGateTest reads Kotlin and Gradle source throughout the
                        // repository. Match its scan, excluding generated and hidden trees.
                        externalTestTree(
                            "repo.root",
                            rootProject.fileTree(checkout) {
                                include("**/*.kt", "**/*.gradle.kts", "**/*.gradle", "**/libs.versions.toml")
                                exclude(
                                    "**/build/**",
                                    "**/build-cache/**",
                                    "**/node_modules/**",
                                    "**/out/**",
                                    "**/target/**",
                                    "**/.*/**",
                                )
                            },
                        )
                    }
                }
            }

            ":mvi-consumer" -> {
                val sources = rootProject.file("mvi/src")
                tasks.withType<Test>().configureEach {
                    externalTestPath("mvi.consumer.mviSourceRoot", sources)
                }
            }

            ":import-cli" -> {
                tasks.withType<Test>().configureEach {
                    val runtime =
                        project.extensions
                            .getByType<JavaPluginExtension>()
                            .sourceSets
                            .getByName("test")
                            .runtimeClasspath
                    // The converter tests launch a separate JVM with the same classpath.
                    externalTestClasspath("synthetic.test.classpath", runtime)
                }
            }

            ":integration-tests" -> {
                tasks.withType<Test>().configureEach {
                    externalTestPath(
                        "supabase.migrations.dir",
                        rootProject.file("infra/supabase/migrations"),
                    )
                }
            }

            else -> {
                Unit
            }
        }
    }
}
