plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.detekt)
}

/*
 * `:shared-test-fixtures` — the doubles that more than one test module needs (#2686).
 *
 * The shared sync server is the one that is here: it implements the production
 * `SyncApiClient` port and holds mutable state, and it used to live in
 * `shared/src/commonMain` — so it was compiled into the Android, the Desktop and
 * the MCP artefacts. A release binary that carries a fake sync server is a release
 * binary in which production code can reach the fake, and the fake's own event log
 * is a piece of state no user asked for.
 *
 * Why a module and not a source set of `:shared`:
 *
 *  - The **Kotlin Multiplatform plugin does not publish a consumable test-fixtures
 *    variant** here. `:shared` is an Android Multiplatform library, so the JVM
 *    `java-test-fixtures` route is not available, and the KMP source set named
 *    `testFixtures` is folded into the *test* compilation of the target instead of
 *    becoming a variant of its own. Measured: with a `testFixtures` source set in
 *    `:shared`, `desktopApp`'s test compile classpath did not contain
 *    `SharedSyncServer` — the cross-project consumer resolves the production
 *    variant and nothing else. (This is the finding #3554 asked for: "do not infer
 *    support from JVM Gradle `java-test-fixtures`.")
 *  - A module is the configuration Gradle itself documents for fixtures that more
 *    than one project needs. The dependency is one-way in the *task* graph: the
 *    fixture module compiles against `:shared`'s production jar, and `:shared`'s own
 *    tests compile against the fixture module's jar. No task depends on itself.
 *
 * The package name is deliberately unchanged (`com.singularity.todo.test.fakes`): the
 * fixture is a fake of the application's own types, and the imports of the tests
 * that use it stay the imports they were.
 */

kotlin {
    jvmToolchain(21)
}

dependencies {
    // The production sync contract the fake speaks: the wire types, the
    // `SyncApiClient` port, the `SyncContract` the server enforces. A double that
    // speaks a copy of the contract is a double nothing can check.
    implementation(project(":shared"))
    // The outbox row the fake reads when it answers a push — a Room entity, and
    // `:shared` declares `:core-database` as `implementation`, so it is not on a
    // consumer's compile classpath.
    implementation(project(":core-database"))
    // `:shared` declares both of these as `implementation`, so they are not on a
    // consumer's compile classpath; the fixture compiles against them directly.
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    // The application's own detekt rules — the fixture is part of the application.
    detektPlugins(project(":detekt-rules"))
}

// detekt — the same rules as every other module. The custom rule sets are the
// application's policies, and a fixture that reads the system clock or reaches for a
// global is a defect in the fixture.
detekt {
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    buildUponDefaultConfig = true
    ignoreFailures = false
    source.setFrom("src/main/kotlin")
}
