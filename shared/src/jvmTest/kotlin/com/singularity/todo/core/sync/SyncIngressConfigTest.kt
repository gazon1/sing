package com.singularity.todo.core.sync

import com.singularity.todo.core.auth.SecureStorage
import com.singularity.todo.core.auth.SupabaseConfig
import com.singularity.todo.core.auth.SupabaseConfigResolver
import com.singularity.todo.core.ids.IdGenerator
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * The ingress address in the project's configuration.
 *
 * The address is optional, and the three states it can be in - named, unnamed,
 * cleared - are all ordinary: a project without an ingress syncs over the JSON
 * wire, and clearing the address has to take it back there rather than leave
 * a stale ingress behind.
 */
@Tag("fast")
class SyncIngressConfigTest {
    @Test
    fun `a project without an ingress has no address`() =
        runTest {
            val store = MapSecureStorage()
            val resolver = resolver()

            resolver.store(store, SupabaseConfig(url = "https://p.supabase.co", anonKey = "anon"))

            assertNull(resolver.resolve(store)?.ingressUrl)
        }

    @Test
    fun `the address travels with the project`() =
        runTest {
            val store = MapSecureStorage()
            val resolver = resolver()

            resolver.store(
                store,
                SupabaseConfig(
                    url = "https://p.supabase.co",
                    anonKey = "anon",
                    ingressUrl = "https://ingress.example.com",
                ),
            )

            assertEquals("https://ingress.example.com", resolver.resolve(store)?.ingressUrl)
        }

    @Test
    fun `an empty address means no ingress and not a stored blank`() =
        runTest {
            val store = MapSecureStorage()
            val resolver = resolver()

            resolver.store(
                store,
                SupabaseConfig(
                    url = "https://p.supabase.co",
                    anonKey = "anon",
                    ingressUrl = "https://ingress.example.com",
                ),
            )
            resolver.store(
                store,
                SupabaseConfig(
                    url = "https://p.supabase.co",
                    anonKey = "anon",
                    ingressUrl = "   ",
                ),
            )

            assertNull(resolver.resolve(store)?.ingressUrl)
            assertNull(store.read(SupabaseConfigResolver.KEY_INGRESS_URL))
        }

    @Test
    fun `signing out forgets the address with the project`() =
        runTest {
            val store = MapSecureStorage()
            val resolver = resolver()
            resolver.store(
                store,
                SupabaseConfig(
                    url = "https://p.supabase.co",
                    anonKey = "anon",
                    ingressUrl = "https://ingress.example.com",
                ),
            )

            resolver.clear(store)

            assertNull(resolver.resolve(store))
            assertNull(store.read(SupabaseConfigResolver.KEY_INGRESS_URL))
        }

    @Test
    fun `an address over plain HTTP to somebody else's host is not stored`() =
        runTest {
            val store = MapSecureStorage()
            val resolver = resolver()

            // The binary wire sends the caller's bearer token to this
            // address. An address that would send it in the open is not a
            // configuration the app may keep.
            assertFailsWith<IllegalArgumentException> {
                resolver.store(
                    store,
                    SupabaseConfig(
                        url = "https://p.supabase.co",
                        anonKey = "anon",
                        ingressUrl = "http://ingress.example.com",
                    ),
                )
            }

            assertNull(store.read(SupabaseConfigResolver.KEY_INGRESS_URL))
        }

    @Test
    fun `plain HTTP is allowed on a loopback address`() =
        runTest {
            val store = MapSecureStorage()
            val resolver = resolver()

            resolver.store(
                store,
                SupabaseConfig(
                    url = "https://p.supabase.co",
                    anonKey = "anon",
                    ingressUrl = "http://127.0.0.1:8080",
                ),
            )

            assertEquals("http://127.0.0.1:8080", resolver.resolve(store)?.ingressUrl)
        }

    @Test
    fun `an address that is not an address is not stored`() =
        runTest {
            val store = MapSecureStorage()
            val resolver = resolver()

            assertFailsWith<IllegalArgumentException> {
                resolver.store(
                    store,
                    SupabaseConfig(
                        url = "https://p.supabase.co",
                        anonKey = "anon",
                        ingressUrl = "ingress.example.com",
                    ),
                )
            }

            assertNull(store.read(SupabaseConfigResolver.KEY_INGRESS_URL))
        }

    private fun resolver(): SupabaseConfigResolver =
        SupabaseConfigResolver(
            idGenerator =
                object : IdGenerator {
                    override fun next(): String = "id"
                },
            // No build-time configuration: a test that wanted one would say so.
            buildTime = { null },
        )

    /** A keyring that is a map. The secure store is the config's home, not a secret here. */
    private class MapSecureStorage : SecureStorage {
        private val values = mutableMapOf<String, String>()

        override suspend fun read(key: String): String? = values[key]

        override suspend fun write(
            key: String,
            value: String,
        ) {
            values[key] = value
        }

        override suspend fun delete(key: String) {
            values.remove(key)
        }
    }
}
