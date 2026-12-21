// The NATIVE fixture of the typed detekt wiring.
//
// A multiplatform module with a NATIVE target, because that is the case the
// gate has to refuse: the detekt plugin analyses the JVM and the Android JVM
// targets with a classpath, and a native target has NO task — so its source
// sets would sit outside the gate without anybody saying so. The build with
// this module in it is a build that is supposed to FAIL, and to fail by NAME.
//
// The module is behind the `native` mode of the flag (see settings.gradle.kts).

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.detekt)
}

kotlin {
    jvm()
    linuxX64()
}

detekt {
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    buildUponDefaultConfig = true
}
