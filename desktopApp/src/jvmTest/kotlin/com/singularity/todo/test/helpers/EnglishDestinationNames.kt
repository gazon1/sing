package com.singularity.todo.test.helpers

import com.singularity.todo.feature.nav.AppDestination
import com.singularity.todo.feature.nav.titleRes
import java.io.File

/**
 * The English name of a destination, the way the drawer draws it.
 *
 * The destination names live in the shared resource bundle, and the desktop
 * suite drives the shell in English — so the label a flow taps is the one the
 * English bundle holds. The bundle is read from the repository rather than from
 * a composition, so a flow can learn a destination's name without rendering
 * anything, and the name it taps cannot drift from the name the app draws.
 */
fun englishDestinationName(destination: AppDestination): String {
    val key = destination.titleRes().key
    val bundle = File(repositoryRoot(), "shared/src/commonMain/composeResources/values/strings.xml")
    check(bundle.isFile) { "expected the resource bundle at ${bundle.path}" }
    val value =
        Regex("""<string\s+name="$key"\s*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
            .find(bundle.readText())
            ?.groupValues
            ?.get(1)
            .orEmpty()
    return value.trim().ifEmpty { error("the English bundle has no name for $destination (key `$key`)") }
}

/** The repository root — the directory that holds `settings.gradle.kts`. */
private fun repositoryRoot(): File =
    generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
        .firstOrNull { File(it, "settings.gradle.kts").isFile }
        ?: error("could not find the repository root from ${System.getProperty("user.dir")}")
