package com.singularity.todo.core.auth

import com.singularity.todo.core.config.AppConfigValues
import com.singularity.todo.core.config.BuildProfile
import com.singularity.todo.core.ids.IdGenerator
import com.singularity.todo.core.sync.SyncIngressAddress

/**
 * Where the app should talk to, and as whom.
 *
 * ## The key is not a secret, and saying so is the point
 *
 * The Supabase **anon** key is a publishable identifier: it ships inside every copy
 * of the app and is meant to be readable by anyone who has one. The **service-role**
 * key is not, and it never appears here, in the transport, or in any build
 * configuration. Every server entry point runs as the authenticated role under
 * row-level policies, so nothing the client holds is capable of reading another
 * account's rows.
 *
 * That is why [anonKey] lives in a config object at all. A future reader looking for
 * something to protect here should read this paragraph and move on to the token
 * store, which is where the real secret is.
 */
data class SupabaseConfig(
    val url: String,
    val anonKey: String,
    /**
     * The address of the project's binary sync ingress, when it has one.
     *
     * The ingress is a separate service that stands between the app and
     * PostgREST: PostgREST speaks JSON, and the app's binary wire speaks
     * Protobuf. A project without an ingress has no binary wire at all, and
     * that is an ordinary state - the same shape as "no project configured".
     *
     * Null therefore means "this project has no ingress", not "the ingress is
     * broken": the app answers it by keeping to the wire it has.
     *
     * The address has to speak HTTPS, unless it names the machine itself: the
     * binary wire sends the caller's bearer token to it, and a token that
     * travels in the open is a session handed to whoever is on the wire. The
     * rule lives in [SyncIngressAddress], and it is enforced both where the
     * address is stored and immediately before a request goes out.
     */
    val ingressUrl: String? = null,
) {
    init {
        require(url.isNotBlank()) { "supabase url must not be blank" }
        require(anonKey.isNotBlank()) { "supabase anon key must not be blank" }
    }
}

/**
 * Build-time configuration, present only for development and for builds whose
 * packager chose to bake the project in.
 *
 * The **only** place a URL and key are allowed to come from without the user having
 * entered them. It exists so a developer can run the app against a real project
 * without typing a URL on first launch, and it is null in a build that supplied no
 * project so that "the app cannot reach the server" is a state the app has to handle
 * rather than one it can never enter.
 *
 * The distinction is the reason this is a separate type from [SupabaseConfig]: the
 * build-time value is a fallback, and the user may replace it at any time.
 */
data class BuildTimeSupabaseConfig(val url: String, val anonKey: String)

/**
 * The build-time configuration the Pkl configuration declares for the given
 * profile, or null when the build declared none.
 *
 * The values come from the generated application configuration: the build
 * evaluates the Pkl modules of `config/app-config`, and the Pkl modules read
 * the values the allow-list approves. Both platforms read the SAME contract,
 * so a checkout that configures a project configures it for the Android
 * application and for the desktop one alike.
 *
 * The pair is all-or-nothing, and the pair rule is in the schema: the Pkl
 * module declares the two values as ONE value, and a checkout with half a
 * pair has no build-time configuration at all.
 *
 * The profile is a PART of the contract and not a filter over it (#3850): the
 * configuration declares a pair for the development project and a pair for the
 * production one, and the build reads the pair its own profile names. A
 * profile that names a pair the build did not supply has no configuration —
 * the release never inherits the development pair, not even when the
 * development pair is the only one there is.
 */
fun generatedSupabaseConfig(profile: BuildProfile): BuildTimeSupabaseConfig? {
    val supabase = AppConfigValues.config.supabase
    val development = supabase.development
    val production = supabase.production
    return selectBuildTimeSupabaseConfig(
        profile = profile,
        development = buildTimeSupabaseConfigOf(development?.url, development?.anonKey),
        production = buildTimeSupabaseConfigOf(production?.url, production?.anonKey),
    )
}

/**
 * The configuration the profile names, out of the two the build declared.
 *
 * The rule is a FUNCTION and not a value, so that a test can say what a
 * release does with a build-time configuration of the development project
 * without a build that supplies one: the answer is NOTHING. The release
 * never inherits the development pair — a release that talks to the
 * development database is a release that writes to the wrong database, and
 * the cost of that is paid by the data, not by the build.
 *
 * The function takes the two configurations and not the generated ones, so
 * that the rule is about the VALUES and not about where they came from.
 */
fun selectBuildTimeSupabaseConfig(
    profile: BuildProfile,
    development: BuildTimeSupabaseConfig?,
    production: BuildTimeSupabaseConfig?,
): BuildTimeSupabaseConfig? =
    when (profile) {
        BuildProfile.DEVELOPMENT -> development
        BuildProfile.PRODUCTION -> production
    }

/**
 * The build-time configuration the given values describe, or null when they do not
 * describe one.
 *
 * The pair is all-or-nothing, and the rule is here as well as in the schema: a URL
 * without a key is not a configuration, and it is not a half-configuration either. A
 * build that supplied half a pair has supplied nothing, and the application asks the
 * user for a configuration instead of failing at the first request.
 *
 * The rule is a FUNCTION and not a value: it is the one thing both platforms read, and
 * a test can therefore say what a half-pair does without a build that supplies one.
 */
fun buildTimeSupabaseConfigOf(
    url: String?,
    anonKey: String?,
): BuildTimeSupabaseConfig? =
    if (url.isNullOrBlank() || anonKey.isNullOrBlank()) {
        null
    } else {
        BuildTimeSupabaseConfig(url = url, anonKey = anonKey)
    }

/**
 * The build-time configuration of the given profile, or null when there is
 * none.
 *
 * The platform owns the part it still owns: a runtime override on the JVM,
 * where a developer points the desktop application at a project without
 * rebuilding it. Everything else is the generated contract, on every
 * platform.
 *
 * The profile is a PARAMETER and not something the platform reads on its own:
 * the platform does not know which project a build is for — the build does,
 * and it says so through the profile it declares.
 */
expect fun buildTimeSupabaseConfig(profile: BuildProfile): BuildTimeSupabaseConfig?

/**
 * Resolves the configuration to use, preferring what the user or installer supplied.
 *
 * The order is not arbitrary. A value in the secure store is the user's own project —
 * a self-hosted or private one — and it must win over a developer's leftover build
 * flag, or a debug build pointed at a test project would silently override the real
 * thing. The build-time value is a *fallback*, which is the only honest description of
 * it: it exists so a fresh clone runs, not so a shipped app has credentials.
 */
class SupabaseConfigResolver(
    private val idGenerator: IdGenerator,
    private val buildTime: () -> BuildTimeSupabaseConfig?,
) {
    companion object {
        /** Keys in the secure store. Public on purpose — they are not secrets either. */
        const val KEY_URL = "supabase.url"
        const val KEY_ANON_KEY = "supabase.anon_key"

        /**
         * The key the ingress address is stored under.
         *
         * Not a secret either - an address is a place, not a credential - but it
         * lives beside the project URL because it is the same thing: where this
         * project's sync traffic goes.
         */
        const val KEY_INGRESS_URL = "sync.ingress_url"
    }

    /**
     * The stored configuration, or null when nothing has been configured.
     *
     * Null is a real state and not an error: a fresh install has no server, and the
     * app has to be able to say so rather than throwing on the first frame.
     */
    suspend fun resolve(store: SecureStorage): SupabaseConfig? {
        val stored =
            store.read(KEY_URL)?.let { url ->
                store.read(KEY_ANON_KEY)?.takeIf { it.isNotBlank() }?.let { anonKey ->
                    SupabaseConfig(
                        url = url,
                        anonKey = anonKey,
                        ingressUrl = store.read(KEY_INGRESS_URL)?.trim()?.takeIf { it.isNotEmpty() },
                    )
                }
            }
        if (stored != null) return stored

        return buildTime()?.let { SupabaseConfig(url = it.url, anonKey = it.anonKey) }
    }

    /**
     * Stores a configuration, replacing whatever was there.
     *
     * Rejects a blank half rather than storing it, because a stored URL with no key is
     * indistinguishable from "not configured" until the first request fails, and the
     * failure arrives as a network error that looks like a server problem.
     */
    suspend fun store(
        store: SecureStorage,
        config: SupabaseConfig,
    ) {
        require(config.url.isNotBlank() && config.anonKey.isNotBlank()) {
            "refusing to store a half-configured supabase config"
        }
        // The ingress address is checked BEFORE anything is written: an
        // address that would carry the user's bearer token in the open is not
        // a configuration that may be stored, and a half-stored one - the
        // project written, the address refused - is a configuration the app
        // would read as if it were complete.
        val ingress = config.ingressUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (ingress != null) {
            val refusal = SyncIngressAddress.refusal(ingress)
            require(refusal == null) {
                "refusing to store a sync ingress address that is not usable: $refusal."
            }
        }
        store.write(KEY_URL, config.url)
        store.write(KEY_ANON_KEY, config.anonKey)
        if (ingress != null) {
            store.write(KEY_INGRESS_URL, ingress)
        } else {
            // An empty ingress address is not an ingress that cannot be
            // reached - it is no ingress, and leaving the old one behind would
            // keep sending traffic to a service the user has just removed.
            store.delete(KEY_INGRESS_URL)
        }
    }

    /**
     * Forgets the stored configuration, so the next [resolve] falls back to the
     * build-time value.
     *
     * Sign-out calls this: leaving another account's project configured on a shared
     * device is the kind of thing nobody remembers to clean up.
     */
    suspend fun clear(store: SecureStorage) {
        store.delete(KEY_URL)
        store.delete(KEY_ANON_KEY)
        store.delete(KEY_INGRESS_URL)
    }
}

/**
 * The narrow slice of secure storage this needs.
 *
 * An interface rather than [com.singularity.todo.core.security.SecureStoragePort] so
 * the config layer does not depend on the whole secure-storage abstraction, and so a
 * test can supply a map without implementing a keyring.
 */
interface SecureStorage {
    suspend fun read(key: String): String?

    suspend fun write(
        key: String,
        value: String,
    )

    suspend fun delete(key: String)
}
