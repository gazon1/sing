package com.singularity.todo.core.security

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The material the store derives from — pinned, so the store is the test's own
 * and nothing outside this test can change the key under it.
 */
private const val MATERIAL = "jvm-secure-storage-format-test"

/**
 * The fallback file's format: what it says about itself, and what happens to a
 * file that was written before it said anything.
 *
 * ## What is at stake
 *
 * The file holds the secrets the settings screens write — the API key, the
 * refresh token — encrypted under one key. That key used to be derived with a
 * salt that was the same bytes on every machine, and every entry was encrypted
 * under it directly, so one table of derived keys answered for every install in
 * the world and one entry's key opened every entry.
 *
 * The file now says how it was written: the version, the derivation, the round
 * count and a salt of its own. And the entries are separated: each one is under
 * a key of its own.
 *
 * The other half of the change is the risk it carries. A file written by an
 * older build holds secrets the user still has — an API key they paid for — and
 * a change of format that cannot read those files is a change that makes the
 * user sign in again. So the old file is read with the old key, and it is
 * written again in the new format with its secrets intact.
 */
@Tag("fast")
class JvmSecureStorageFormatTest {
    @TempDir
    lateinit var tempDir: Path

    private val secureBin: Path get() = tempDir.resolve("secure.bin")

    /** A store with no keyring: its file holds the secret and derives its own key. */
    private fun makeStorage(
        directory: Path = tempDir,
        file: Path = secureBin,
    ): JvmSecureStorage =
        object : JvmSecureStorage(storageDirectory = directory) {
            override val fallbackFile: Path = file

            override fun secretToolAvailable() = false

            override fun keyMaterial(): String = MATERIAL
        }

    /**
     * A file written the way the store wrote files before the version: the
     * fixed salt, the round count that was in the code, and every entry under
     * the master key itself.
     */
    private fun writeLegacyFile(entries: Map<String, String>) {
        val master =
            SecretKeySpec(
                javax.crypto
                    .SecretKeyFactory
                    .getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(
                        PBEKeySpec(
                            MATERIAL.toCharArray(),
                            "singularity-v1".toByteArray(),
                            100_000,
                            256,
                        ),
                    ).encoded,
                "AES",
            )
        DataOutputStream(Files.newOutputStream(secureBin)).use { dos ->
            dos.writeInt(0x53494E47) // "SING"
            dos.writeInt(1) // the version that is no longer written
            dos.writeInt(entries.size)
            for ((name, value) in entries) {
                val iv = ByteArray(12)
                java.security.SecureRandom().nextBytes(iv)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, master, GCMParameterSpec(128, iv))
                val ciphertext = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
                dos.writeUTF(name)
                dos.writeInt(iv.size)
                dos.write(iv)
                dos.writeInt(ciphertext.size)
                dos.write(ciphertext)
            }
        }
    }

    /**
     * The salt and the round count the file says it was written with.
     *
     * The header is read the way the store reads it, so the test and the store
     * cannot drift apart without the test failing.
     */
    private fun readHeaderSalt(): Pair<Int, ByteArray> {
        DataInputStream(Files.newInputStream(secureBin)).use { dis ->
            assertEquals(0x53494E47, dis.readInt(), "the file starts with its magic")
            assertEquals(2, dis.readInt(), "the file says which version wrote it")
            val kdf = dis.readInt()
            assertEquals(2, kdf, "the file says how its key was derived")
            val iterations = dis.readInt()
            val saltLength = dis.readInt()
            val salt = ByteArray(saltLength)
            dis.readFully(salt)
            return iterations to salt
        }
    }

    /**
     * A file written before the version is still read.
     *
     * The user's API key is in that file. A change of format that cannot read
     * it is a change that makes the user sign in again and paste the key once
     * more, and the reason is never shown to anybody.
     */
    @Test
    fun `a file written before the version is still read`() =
        runTest {
            writeLegacyFile(mapOf("api_key" to "the secret from before"))

            assertEquals(
                "the secret from before",
                makeStorage().read("api_key"),
                "the store could not read a file it had written itself",
            )
        }

    /**
     * A file written before the version keeps its secrets when it is written
     * again.
     *
     * The migration is not a rewrite of one key: the store reads every entry
     * with the key they were written with and writes them again under their own
     * keys. An entry the migration forgets is a secret the user loses.
     */
    @Test
    fun `a file written before the version keeps every entry when it is written again`() =
        runTest {
            writeLegacyFile(mapOf("api_key" to "the secret from before", "refresh" to "the other secret"))
            val storage = makeStorage()

            storage.write("new_key", "the new secret")

            assertEquals("the secret from before", storage.read("api_key"))
            assertEquals("the other secret", storage.read("refresh"))
            assertEquals("the new secret", storage.read("new_key"))
        }

    /**
     * The file says how it was written, and the salt is its own.
     *
     * A salt that is the same on every machine is a salt that buys nothing: the
     * table of derived keys is paid once for the world. Two stores of the same
     * material — two copies of the same directory — must not derive the same
     * key, and the only way to say that is for the salt to be in the file and to
     * differ.
     */
    @Test
    fun `two stores of the same material do not derive the same key`() =
        runTest {
            val other = tempDir.resolve("other-store")
            Files.createDirectories(other)

            makeStorage().write("key", "secret")
            makeStorage(directory = other, file = other.resolve("secure.bin")).write("key", "secret")

            val salt = readHeaderSalt().second
            val otherSalt =
                DataInputStream(Files.newInputStream(other.resolve("secure.bin"))).use { dis ->
                    dis.readInt()
                    dis.readInt()
                    dis.readInt()
                    dis.readInt()
                    val length = dis.readInt()
                    ByteArray(length).also { dis.readFully(it) }
                }

            assertTrue(
                !salt.contentEquals(otherSalt),
                "two stores derived the same key: the salt is not theirs",
            )
        }

    /**
     * One entry's key does not open another entry.
     *
     * Every entry used to be encrypted under the master key itself, so the key
     * of one entry was the key of all of them. The entries are separated now:
     * the key of an entry is derived from the master key under a label that
     * names the entry, and the label of one entry does not open another.
     */
    @Test
    fun `the key of one entry does not open another entry`() =
        runTest {
            val storage = makeStorage()
            storage.write("api_key", "the secret")
            storage.write("refresh", "the other secret")

            val (iterations, salt) = readHeaderSalt()
            val master = SecureStoreCrypto.deriveKey(MATERIAL, salt, iterations)
            val apiKey = SecureStoreCrypto.entryKey(master, "api_key")
            val refreshKey = SecureStoreCrypto.entryKey(master, "refresh")

            val apiCiphertext = ciphertextOf("api_key")
            assertNotNull(
                SecureStoreCrypto.decrypt(apiKey, ivOf("api_key"), apiCiphertext),
                "the entry cannot be read with its own key",
            )
            assertNull(
                SecureStoreCrypto.decrypt(refreshKey, ivOf("api_key"), apiCiphertext),
                "the key of another entry opened this one",
            )
        }

    /** The nonce and the ciphertext the file holds for [name]. */
    private fun ivOf(name: String): ByteArray {
        val (_, iv, _) = entryOf(name)
        return iv
    }

    private fun ciphertextOf(name: String): ByteArray {
        val (_, _, ciphertext) = entryOf(name)
        return ciphertext
    }

    private fun entryOf(name: String): Triple<String, ByteArray, ByteArray> {
        DataInputStream(Files.newInputStream(secureBin)).use { dis ->
            dis.readInt()
            dis.readInt()
            dis.readInt()
            dis.readInt()
            val saltLength = dis.readInt()
            dis.readFully(ByteArray(saltLength))
            val count = dis.readInt()
            repeat(count) {
                val entryName = dis.readUTF()
                val ivLength = dis.readInt()
                val iv = ByteArray(ivLength)
                dis.readFully(iv)
                val ciphertextLength = dis.readInt()
                val ciphertext = ByteArray(ciphertextLength)
                dis.readFully(ciphertext)
                if (entryName == name) return Triple(entryName, iv, ciphertext)
            }
        }
        throw AssertionError("the file holds no entry named $name")
    }
}
