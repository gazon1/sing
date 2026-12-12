package com.singularity.todo.core.ui

import org.jetbrains.compose.resources.ResourceEnvironment
import org.jetbrains.compose.resources.getSystemResourceEnvironment
import java.util.Locale

/**
 * The resource environment of [language], as a test asks for it.
 *
 * The app reads its words in the composition's environment, and that environment
 * names a language. A test that wants to say "the app reads in Russian" has to
 * hold such an environment: the qualifiers of an environment cannot be read and it
 * cannot be built — Compose Multiplatform keeps its constructor internal — so the
 * only environment a test can have is the one the platform hands out.
 *
 * On the JVM that environment follows `Locale.getDefault()`, so it is captured
 * while the locale says the wanted language and the process is put back
 * afterwards. What the caller is left holding is an environment that names
 * Russian while the process speaks English — which is the whole point: the words
 * must follow the environment, not the process.
 *
 * The desktop module's copy of this helper sits in its own test helpers: two
 * modules, two test source sets, one constructor call each.
 */
fun resourceEnvironmentOf(language: String): ResourceEnvironment =
    withProcessLocale(language) { getSystemResourceEnvironment() }

/** Runs [block] with the process speaking [language], and puts the old one back. */
fun <T> withProcessLocale(
    language: String,
    block: () -> T,
): T {
    val previous = Locale.getDefault()
    try {
        Locale.setDefault(Locale.forLanguageTag(language))
        return block()
    } finally {
        Locale.setDefault(previous)
    }
}
