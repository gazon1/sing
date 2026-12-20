package com.singularity.todo.core.security

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The keyring and the fallback file are one store, not two.
 *
 * ## What is at stake
 *
 * The JVM build keeps a secret in the OS keyring and, when the keyring is not
 * there, in an encrypted file. Two defects made the two disagree:
 *
 *  - the keyring's value was trimmed, and an empty one was reported as absent,
 *    so the same key answered with two different values depending on which
 *    backend had it;
 *  - a write that reached the keyring never reached the file, so a keyring
 *    that came back and then went away again made the file answer with the
 *    value from **before** — an old API key, an old refresh token, with no
 *    error anywhere.
 *
 * ## Why the key material is pinned here
 *
 * The fallback file's key is derived from `user.home` by default, and
 * `user.home` is process-global: the test suite runs classes concurrently in
 * one JVM, and another test that redirects it changes the key under a store
 * that is in use. The read that follows the write then cannot decrypt what
 * the write encrypted, and the store reports corruption where there is none.
 * The sibling test `JvmSecureStorageRecoveryTest` pins the material for the
 * same reason; this one pins it too.
 */
@Tag("fast")
class JvmSecureStorageKeyringTest {
    @TempDir
    lateinit var tempDir: Path

    private val secureBin: Path get() = tempDir.resolve("secure.bin")

    @Test
    fun `fallback round-trips a value when a keyring is available`() =
        runTest {
            val keyring = mutableMapOf<String, String>()

            fun make() =
                object : JvmSecureStorage() {
                    override val fallbackFile: Path = this@JvmSecureStorageKeyringTest.secureBin

                    override fun keyMaterial(): String = this@JvmSecureStorageKeyringTest.tempDir.toString()

                    override fun secretToolAvailable() = true

                    override fun secretToolRead(key: String): String? = keyring[key]

                    override fun secretToolWrite(
                        key: String,
                        value: String,
                    ): Boolean {
                        keyring[key] = value
                        return true
                    }
                }
            val first = make()
            first.write("key", "secret value")
            // A second instance sharing the same keyring must decrypt the file.
            val second = make()
            assertEquals("secret value", second.read("key"))
        }

    /**
     * A secret is read back exactly as it was written.
     *
     * The keyring's value used to be trimmed, so a credential with whitespace
     * around it came back without it — corrupted, with nothing to show for it.
     */
    @Test
    fun `a secret with whitespace reads back as it was written`() =
        runTest {
            val keyring = mutableMapOf<String, String>()
            val storage =
                object : JvmSecureStorage() {
                    override val fallbackFile: Path = this@JvmSecureStorageKeyringTest.secureBin

                    override fun keyMaterial(): String = this@JvmSecureStorageKeyringTest.tempDir.toString()

                    override fun secretToolAvailable() = true

                    override fun secretToolRead(key: String): String? = keyring[key]

                    override fun secretToolWrite(
                        key: String,
                        value: String,
                    ): Boolean {
                        keyring[key] = value
                        return true
                    }
                }

            storage.write("key", "  secret value  ")

            assertEquals("  secret value  ", storage.read("key"))
        }

    /**
     * An empty secret is a secret, not an absent one.
     *
     * The port says `null` means "there is no such key". An empty value that
     * came back as `null` sent the app down the sign-in path with a credential
     * the user had already stored.
     */
    @Test
    fun `an empty secret reads back as an empty value`() =
        runTest {
            val keyring = mutableMapOf<String, String>()
            val storage =
                object : JvmSecureStorage() {
                    override val fallbackFile: Path = this@JvmSecureStorageKeyringTest.secureBin

                    override fun keyMaterial(): String = this@JvmSecureStorageKeyringTest.tempDir.toString()

                    override fun secretToolAvailable() = true

                    override fun secretToolRead(key: String): String? = keyring[key]

                    override fun secretToolWrite(
                        key: String,
                        value: String,
                    ): Boolean {
                        keyring[key] = value
                        return true
                    }
                }

            storage.write("key", "")

            assertEquals("", storage.read("key"))
        }

    /**
     * The file never answers with a value older than the keyring's.
     *
     * The sequence is the one the defect needed: the keyring is unavailable at
     * first launch, so the credential goes to the file; the keyring comes back,
     * and the new credential goes there too; the keyring fails again, and the
     * read falls through to the file.
     *
     * The file must not answer with the credential from **before** the keyring
     * came back — that one has been replaced, and answering with it would hand
     * the app a revoked credential as if nothing had happened. So the write that
     * reached the keyring drops the file's copy of that key.
     *
     * What the file answers afterwards is "absent", not "the old value". A user
     * who has to sign in again is a smaller harm than a user whose app keeps
     * using a credential that was replaced on purpose.
     */
    @Test
    fun `the fallback file never holds a value older than the keyring's`() =
        runTest {
            val keyring = mutableMapOf<String, String>()
            var keyringUp = false

            fun make() =
                object : JvmSecureStorage() {
                    override val fallbackFile: Path = this@JvmSecureStorageKeyringTest.secureBin

                    override fun keyMaterial(): String = this@JvmSecureStorageKeyringTest.tempDir.toString()

                    override fun secretToolAvailable() = keyringUp

                    override fun secretToolRead(key: String): String? = if (keyringUp) keyring[key] else null

                    override fun secretToolWrite(
                        key: String,
                        value: String,
                    ): Boolean {
                        if (!keyringUp) return false
                        keyring[key] = value
                        return true
                    }
                }

            // 1. The keyring is unavailable: the credential goes to the file.
            keyringUp = false
            make().write("key", "old credential")

            // 2. The keyring comes back: the new credential is written, and the
            //    file's copy of the key is dropped.
            keyringUp = true
            make().write("key", "new credential")

            // 3. The keyring fails again: the read falls through to the file.
            keyringUp = false
            assertNull(
                make().read("key"),
                "the file answered with the credential from before the keyring came back",
            )
        }

    /**
     * The file's copy of a key is dropped only for that key.
     *
     * The file is one store with many keys. Dropping the stale copy of one
     * must not take the others with it — the whole file is erased on an
     * unreadable error, so a careless "rewrite the file" would cost every
     * secret in it.
     */
    @Test
    fun `the keyring's write drops only its own key from the file`() =
        runTest {
            val keyring = mutableMapOf<String, String>()
            var keyringUp = false

            fun make() =
                object : JvmSecureStorage() {
                    override val fallbackFile: Path = this@JvmSecureStorageKeyringTest.secureBin

                    override fun keyMaterial(): String = this@JvmSecureStorageKeyringTest.tempDir.toString()

                    override fun secretToolAvailable() = keyringUp

                    override fun secretToolRead(key: String): String? = if (keyringUp) keyring[key] else null

                    override fun secretToolWrite(
                        key: String,
                        value: String,
                    ): Boolean {
                        if (!keyringUp) return false
                        keyring[key] = value
                        return true
                    }
                }

            keyringUp = false
            make().write("other", "other credential")
            make().write("key", "old credential")

            keyringUp = true
            make().write("key", "new credential")

            keyringUp = false
            assertNull(make().read("key"))
            assertEquals("other credential", make().read("other"))
        }

    /** A key that was never written is absent, not empty. */
    @Test
    fun `a key that was never written is absent`() =
        runTest {
            val storage =
                object : JvmSecureStorage() {
                    override val fallbackFile: Path = this@JvmSecureStorageKeyringTest.secureBin

                    override fun keyMaterial(): String = this@JvmSecureStorageKeyringTest.tempDir.toString()

                    override fun secretToolAvailable() = false
                }

            assertNull(storage.read("never-written"))
        }

    /**
     * The store's key does not follow the global `user.home`.
     *
     * The failure this guards against is a test that fails only when it runs
     * next to another test: the other test redirects `user.home`, the key
     * under this store changes, and the read that follows the write cannot
     * decrypt what the write encrypted. The store is this test's own, and
     * nothing outside it can change the key.
     */
    @Test
    fun `the store's key does not follow the global user home`() =
        runTest {
            fun make() =
                object : JvmSecureStorage() {
                    override val fallbackFile: Path = this@JvmSecureStorageKeyringTest.secureBin

                    override fun keyMaterial(): String = this@JvmSecureStorageKeyringTest.tempDir.toString()

                    // No keyring: the value goes to the file, and the file's
                    // key is the one this test pinned.
                    override fun secretToolAvailable() = false
                }

            make().write("other", "other credential")

            val previousHome = System.getProperty("user.home")
            try {
                System.setProperty("user.home", tempDir.resolve("somebody-elses-home").toString())

                assertEquals(
                    "other credential",
                    make().read("other"),
                    "the key followed the process-global user.home",
                )
            } finally {
                if (previousHome != null) {
                    System.setProperty("user.home", previousHome)
                } else {
                    System.clearProperty("user.home")
                }
            }
        }
}
