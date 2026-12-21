package com.singularity.todo.core.security

import com.singularity.todo.core.error.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * JVM implementation of [SecureStoragePort].
 *
 * Strategy:
 *  1. On Linux: try `secret-tool` (libsecret/GNOME Keyring) first.
 *  2. On all JVM platforms: fall back to an AES-GCM encrypted file
 *     at `<storageDirectory>/.config/singularity/secure.bin`.
 *
 * The AES-GCM fallback derives a key from the storage directory via PBKDF2 — no external deps.
 */
@Suppress("TooManyFunctions")
open class JvmSecureStorage(
    /**
     * The directory the fallback store is rooted at:
     * `<storageDirectory>/.config/singularity/secure.bin`.
     *
     * The path is an argument, not something the store looks up: `user.home` is a
     * process-global system property, so a store that resolved it inside its own
     * constructor could only ever be pointed at ONE directory for the whole JVM. Two
     * tests that each wanted their own store would race for that one property, and
     * the loser read a file the winner had just encrypted under a different key — a
     * corruption that was not there.
     *
     * The composition root decides the directory and hands it over: production passes
     * the user's home, a test passes a temporary directory. The store therefore knows
     * where it writes, and two stores in one JVM never share a directory.
     */
    private val storageDirectory: Path,
) : SecureStoragePort {
    /** Open so test subclasses can direct the fallback file to a test-specific path. */
    protected open val fallbackFile: Path by lazy {
        val dir = storageDirectory.resolve(".config").resolve("singularity")
        Files.createDirectories(dir)
        dir.toFile().setReadable(false, false)
        dir.toFile().setWritable(false, false)
        dir.toFile().setExecutable(false, false)
        dir.toFile().setReadable(true, true)
        dir.toFile().setWritable(true, true)
        dir.toFile().setExecutable(true, true)
        dir.resolve("secure.bin")
    }

    /**
     * Where the encrypted fallback store lives, without reading or writing a secret.
     *
     * Exposed so the isolation test can prove the path is under the root the graph was
     * given. It cannot prove that by writing a value: on a host with a working keyring
     * the write goes to the developer's real libsecret and no file appears at all.
     */
    internal val fallbackPath: Path get() = fallbackFile

    // ─── SecureStoragePort ────────────────────────────────────────────────────

    override suspend fun read(key: String): String? =
        withContext(Dispatchers.IO) {
            secretToolRead(key) ?: fallbackReadWithRecovery(key)
        }

    /**
     * Writes the secret to the keyring, and keeps the file from disagreeing.
     *
     * The keyring and the fallback file are one store with two doors, and a
     * read that finds nothing in the keyring goes to the file. So a file that
     * still holds the value from **before** the keyring took the secret answers
     * with an old credential — an old API key, an old refresh token — with no
     * error anywhere. When the keyring accepts the value, the file's copy of it
     * is dropped: the two stores then hold the same thing, or the file holds
     * nothing for that key at all.
     */
    override suspend fun write(
        key: String,
        value: String,
    ) = withContext(Dispatchers.IO) {
        if (secretToolWrite(key, value)) {
            // The file's copy of the key is dropped, best effort: the write that
            // reached the keyring stands either way, and a file that cannot be
            // parsed is left exactly as it is — it holds nothing this key could
            // be read from.
            runCatchingCancellable { fallbackDelete(key) }
            Unit
        } else {
            fallbackWriteWithRecovery(key, value)
        }
    }

    override suspend fun delete(key: String) =
        withContext(Dispatchers.IO) {
            secretToolDelete(key)
            fallbackDelete(key)
        }

    override fun isHardwareBacked(): Boolean = IS_LINUX && secretToolAvailable()

    // ─── libsecret via secret-tool CLI ───────────────────────────────────────
    //
    // Every call goes through `Subprocess`, which drains the child's output before
    // waiting. Two of these methods used to `waitFor()` with no drain at all, which
    // deadlocks as soon as the child writes more than a pipe buffer — a hang that would
    // only appear on a machine where `secret-tool` was unusually chatty, and so would be
    // very hard to reproduce.

    /** Open so test subclasses can force the fallback path. */
    private val keyring: com.github.javakeyring.Keyring? by lazy {
        try {
            com.github.javakeyring.Keyring
                .create()
        } catch (_: com.github.javakeyring.BackendNotSupportedException) {
            null
        }
    }

    protected open fun secretToolAvailable(): Boolean = keyring != null

    protected open fun secretToolRead(key: String): String? {
        val kr = keyring ?: return null
        return try {
            // The value the keyring holds, as it is. It used to be trimmed and
            // an empty one was reported as absent: a secret with surrounding
            // whitespace came back without it, and a secret that was the empty
            // string came back as `null` — which the port says means "there is
            // no such key". The fallback file returns its value verbatim, so the
            // same key answered with two different values depending on which
            // backend had it.
            kr.getPassword(SERVICE_NAME, key)
        } catch (_: com.github.javakeyring.PasswordAccessException) {
            null
        }
    }

    protected open fun secretToolWrite(
        key: String,
        value: String,
    ): Boolean {
        val kr = keyring ?: return false
        return try {
            kr.setPassword(SERVICE_NAME, key, value)
            true
        } catch (_: com.github.javakeyring.PasswordAccessException) {
            false
        }
    }

    protected open fun secretToolDelete(key: String) {
        val kr = keyring ?: return
        try {
            kr.deletePassword(SERVICE_NAME, key)
        } catch (_: com.github.javakeyring.PasswordAccessException) {
            // ignore
        }
    }

    // ─── AES-GCM file fallback ───────────────────────────────────────────────

    private val rng = SecureRandom()

    private val keyLock = Any()

    /** Overridable so tests can isolate their keyring entries. */
    protected open val fallbackKeyName: String = "__singularity_fallback_aes_key__"

    private fun deriveKey(): SecretKeySpec {
        if (!secretToolAvailable()) {
            // Last resort: no keyring. Weak derivation retained for hosts/tests
            // without a keyring; data loss acceptable on rotation.
            return legacyDerivedKey()
        }
        synchronized(keyLock) {
            // The key is base64, so it is never blank: a blank value is not a
            // key, it is an absent one.
            val stored = secretToolRead(fallbackKeyName)?.takeIf { it.isNotBlank() }
            if (stored != null) {
                return try {
                    // The MIME decoder skips the whitespace a keyring may have
                    // wrapped the value in. The plain decoder would refuse it and
                    // the key would be regenerated, which orphans every entry in
                    // the fallback file.
                    SecretKeySpec(
                        java.util.Base64
                            .getMimeDecoder()
                            .decode(stored),
                        "AES",
                    )
                } catch (_: IllegalArgumentException) {
                    null
                } ?: regenerateKey()
            }
            return regenerateKey()
        }
    }

    private fun legacyDerivedKey(): SecretKeySpec {
        val factory = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec =
            javax.crypto.spec.PBEKeySpec(
                keyMaterial().toCharArray(),
                "singularity-v1".toByteArray(),
                100_000,
                256,
            )
        val key = factory.generateSecret(spec)
        return javax.crypto.spec.SecretKeySpec(key.encoded, "AES")
    }

    /**
     * The material the fallback key is derived from.
     *
     * The default is the storage directory this store was given — the same material in
     * production, where the directory IS the user's home, and a private one per store
     * everywhere else. It is a seam for one reason: the key must follow the store, and
     * a key derived from a process-global property follows whichever test changed that
     * property last. A write and the read that follows it would then derive two
     * different keys, the read could not decrypt what the write encrypted, and the
     * store would report corruption where there is none. A test that owns its store
     * owns its key material.
     */
    protected open fun keyMaterial(): String = storageDirectory.toAbsolutePath().toString()

    private fun regenerateKey(): SecretKeySpec {
        val bytes = ByteArray(32)
        rng.nextBytes(bytes)
        val encoded =
            java.util.Base64
                .getEncoder()
                .encodeToString(bytes)
        if (!secretToolWrite(fallbackKeyName, encoded)) {
            throw IllegalStateException("could not persist fallback AES key")
        }
        return SecretKeySpec(bytes, "AES")
    }

    /** Invalidates the fallback key and its file; next use regenerates. */
    fun rotateFallbackKey() {
        secretToolDelete(fallbackKeyName)
        Files.deleteIfExists(fallbackFile)
    }

    /**
     * Reads [key] from [fallbackFile], recovering from a corrupted file by erasing it once.
     *
     * The `secure.bin` file stores all keys. If the file is corrupted — wrong MAC, truncated
     * header, unrecognised format — the whole file is unreadable and the correct response
     * is to treat every key as absent and let the next write start fresh. This is the same
     * policy as Android's [SecureStoreRecovery]: one erase-and-retry, then propagate.
     *
     * The erase destroys all keys in the file, not just the one that failed to read. This
     * is the right trade-off for the fallback: it is used when libsecret is unavailable, and
     * a JVM desktop install that cannot use the system keyring has no other durable credential
     * store worth recovering.
     *
     * A second failure is not a stale-ciphertext problem and is not retried.
     */
    private fun fallbackReadWithRecovery(key: String): String? =
        SecureStoreRecovery.openOrErase(
            open = { fallbackRead(key) },
            erase = { Files.deleteIfExists(fallbackFile) },
        )

    private fun fallbackRead(key: String): String? {
        if (!Files.exists(fallbackFile)) return null
        return DataInputStream(Files.newInputStream(fallbackFile)).use { dis ->
            val first = dis.readInt()
            val count =
                if (first == MAGIC) {
                    val version = dis.readInt()
                    require(version == FORMAT_VERSION) { "unsupported format version: $version" }
                    dis.readInt()
                } else {
                    first
                }
            require(count in 0..MAX_ENTRIES) { "entry count out of range: $count" }
            repeat(count) {
                val k = dis.readUTF()
                val ivLen = dis.readInt()
                require(ivLen in 0..MAX_IV_BYTES) { "iv length out of range: $ivLen" }
                val iv = ByteArray(ivLen)
                dis.readFully(iv)
                val ctLen = dis.readInt()
                require(ctLen in 0..MAX_CT_BYTES) { "ciphertext length out of range: $ctLen" }
                val ct = ByteArray(ctLen)
                dis.readFully(ct)
                if (k == key) {
                    val cipher = Cipher.getInstance(AES_TRANSFORM)
                    cipher.init(Cipher.DECRYPT_MODE, deriveKey(), GCMParameterSpec(TAG_BITS, iv))
                    return String(cipher.doFinal(ct), Charsets.UTF_8)
                }
            }
            null
        }
    }

    /**
     * Writes [key]=[value] to [fallbackFile], recovering from a corrupted file by erasing it once.
     *
     * A write that cannot complete leaves the file in an indeterminate state — partially written
     * entries, wrong count, corrupted MAC — so a write failure is treated the same as a read
     * failure: erase and retry once. The retry appends the new key to an empty store, which
     * means any other keys that were in the file are lost. This is unavoidable for a file that
     * cannot be read: recovery requires starting over.
     *
     * A second failure propagates with the first attached as suppressed.
     */
    private fun fallbackWriteWithRecovery(
        key: String,
        value: String,
    ) = SecureStoreRecovery.openOrErase(
        open = { fallbackWrite(key, value) },
        erase = { Files.deleteIfExists(fallbackFile) },
    )

    private fun fallbackWrite(
        key: String,
        value: String,
    ) {
        val entries = mutableMapOf<String, Pair<ByteArray, ByteArray>>() // iv to ct
        if (Files.exists(fallbackFile)) {
            DataInputStream(Files.newInputStream(fallbackFile)).use { dis ->
                val first = dis.readInt()
                val count =
                    if (first == MAGIC) {
                        val version = dis.readInt()
                        require(version == FORMAT_VERSION) { "unsupported format version: $version" }
                        dis.readInt()
                    } else {
                        first
                    }
                require(count in 0..MAX_ENTRIES) { "entry count out of range: $count" }
                repeat(count) {
                    val k = dis.readUTF()
                    val ivLen = dis.readInt()
                    require(ivLen in 0..MAX_IV_BYTES) { "iv length out of range: $ivLen" }
                    val iv = ByteArray(ivLen)
                    dis.readFully(iv)
                    val ctLen = dis.readInt()
                    require(ctLen in 0..MAX_CT_BYTES) { "ciphertext length out of range: $ctLen" }
                    val ct = ByteArray(ctLen)
                    dis.readFully(ct)
                    if (k != key) entries[k] = iv to ct
                }
            }
        }
        val iv = ByteArray(12)
        rng.nextBytes(iv)
        val cipher = Cipher.getInstance(AES_TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(), GCMParameterSpec(TAG_BITS, iv))
        val ct = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        // The read side bounds a ciphertext length; a value that exceeds it would write
        // successfully and then make every key unreadable, so refuse it here instead.
        require(ct.size <= MAX_CT_BYTES) { "value too large for the fallback store: ${ct.size} bytes" }
        entries[key] = iv to ct

        DataOutputStream(Files.newOutputStream(fallbackFile)).use { dos ->
            dos.writeInt(MAGIC)
            dos.writeInt(FORMAT_VERSION)
            dos.writeInt(entries.size)
            for ((k, pair) in entries) {
                val (iv2, ct2) = pair
                dos.writeUTF(k)
                dos.writeInt(iv2.size)
                dos.write(iv2)
                dos.writeInt(ct2.size)
                dos.write(ct2)
            }
        }
        fallbackFile.toFile().setReadable(false, false)
        fallbackFile.toFile().setWritable(false, false)
        fallbackFile.toFile().setReadable(true, true)
        fallbackFile.toFile().setWritable(true, true)
    }

    private fun fallbackDelete(key: String) {
        if (!Files.exists(fallbackFile)) return
        val entries = mutableMapOf<String, Pair<ByteArray, ByteArray>>()
        val parsed =
            runCatching {
                DataInputStream(Files.newInputStream(fallbackFile)).use { dis ->
                    val first = dis.readInt()
                    val count =
                        if (first == MAGIC) {
                            val version = dis.readInt()
                            require(version == FORMAT_VERSION) { "unsupported format version: $version" }
                            dis.readInt()
                        } else {
                            first
                        }
                    require(count in 0..MAX_ENTRIES) { "entry count out of range: $count" }
                    repeat(count) {
                        val k = dis.readUTF()
                        val ivLen = dis.readInt()
                        require(ivLen in 0..MAX_IV_BYTES) { "iv length out of range: $ivLen" }
                        val iv = ByteArray(ivLen)
                        dis.readFully(iv)
                        val ctLen = dis.readInt()
                        require(ctLen in 0..MAX_CT_BYTES) { "ciphertext length out of range: $ctLen" }
                        val ct = ByteArray(ctLen)
                        dis.readFully(ct)
                        if (k != key) entries[k] = iv to ct
                    }
                }
            }.isSuccess
        // A file that cannot be parsed is left exactly as it is. Rewriting it from a partial
        // parse would launder a truncated file into a valid shorter one, silently dropping
        // every entry after the break point.
        if (!parsed) return
        DataOutputStream(Files.newOutputStream(fallbackFile)).use { dos ->
            dos.writeInt(MAGIC)
            dos.writeInt(FORMAT_VERSION)
            dos.writeInt(entries.size)
            for ((k, pair) in entries) {
                val (iv2, ct2) = pair
                dos.writeUTF(k)
                dos.writeInt(iv2.size)
                dos.write(iv2)
                dos.writeInt(ct2.size)
                dos.write(ct2)
            }
        }
        fallbackFile.toFile().setReadable(false, false)
        fallbackFile.toFile().setWritable(false, false)
        fallbackFile.toFile().setReadable(true, true)
        fallbackFile.toFile().setWritable(true, true)
    }

    private companion object {
        private const val SERVICE_NAME = "singularity"
        private const val MAGIC = 0x53494E47 // "SING"
        private const val FORMAT_VERSION = 1
        private val IS_LINUX =
            System
                .getProperty("os.name", "")
                .lowercase()
                .contains("linux")
        private const val AES_TRANSFORM = "AES/GCM/NoPadding"
        private const val TAG_BITS = 128

        // Bounds for the fallback file's untrusted lengths. A corrupted or hostile file must
        // not be able to drive an allocation; exceeding these is treated as corruption, which
        // read/write turn into a single erase-and-retry and delete leaves alone.
        private const val MAX_ENTRIES = 1024
        private const val MAX_IV_BYTES = 16
        private const val MAX_CT_BYTES = 64 * 1024
    }
}
