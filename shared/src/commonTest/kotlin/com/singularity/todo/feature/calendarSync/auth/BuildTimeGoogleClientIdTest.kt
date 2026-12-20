package com.singularity.todo.feature.calendarSync.auth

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
}
