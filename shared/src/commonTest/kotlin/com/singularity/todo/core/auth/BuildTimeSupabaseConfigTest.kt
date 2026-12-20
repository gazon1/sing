package com.singularity.todo.core.auth

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * What a build-time Supabase configuration is, and what it is not.
 *
 * The pair is all-or-nothing. A URL without a key is not a configuration, and a key
 * without a URL is not one either: a build that supplied half a pair has supplied
 * nothing, and the application asks the user for a configuration instead of failing at
 * the first request.
 *
 * These are the cases the schema cannot express on its own — the schema refuses a
 * malformed pair, and this says what a MISSING half does.
 */
@Tag("fast")
class BuildTimeSupabaseConfigTest {
    @Test
    fun `a build that supplied nothing has no configuration`() {
        assertNull(buildTimeSupabaseConfigOf(null, null))
    }

    @Test
    fun `a complete pair is a configuration`() {
        val config = buildTimeSupabaseConfigOf("https://example.supabase.co", "anon-key")

        assertEquals("https://example.supabase.co", config?.url)
        assertEquals("anon-key", config?.anonKey)
    }

    @Test
    fun `a url without a key is not a configuration`() {
        assertNull(buildTimeSupabaseConfigOf("https://example.supabase.co", null))
    }

    @Test
    fun `a key without a url is not a configuration`() {
        assertNull(buildTimeSupabaseConfigOf(null, "anon-key"))
    }

    @Test
    fun `a blank half is not a configuration`() {
        assertNull(buildTimeSupabaseConfigOf("https://example.supabase.co", "   "))
        assertNull(buildTimeSupabaseConfigOf("   ", "anon-key"))
    }
}
