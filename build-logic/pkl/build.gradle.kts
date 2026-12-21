// The Pkl codegen plugin: the Pkl-to-Kotlin generation of the application
// configuration, as a Gradle plugin with first-class Kotlin Multiplatform
// source-set integration.
//
// The plugin is the EXTRACTION of what `:shared` carried inline: the tasks
// that evaluate the Pkl modules and generate the Kotlin of them, the
// declaration of their inputs and outputs, the sanitized environment the
// evaluation may read, and the registration of the generated Kotlin as a
// source set of the consuming module.
//
// The policy of the evaluation — what the evaluation may read, and what it
// must refuse — is NOT here: it lives in the script the consumer names, and
// the plugin passes that script the same arguments it has always been passed.
// A policy that lives in two places is a policy that drifts.
plugins {
    `java-gradle-plugin`
    alias(libs.plugins.kotlinJvm)
}

group = "com.singularity.todo.build"
version = "0.1.0"

dependencies {
    // The Kotlin Multiplatform DSL, at COMPILE time only. The plugin never
    // ships it: the build that applies the plugin already applies the Kotlin
    // plugin, and the plugin reads THAT one — see the catalogue entry.
    compileOnly(libs.kotlin.gradle.plugin)

    // The JSON of the evaluated configuration, read by the policy and by the
    // value channel. It is the serializer the repository already uses, and it
    // is on the classpath of the BUILD and of no artifact of the application.
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit.jupiter)
    testImplementation(gradleTestKit())
    testRuntimeOnly(libs.junit.platform.launcher)

    // The Pkl tools: the tests run the REAL evaluator and the REAL code
    // generator, against the same jar the application configuration is built
    // with. A test that proved the plugin against a stub of the tools would
    // prove that the stub works.
    testImplementation(libs.pkl.tools)
}

// The Kotlin plugin, on the classpath of the TEST builds.
//
// A TestKit test applies the plugin to a real Kotlin Multiplatform project,
// and that project has to resolve the Kotlin plugin from somewhere. Resolving
// it from a repository in every test would make the suite depend on the
// network; injecting it with the plugin under test makes the suite offline
// and keeps the test honest — the test builds against the same Kotlin the
// plugin was compiled against.
val testKotlinPlugin: Configuration =
    configurations.create("testKotlinPlugin") {
        isCanBeConsumed = false
        isCanBeResolved = true
    }

dependencies {
    testKotlinPlugin(libs.kotlin.gradle.plugin)
}

gradlePlugin {
    plugins {
        create("pklCodegen") {
            id = "singularity.pkl"
            implementationClass = "com.singularity.todo.pkl.PklCodegenPlugin"
            displayName = "Pkl codegen"
            description = "Generates Kotlin from Pkl modules and registers it in a Kotlin Multiplatform source set."
        }
    }
}

kotlin {
    // The same JDK every other module of the repository compiles with. The
    // daemon runs on it (`gradle/gradle-daemon-jvm.properties` pins it, and
    // the copy next to this file pins it for a standalone run of this build),
    // so the request is a statement and not a download.
    jvmToolchain(21)
}

tasks.pluginUnderTestMetadata {
    pluginClasspath.from(testKotlinPlugin)
}

tasks.test {
    useJUnitPlatform()
}
