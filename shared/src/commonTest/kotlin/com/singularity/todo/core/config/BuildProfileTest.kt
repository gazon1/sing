package com.singularity.todo.core.config

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Which project a build talks to, and what a build that says nothing is.
 *
 * The declaration is the manifest attribute of the variant, and the fallback
 * is what the build IS: a debuggable build is a development build, and a build
 * that is not debuggable is a release one. The fallback is not a guess — it is
 * the property that every APK of the two kinds has.
 */
@Tag("fast")
class BuildProfileTest {
    @Test
    fun `the declaration names the development profile`() {
        assertEquals(
            BuildProfile.DEVELOPMENT,
            resolveBuildProfile(declared = "development", debuggable = false),
        )
    }

    @Test
    fun `the declaration names the production profile`() {
        assertEquals(
            BuildProfile.PRODUCTION,
            resolveBuildProfile(declared = "production", debuggable = true),
        )
    }

    @Test
    fun `a build that declares nothing is the one it is`() {
        assertEquals(
            BuildProfile.DEVELOPMENT,
            resolveBuildProfile(declared = null, debuggable = true),
        )
        assertEquals(
            BuildProfile.PRODUCTION,
            resolveBuildProfile(declared = null, debuggable = false),
        )
    }

    @Test
    fun `a declaration that names no profile is the one the build is`() {
        assertEquals(
            BuildProfile.DEVELOPMENT,
            resolveBuildProfile(declared = "staging", debuggable = true),
        )
        assertEquals(
            BuildProfile.PRODUCTION,
            resolveBuildProfile(declared = "staging", debuggable = false),
        )
    }

    @Test
    fun `the declaration is read whatever it looks like`() {
        assertEquals(
            BuildProfile.PRODUCTION,
            resolveBuildProfile(declared = "  Production ", debuggable = true),
        )
        assertEquals(
            BuildProfile.DEVELOPMENT,
            resolveBuildProfile(declared = "DEVELOPMENT", debuggable = false),
        )
    }
}
