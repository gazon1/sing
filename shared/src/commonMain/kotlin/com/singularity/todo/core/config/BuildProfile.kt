package com.singularity.todo.core.config

/**
 * Which project a build points the application at (#3850).
 *
 * The application talks to two Supabase projects, and the two are never the same:
 * the development one, which a developer works against, and the production one,
 * which a release talks to. A build declares which of them it is, and the
 * declaration is what the configuration is read through.
 *
 * The enum is the DECLARATION, not a flag: there is no third value and no
 * "either" — a build is one of the two, and a build that says nothing is
 * resolved by [resolveBuildProfile] rather than left in the dark.
 */
enum class BuildProfile {
    /** The development project: what a developer works against. */
    DEVELOPMENT,

    /** The production project: what a release talks to. */
    PRODUCTION,
    ;

    companion object {
        /**
         * The manifest attribute a build declares its profile with.
         *
         * A manifest attribute and not a build field: the value belongs to the
         * VARIANT, and the manifest of a variant is the one place a variant says
         * what it is. A build field would put the value in every copy of the
         * application, and the release copy would carry the answer of the debug
         * one beside it.
         */
        const val META_DATA_NAME = "com.singularity.todo.buildProfile"

        /**
         * The profile the name declares, or null when the name declares none.
         *
         * A name that is not one of the two is not a profile, and it is not
         * guessed at: [resolveBuildProfile] falls back to what the build IS.
         */
        fun fromName(name: String?): BuildProfile? =
            when (name?.trim()?.lowercase()) {
                "development" -> DEVELOPMENT
                "production" -> PRODUCTION
                else -> null
            }
    }
}

/**
 * The profile of the running build.
 *
 * A port, because "which project does this build talk to" is a question the
 * PLATFORM answers: the Android application reads it from the manifest of its
 * variant, and the desktop application is a development tool that talks to the
 * development project. Common code asks the question and never reads the
 * answer itself.
 */
interface BuildProfilePort {
    /** The profile of the running build. */
    fun profile(): BuildProfile
}

/**
 * The profile a build declares, or the one that the build IS when it declares
 * none.
 *
 * The declaration wins, and the fallback is not a guess: a build that is
 * debuggable is a development build, and a build that is not is a release one.
 * The fallback is what keeps an APK that lost its manifest attribute from
 * pointing at the production project while it is being debugged.
 *
 * The function is a FUNCTION and not a value, so that a test can say what a
 * missing declaration does without a build that has one.
 */
fun resolveBuildProfile(
    declared: String?,
    debuggable: Boolean,
): BuildProfile =
    BuildProfile.fromName(declared)
        ?: if (debuggable) BuildProfile.DEVELOPMENT else BuildProfile.PRODUCTION
