package com.singularity.todo.feature.calendarSync.auth

import com.singularity.todo.core.config.BuildProfile

/**
 * JVM/Desktop: the client id the build-time configuration declares, and the runtime
 * override that comes before it.
 *
 * The override is the one thing the platform still owns: a developer points the desktop
 * application at a Google Cloud project with `-Dsingularity.google.clientId=…` and does
 * not rebuild it. A build-time value cannot do that — it is decided when the application
 * is built, and the desktop application is built long before the project it signs in with
 * is chosen.
 *
 * The override is a fallback and not a replacement: the generated contract is what the
 * build declared, and it is what the packaged desktop application reads. The packaged
 * application sets no system properties, so it cannot produce a client id of its own.
 */
actual fun buildTimeGoogleClientId(profile: BuildProfile): BuildTimeGoogleClientConfig? =
    runtimeGoogleClientId() ?: generatedGoogleClientId(profile)

/**
 * The client id the system property names, or null when it names none.
 */
private fun runtimeGoogleClientId(): BuildTimeGoogleClientConfig? {
    val clientId = System.getProperty("singularity.google.clientId")
    if (clientId.isNullOrBlank()) return null
    return BuildTimeGoogleClientConfig(clientId)
}
