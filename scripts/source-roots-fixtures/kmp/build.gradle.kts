// The MULTIPLATFORM fixture of the source roots collector.
//
// A multiplatform module, because its COMPILATIONS are what the collector
// reads: the compilation Kotlin calls `main` is production code, the one it
// calls `test` is test code, and a compilation with any other NAME is a
// custom one - and the name says nothing about what it holds.
//
// The module is behind a flag (see settings.gradle.kts): the free
// configuration of the build does not carry it.

plugins {
    alias(libs.plugins.kotlinMultiplatform)
}

// The MODE of the fixture run, read from the flag that put the fixtures into
// the build. The mode `undeclared` adds a custom compilation that nobody
// classified, and the build with it is a build that is supposed to FAIL: a
// custom compilation whose role is not written down is a source set the
// selector cannot map, and the collector says so by name instead of guessing.
val fixtureMode: String = providers.gradleProperty("sourceRootsFixtures").getOrElse("")

kotlin {
    jvm {
        // The custom COMPILATIONS, and they are created the way the Compose
        // hot-reload plugin creates its own `dev` compilation - the same API,
        // so the fixture is the case the build really has and not a
        // paraphrase of it.
        //
        // `dev` is a custom PRODUCTION compilation, `integrationTest` a custom
        // TEST one, and the role of each is written down in
        // config/source-roots-compilations.tsv: the name of a compilation
        // cannot tell the two apart.
        val main = compilations.getByName("main")
        val dev = compilations.maybeCreate("dev")
        dev.associateWith(main)
        // The default source set of the compilation is the directory the
        // compilation compiles from - `src/jvmDev` - and it is created when
        // the compilation asks for it.
        dev.defaultSourceSet

        val test = compilations.getByName("test")
        val integrationTest = compilations.maybeCreate("integrationTest")
        integrationTest.associateWith(test)
        integrationTest.defaultSourceSet

        // A custom compilation NOBODY classified: its role is not in
        // config/source-roots-compilations.tsv, and the collector refuses the
        // build by name.
        if (fixtureMode == "undeclared") {
            val undeclared = compilations.maybeCreate("undeclared")
            undeclared.associateWith(main)
            undeclared.defaultSourceSet
        }
    }
}
