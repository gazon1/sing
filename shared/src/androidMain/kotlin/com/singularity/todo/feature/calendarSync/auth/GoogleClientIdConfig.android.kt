package com.singularity.todo.feature.calendarSync.auth

/**
 * Android: the client id the build-time configuration declares.
 *
 * The build evaluates the Pkl modules of `config/app-config` and generates the Kotlin of
 * them, and the generated value is the one both platforms read. There is no `BuildConfig`
 * field to read and no reflection to do: the value the build supplied is the value the
 * application gets.
 *
 * A build that supplies no client id has none: the absence is a property of the build,
 * and not a flag that could disagree with it.
 */
actual fun buildTimeGoogleClientId(): BuildTimeGoogleClientConfig? = generatedGoogleClientId()
