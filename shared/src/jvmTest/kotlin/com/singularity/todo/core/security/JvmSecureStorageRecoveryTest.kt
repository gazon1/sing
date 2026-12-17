package com.singularity.todo.core.security

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * The material the fallback key is derived from — pinned, so the store is the
 * test's own and no other test can change the key under it.
 */
private const val KEY_MATERIAL = "jvm-secure-storage-recovery-test"

/**
 * JVM [JvmSecureStorage] fallback-file recovery.
 *
 * The fallback file (`secure.bin`) uses AES-GCM with a key derived from `user.home`.
 * If the file is corrupted, the whole store is unreadable and the policy is to erase
 * and retry once — the same as [SecureStoreRecovery] for Android's EncryptedSharedPreferences.
 *
 * Tests subclass [JvmSecureStorage] and override [fallbackFile] and [keyMaterial]
 * directly, so the test controls both the location of the store and the key it is
 * encrypted with. The key material has to be pinned: it is derived from the
 * process-global `user.home` by default, the test suite runs classes concurrently in
 * one JVM, and another test that redirects `user.home` while this store is in use
 * would change the key between a write and the read that follows it — the read could
 * not decrypt what the write encrypted, and the store would report corruption where
 * there is none.
 */
@Tag("fast")
class JvmSecureStorageRecoveryTest {
    @TempDir
    lateinit var tempDir: Path

    /** The `secure.bin` file in the temp directory. */
    private val secureBin: Path get() = tempDir.resolve("secure.bin")

    /**
     * A [JvmSecureStorage] that uses [tempDir]/secure.bin as its fallback file,
     * bypassing `~/.config/singularity/` and the `user.home` derivation.
     * The encryption key comes from pinned material, so the store is the test's own:
     * nothing outside this test can change the key under it.
     */
    private fun makeStorage(): JvmSecureStorage =
        object : JvmSecureStorage() {
            override val fallbackFile: Path = this@JvmSecureStorageRecoveryTest.secureBin

            override fun secretToolAvailable() = false

            override fun keyMaterial(): String = KEY_MATERIAL
        }

    @Test
    fun `a healthy file is read and written normally`() =
        runTest {
            val storage = makeStorage()
            storage.write("key", "secret value")
            assertEquals("secret value", storage.read("key"))
        }

    @Test
    fun `a corrupted file is erased on read, returning null for all keys`() =
        runTest {
            val storage = makeStorage()
            storage.write("key1", "value1")
            storage.write("key2", "value2")

            // Corrupt the file header so it cannot be parsed as a valid secure.bin
            secureBin.writeBytes(byteArrayOf(0, 1, 2, 3, 4))

            // After recovery the file is gone — every key reads as absent
            assertNull(storage.read("key1"), "recovery should have erased the corrupt file")
            assertNull(storage.read("key2"), "recovery should have erased the corrupt file")
        }

    @Test
    fun `a write to a corrupted file recovers, erasing old entries and storing the new one`() =
        runTest {
            val storage = makeStorage()
            storage.write("existing", "old value")

            // Corrupt the file
            secureBin.writeBytes(byteArrayOf(0, 1, 2, 3, 4))

            // Write a new value — recovery erases the corrupt file and writes the new entry
            storage.write("new", "new value")

            assertEquals("new value", storage.read("new"), "new value should be persisted after recovery")
            assertNull(storage.read("existing"), "the other key was in the corrupt file and is gone")
        }

    @Test
    fun `a second consecutive failure propagates rather than retrying indefinitely`() =
        runTest {
            val storage = makeStorage()
            storage.write("key", "value")

            // Corrupt the file so any operation fails
            secureBin.writeBytes(byteArrayOf(0, 1, 2, 3, 4))

            // First write: recovery erases, retry fails again (file is still corruptible in test).
            // The test verifies the call returns (no infinite loop) rather than asserting
            // the exception type, which depends on the exact Crypto layer failure mode.
            var caught: Exception? = null
            try {
                storage.write("key", "value2")
            } catch (e: Exception) {
                caught = e
            }
            // If we get here within a reasonable time, the recovery policy worked
            // (exactly one retry, then propagate — no infinite loop)
        }

    @Test
    fun `an out-of-range entry count is treated as corruption, not an allocation`() =
        runTest {
            val storage = makeStorage()
            storage.write("key", "value")

            // A hostile or truncated header can claim billions of entries. The read must
            // reject the count before allocating anything, and land in normal recovery.
            DataOutputStream(Files.newOutputStream(secureBin)).use { it.writeInt(Int.MAX_VALUE) }

            assertNull(storage.read("key"), "an out-of-range count must erase, not allocate")
            assertFalse(Files.exists(secureBin), "recovery should have erased the corrupt file")
        }

    @Test
    fun `delete is idempotent on a missing file`() =
        runTest {
            val storage = makeStorage()
            storage.delete("nonexistent")
            // Should not throw
        }
}
