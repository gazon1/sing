package com.singularity.todo.feature.calendarSync.auth

import com.singularity.todo.core.config.BuildProfile
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * What a build-time Google client id is, and what it is not.
 *
 * A build without a client id has none: the application asks the user to paste one.
 * A blank id is no id either — the sign-in screen renders the absence as a prompt to
 * configure, and a blank value cannot be rendered as one.
 */
@Tag("fast")
class BuildTimeGoogleClientIdTest {
    @Test
    fun `a build that supplied no client id has none`() {
        assertNull(buildTimeGoogleClientConfigOf(null))
    }

    @Test
    fun `a blank client id is no client id`() {
        assertNull(buildTimeGoogleClientConfigOf("   "))
    }

    @Test
    fun `the client id the build supplied is the one the application reads`() {
        val config = buildTimeGoogleClientConfigOf("1234-abcd.apps.googleusercontent.com")

        assertEquals("1234-abcd.apps.googleusercontent.com", config?.clientId)
    }

    @Test
    fun `the development profile reads the development client id`() {
        val config =
            selectBuildTimeGoogleClientId(
                profile = BuildProfile.DEVELOPMENT,
                development = BuildTimeGoogleClientConfig("dev-id.apps.googleusercontent.com"),
                production = BuildTimeGoogleClientConfig("prod-id.apps.googleusercontent.com"),
            )

        assertEquals("dev-id.apps.googleusercontent.com", config?.clientId)
    }

    @Test
    fun `the production profile reads the production client id`() {
        val config =
            selectBuildTimeGoogleClientId(
                profile = BuildProfile.PRODUCTION,
                development = BuildTimeGoogleClientConfig("dev-id.apps.googleusercontent.com"),
                production = BuildTimeGoogleClientConfig("prod-id.apps.googleusercontent.com"),
            )

        assertEquals("prod-id.apps.googleusercontent.com", config?.clientId)
    }

    @Test
    fun `the production profile never inherits the development client id`() {
        // An OAuth client id of an installed application is bound to the
        // SIGNING CERTIFICATE, and the release is signed with another one than
        // the debug build: a release that carries the development client id
        // signs in with an id Google does not know for that certificate.
        val config =
            selectBuildTimeGoogleClientId(
                profile = BuildProfile.PRODUCTION,
                development = BuildTimeGoogleClientConfig("dev-id.apps.googleusercontent.com"),
                production = null,
            )

        assertNull(config)
    }

    @Test
    fun `a profile that names no client id has none`() {
        val config =
            selectBuildTimeGoogleClientId(
                profile = BuildProfile.PRODUCTION,
                development = null,
                production = null,
            )

        assertNull(config)
    }
}
