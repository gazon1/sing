package com.singularity.todo.feature.calendarSync.auth

import com.singularity.todo.core.auth.SecureStorage
import com.singularity.todo.core.config.AppConfigValues
import com.singularity.todo.core.config.BuildProfile

/**
 * The OAuth client id a Google sign-in should use.
 *
 * @param clientId the "installed application" client id, e.g. `…apps.googleusercontent.com`.
 */
data class GoogleClientIdConfig(val clientId: String) {
    init {
        require(clientId.isNotBlank()) { "a blank Google client id is not a configuration" }
    }
}

/**
 * Build-time configuration, present only for development and for builds whose packager
 * chose to bake the id in.
 *
 * ## The client id is not a secret
 *
 * This is worth stating plainly because the instinct on seeing a Google credential is to
 * treat it like one. It is not. An OAuth *client id* identifies the application; it ships
 * inside every copy of every app that uses Google sign-in and is designed to be read by
 * anyone who unzips the APK. Google's own guidance for installed/native clients is that
 * the accompanying **client secret is not confidential** either — a native app cannot keep
 * one, so treating it as a secret buys nothing and breaks legitimate installs. What is
 * secret, and what this project keeps in the platform keystore, is the **refresh token**
 * handed back at the end of consent; see [GoogleCredentialStore].
 *
 * So the client id may come from `local.properties` at build time, and the release build
 * may embed it. What may not be embedded is the token, and it is not.
 */
data class BuildTimeGoogleClientConfig(val clientId: String)

/**
 * The client id the build-time configuration declares for the given profile,
 * or null when it declares none.
 *
 * The values come from the generated application configuration: the build evaluates the
 * Pkl modules of `config/app-config`, and the Pkl module reads the values the
 * allow-list approves. Both platforms read the SAME contract, so a checkout that
 * configures a Google Cloud project configures it for the Android application and for
 * the desktop one alike.
 *
 * A build without a client id has none: the absence is a property of the build, and not
 * a flag that could disagree with it.
 *
 * The profile is a PART of the contract and not a filter over it (#3850): the
 * configuration declares a client id for the development project and a client
 * id for the production one, and the build reads the one its own profile
 * names. A profile that names a client id the build did not supply has none
 * — the release never inherits the development one, not even when the
 * development one is the only one there is.
 *
 * The split is not a matter of taste: an OAuth client id of an installed
 * application is bound to the signing certificate of that application, and a
 * debug build and a release build are signed with different certificates. A
 * release that carried the debug client id would fail the sign-in with an
 * error that names no cause.
 */
fun generatedGoogleClientId(profile: BuildProfile): BuildTimeGoogleClientConfig? {
    val google = AppConfigValues.config.google
    return selectBuildTimeGoogleClientId(
        profile = profile,
        development = buildTimeGoogleClientConfigOf(google.development?.value),
        production = buildTimeGoogleClientConfigOf(google.production?.value),
    )
}

/**
 * The client id the profile names, out of the two the build declared.
 *
 * The rule is a FUNCTION and not a value, so that a test can say what a
 * release does with a build-time client id of the development project
 * without a build that supplies one: the answer is NOTHING. The release
 * never inherits the development client id.
 *
 * The function takes the two configurations and not the generated ones, so
 * that the rule is about the VALUES and not about where they came from.
 */
fun selectBuildTimeGoogleClientId(
    profile: BuildProfile,
    development: BuildTimeGoogleClientConfig?,
    production: BuildTimeGoogleClientConfig?,
): BuildTimeGoogleClientConfig? =
    when (profile) {
        BuildProfile.DEVELOPMENT -> development
        BuildProfile.PRODUCTION -> production
    }

/**
 * The build-time client id the given value describes, or null when it describes none.
 *
 * A blank id is no id: the application asks the user to paste one, and a build-time
 * value that cannot be read is not a configuration.
 */
fun buildTimeGoogleClientConfigOf(clientId: String?): BuildTimeGoogleClientConfig? =
    if (clientId.isNullOrBlank()) {
        null
    } else {
        BuildTimeGoogleClientConfig(clientId)
    }

/**
 * The build-time client id of the given profile, or null when the build has none.
 *
 * Both platforms read the generated contract: the build evaluates the Pkl modules of
 * `config/app-config`, and the value it declared is the value the application gets.
 * JVM/Desktop owns one thing more — the runtime override, a system property that lets a
 * developer point the packaged application at a Google Cloud project without rebuilding
 * it. The packaged application sets no system properties, so it cannot produce a client
 * id of its own.
 *
 * The profile is a PARAMETER and not something the platform reads on its own:
 * the platform does not know which project a build is for — the build does,
 * and it says so through the profile it declares.
 */
expect fun buildTimeGoogleClientId(profile: BuildProfile): BuildTimeGoogleClientConfig?

/**
 * Resolves which OAuth client id to use, preferring what the user typed.
 *
 * ## The order, and why it is the other way round from Supabase
 *
 * [com.singularity.todo.core.auth.SupabaseConfigResolver] lets a stored value beat the
 * build-time one, because a developer's leftover `local.properties` must not hijack the
 * server a real user configured. Here the opposite is right. A user who pastes a client id
 * is standing in front of a *specific Google Cloud project* — usually their own, with its
 * own calendars — and the id baked into the build belongs to the packager's project. Their
 * paste is about the data, and should win.
 *
 * A Google Calendar sync writes into a real account. Sending a user's events to a project
 * the packager controls is not a misconfiguration, it is a disclosure, so the resolution
 * order is a security decision rather than a convenience one.
 */
class GoogleClientIdResolver(private val buildTime: () -> BuildTimeGoogleClientConfig?) {
    companion object {
        /** Key in the secure store. A client id is not a secret; this is namespacing, not secrecy. */
        const val KEY_CLIENT_ID = "google.calendar_client_id"
    }

    /**
     * The client id to use, or null when neither a stored nor a build-time one exists.
     *
     * Null is the honest "this build cannot sign in" state, and the sign-in screen has to
     * render it as a prompt to configure rather than as an error.
     */
    suspend fun resolve(store: SecureStorage): GoogleClientIdConfig? {
        val stored = store.read(KEY_CLIENT_ID)?.takeIf { it.isNotBlank() }
        if (stored != null) return GoogleClientIdConfig(stored)
        return buildTime()?.let { GoogleClientIdConfig(it.clientId) }
    }

    /**
     * Stores [clientId], replacing whatever was there.
     *
     * Rejects a blank value rather than storing it: a stored blank and a stored client id
     * are indistinguishable at the next read, and the failure would surface as an OAuth
     * error from Google several screens later.
     */
    suspend fun store(
        store: SecureStorage,
        clientId: String,
    ) {
        require(clientId.isNotBlank()) { "refusing to store a blank Google client id" }
        store.write(KEY_CLIENT_ID, clientId)
    }

    /** Forgets the stored id, so the build-time one applies again. */
    suspend fun clear(store: SecureStorage) {
        store.delete(KEY_CLIENT_ID)
    }
}
