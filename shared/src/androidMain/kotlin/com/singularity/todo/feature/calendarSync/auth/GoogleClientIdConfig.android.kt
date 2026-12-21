package com.singularity.todo.feature.calendarSync.auth

import com.singularity.todo.core.config.BuildProfile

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
 *
 * The profile names the client id (#3850): a debug build reads the development one and a
 * release build reads the production one. The release never reads the development one,
 * so a build that configured only the development client id ships a release with NO
 * build-time client id rather than one that signs in with the id of the development
 * certificate.
 */
actual fun buildTimeGoogleClientId(profile: BuildProfile): BuildTimeGoogleClientConfig? =
    generatedGoogleClientId(profile)
