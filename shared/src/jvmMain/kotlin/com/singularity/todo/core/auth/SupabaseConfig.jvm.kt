package com.singularity.todo.core.auth

import com.singularity.todo.core.config.BuildProfile

/**
 * JVM/Desktop: the build-time configuration the Pkl configuration declares,
 * and the runtime override that comes before it.
 *
 * The override is the one thing the platform still owns: a developer points
 * the desktop application at a project with `-Dsingularity.supabase.url=… -Dsingularity.supabase.anonKey=…`
 * and does not rebuild it. A build-time value cannot do that — it is decided
 * when the application is built, and the desktop application is built long
 * before the project it talks to is chosen.
 *
 * The override is a fallback and not a replacement: the generated contract
 * is what the build declared, and it is what the packaged desktop
 * application reads. The packaged application sets no system properties, so
 * it cannot produce a build-time configuration of its own.
 */
actual fun buildTimeSupabaseConfig(profile: BuildProfile): BuildTimeSupabaseConfig? =
    runtimeSupabaseConfig() ?: generatedSupabaseConfig(profile)

/**
 * The configuration the system properties name, or null when they name none.
 *
 * The pair is accepted only when both halves are there: a URL without a key
 * is not a configuration, and it is not a half-configuration either.
 */
private fun runtimeSupabaseConfig(): BuildTimeSupabaseConfig? {
    val url = System.getProperty("singularity.supabase.url")
    val key = System.getProperty("singularity.supabase.anonKey")
    if (url.isNullOrBlank() || key.isNullOrBlank()) return null
    return BuildTimeSupabaseConfig(url = url, anonKey = key)
}
