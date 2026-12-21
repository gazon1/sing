package com.singularity.todo.core.auth

import com.singularity.todo.core.config.BuildProfile

/**
 * Android: the build-time configuration the Pkl configuration declares.
 *
 * The build evaluates the Pkl modules of `config/app-config` and generates
 * the Kotlin of them, and the generated value is the one both platforms
 * read. There is no `BuildConfig` field to read and no reflection to do: the
 * value the build supplied is the value the application gets.
 *
 * A release build that supplies none has none: the absence is a property of
 * the build, and not a flag that could disagree with it.
 *
 * The profile names the pair (#3850): a debug build reads the development
 * pair and a release build reads the production one. The release never reads
 * the development pair, so a build that configured only the development pair
 * ships a release with NO build-time configuration rather than one that talks
 * to the development database.
 */
actual fun buildTimeSupabaseConfig(profile: BuildProfile): BuildTimeSupabaseConfig? = generatedSupabaseConfig(profile)
