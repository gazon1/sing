package com.singularity.todo.core.security

import com.singularity.todo.core.error.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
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

    /**
     * The master key the file's entries are derived from.
     *
     * The file says how its key was obtained: a store with a keyring keeps the
     * random key the keyring holds, and a store without one derives its key from
     * the material with the salt and the round count the file carries.
     *
     * @return null when the file names a derivation this build does not have.
     */
    private fun masterKey(header: Header): SecretKeySpec? =
        when (header.kdfId) {
            KDF_KEYRING -> keyringMasterKey()
            KDF_PBKDF2 -> SecureStoreCrypto.deriveKey(keyMaterial(), header.salt, header.iterations)
            else -> null
        }

    /**
     * The master keys a file written before the version may have been written with.
     *
     * Two: the random key the keyring holds, and the derivation the old code
     * used — the fixed salt and the round count that was in the code. A file from
     * that time does not say which of the two it was written with, so both are
     * tried and the one that fits is the one that was used.
     */
    private fun legacyMasterKeys(): List<SecretKeySpec> =
        listOfNotNull(
            keyringMasterKeyOrNull(),
            SecureStoreCrypto.deriveKey(
                keyMaterial(),
                SecureStoreCrypto.LEGACY_SALT.toByteArray(),
                SecureStoreCrypto.LEGACY_ITERATIONS,
            ),
        )

    /**
     * The key the keyring holds, or a fresh one when it holds none.
     *
     * A store with a keyring has no password to derive from, so the keyring
     * holds the key itself. A keyring that has lost it leaves the file
     * unreadable whatever this returns — and a store that has never been used
     * has no key to read with, so a fresh one is generated and kept.
     */
    private fun keyringMasterKey(): SecretKeySpec =
        synchronized(keyLock) {
            keyringMasterKeyOrNullLocked() ?: regenerateKey()
        }

    /** The key the keyring holds, or null when it holds none. */
    private fun keyringMasterKeyOrNull(): SecretKeySpec? = synchronized(keyLock) { keyringMasterKeyOrNullLocked() }

    private fun keyringMasterKeyOrNullLocked(): SecretKeySpec? {
        val stored = secretToolRead(fallbackKeyName)?.takeIf { it.isNotBlank() } ?: return null
        return try {
            // The MIME decoder skips the whitespace a keyring may have wrapped
            // the value in. The plain decoder would refuse it and the key would
            // be regenerated, which orphans every entry in the fallback file.
            val decoded =
                java.util.Base64
                    .getMimeDecoder()
                    .decode(stored)
            if (decoded.size != SecureStoreCrypto.KEY_BITS / 8) {
                null
            } else {
                SecretKeySpec(decoded, "AES")
            }
        } catch (_: IllegalArgumentException) {
            null
        }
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

    /**
     * Reads [key] from the fallback file.
     *
     * The file says how it was written, so it is read the way it was written: a
     * file written before the version did is read with the key that was used
     * then, and a file written now is read with the key its own header names.
     */
    private fun fallbackRead(key: String): String? {
        if (!Files.exists(fallbackFile)) return null
        return DataInputStream(Files.newInputStream(fallbackFile)).use { dis ->
            val header = readHeader(dis)
            var match: Entry? = null
            readEntries(dis, header.count) { entry ->
                if (match == null && entry.name == key) {
                    match = entry
                }
            }
            val entry = match ?: return null
            val plain =
                decryptEntry(header, entry)
                    ?: error("the fallback entry could not be decrypted: $key")
            String(plain, Charsets.UTF_8)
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

    /**
     * Writes [key]=[value] to the fallback file.
     *
     * The file is written in the version that is current: the header says which
     * derivation the entries under it were written with, the salt is the one the
     * file already had — or a new one when the file had none — and every entry
     * is encrypted under its own key.
     *
     * A file written before the version did is migrated: its entries are read
     * with the key they were written with and written again under their own
     * keys, so a store that has been in use keeps its secrets while the file
     * moves to a format that says how it was written.
     */
    private fun fallbackWrite(
        key: String,
        value: String,
    ) {
        val existing = readExisting()
        val header = existing?.header?.takeIf { it.version >= VERSION } ?: newHeader()
        val master =
            masterKey(header)
                ?: error("the fallback key could not be derived")
        val entries = mutableListOf<Entry>()
        if (existing != null) {
            if (existing.header.version >= VERSION) {
                // The entries that are not being written are already under their
                // own keys: they are carried over as they are.
                entries += existing.entries.filter { it.name != key }
            } else {
                for (entry in existing.entries) {
                    if (entry.name == key) continue
                    val plain =
                        decryptEntry(existing.header, entry)
                            ?: error("the fallback entry could not be decrypted: ${entry.name}")
                    entries += encryptEntry(master, entry.name, plain)
                }
            }
        }
        entries += encryptEntry(master, key, value.toByteArray(Charsets.UTF_8))
        require(entries.size <= MAX_ENTRIES) { "the fallback store holds too many entries: ${entries.size}" }
        writeFile(header, entries)
    }

    /** One entry, encrypted under the key that belongs to it alone. */
    private fun encryptEntry(
        master: SecretKeySpec,
        name: String,
        plaintext: ByteArray,
    ): Entry {
        val iv = ByteArray(SecureStoreCrypto.NONCE_BYTES)
        rng.nextBytes(iv)
        val ciphertext =
            SecureStoreCrypto.encrypt(
                SecureStoreCrypto.entryKey(master, name),
                plaintext,
                iv,
            )
        // The read side bounds a ciphertext length; a value that exceeds it would
        // write successfully and then make every key unreadable, so refuse it
        // here instead.
        require(ciphertext.size <= MAX_CT_BYTES) { "value too large for the fallback store: ${ciphertext.size} bytes" }
        return Entry(name, iv, ciphertext)
    }

    /**
     * Removes [key] from the fallback file.
     *
     * A file that cannot be parsed is left exactly as it is: rewriting a file
     * from a partial parse would launder a truncated file into a valid shorter
     * one, silently dropping every entry after the break point.
     */
    private fun fallbackDelete(key: String) {
        if (!Files.exists(fallbackFile)) return
        val existing = runCatching { readExisting() }.getOrNull() ?: return
        val kept = existing.entries.filter { it.name != key }
        if (kept.size == existing.entries.size) return
        if (existing.header.version >= VERSION) {
            writeFile(existing.header, kept)
        } else {
            // A file written before the version keeps its shape: the entries it
            // still holds are already encrypted under the key they were written
            // with, and rewriting them under the new keys would mean reading them
            // first with a key the file does not name.
            writeLegacyFile(kept)
        }
    }

    /**
     * What the file says about itself.
     *
     * @param version the format the file was written with.
     * @param kdfId how the master key was obtained: from the keyring, or derived
     *   from the material with the salt and the round count below.
     * @param iterations how many times the derivation was repeated.
     * @param salt the salt the derivation used.
     * @param count how many entries the file holds.
     */
    private class Header(val version: Int, val kdfId: Int, val iterations: Int, val salt: ByteArray, val count: Int)

    /** One entry of the file: the name, the nonce and the ciphertext. */
    private class Entry(val name: String, val iv: ByteArray, val ciphertext: ByteArray)

    /** The file as it is: the header it carries and the entries it holds. */
    private class Existing(val header: Header, val entries: List<Entry>)

    /**
     * Reads the header of the file.
     *
     * Three shapes are accepted: the header this version writes, the header the
     * version before it wrote, and a file with no header at all — the oldest
     * shape, whose first int is the entry count.
     */
    private fun readHeader(dis: DataInputStream): Header {
        val first = dis.readInt()
        if (first != MAGIC) {
            return Header(
                LEGACY_VERSION,
                KDF_LEGACY,
                SecureStoreCrypto.LEGACY_ITERATIONS,
                SecureStoreCrypto.LEGACY_SALT.toByteArray(),
                first,
            )
        }
        val version = dis.readInt()
        require(version == LEGACY_VERSION || version == VERSION) { "unsupported format version: $version" }
        if (version == LEGACY_VERSION) {
            return Header(
                LEGACY_VERSION,
                KDF_LEGACY,
                SecureStoreCrypto.LEGACY_ITERATIONS,
                SecureStoreCrypto.LEGACY_SALT.toByteArray(),
                dis.readInt(),
            )
        }
        val kdfId = dis.readInt()
        require(kdfId == KDF_KEYRING || kdfId == KDF_PBKDF2) { "unsupported key derivation: $kdfId" }
        val iterations = dis.readInt()
        require(iterations in 1..MAX_ITERATIONS) { "iteration count out of range: $iterations" }
        val saltLength = dis.readInt()
        require(saltLength in 0..MAX_SALT_BYTES) { "salt length out of range: $saltLength" }
        val salt = ByteArray(saltLength)
        dis.readFully(salt)
        return Header(VERSION, kdfId, iterations, salt, dis.readInt())
    }

    /**
     * Reads the entries of the file.
     *
     * Every length the file states is bounded before anything is allocated: a
     * corrupted or hostile file must not be able to drive an allocation, and a
     * length out of range is corruption, which the callers turn into an
     * erase-and-retry.
     */
    private fun readEntries(
        dis: DataInputStream,
        count: Int,
        body: (Entry) -> Unit,
    ) {
        require(count in 0..MAX_ENTRIES) { "entry count out of range: $count" }
        repeat(count) {
            val name = dis.readUTF()
            val ivLength = dis.readInt()
            require(ivLength in 0..MAX_IV_BYTES) { "iv length out of range: $ivLength" }
            val iv = ByteArray(ivLength)
            dis.readFully(iv)
            val ciphertextLength = dis.readInt()
            require(ciphertextLength in 0..MAX_CT_BYTES) { "ciphertext length out of range: $ciphertextLength" }
            val ciphertext = ByteArray(ciphertextLength)
            dis.readFully(ciphertext)
            body(Entry(name, iv, ciphertext))
        }
    }

    /**
     * Decrypts one entry with the key the file was written with.
     *
     * A file written before the version did not say which key it was written
     * with, so every key that could have been used is tried and the one that
     * fits is the one that was used. A file written now names its derivation, and
     * the entry's own key is derived from it.
     *
     * @return null when no key of the file fits the entry.
     */
    private fun decryptEntry(
        header: Header,
        entry: Entry,
    ): ByteArray? {
        val separated = header.version >= VERSION
        val masters = if (separated) listOfNotNull(masterKey(header)) else legacyMasterKeys()
        for (master in masters) {
            val key = if (separated) SecureStoreCrypto.entryKey(master, entry.name) else master
            val plain = SecureStoreCrypto.decrypt(key, entry.iv, entry.ciphertext)
            if (plain != null) return plain
        }
        return null
    }

    /** The file as it is, or null when there is none. */
    private fun readExisting(): Existing? {
        if (!Files.exists(fallbackFile)) return null
        return DataInputStream(Files.newInputStream(fallbackFile)).use { dis ->
            val header = readHeader(dis)
            val entries = mutableListOf<Entry>()
            readEntries(dis, header.count) { entry -> entries += entry }
            Existing(header, entries)
        }
    }

    /**
     * The header of a file written from now on.
     *
     * The derivation follows the machine: a store with a keyring keeps the
     * random key the keyring holds, and a store without one derives its key
     * from the material with a salt that is random for this file — so two
     * stores do not derive the same key, and a table of derived keys does not
     * answer for every install in the world.
     */
    private fun newHeader(): Header {
        val kdfId = if (secretToolAvailable()) KDF_KEYRING else KDF_PBKDF2
        val salt =
            if (kdfId == KDF_PBKDF2) {
                ByteArray(SecureStoreCrypto.SALT_BYTES).also { rng.nextBytes(it) }
            } else {
                ByteArray(0)
            }
        return Header(VERSION, kdfId, SecureStoreCrypto.ITERATIONS, salt, 0)
    }

    /** Writes the file in the current version. */
    private fun writeFile(
        header: Header,
        entries: List<Entry>,
    ) {
        DataOutputStream(Files.newOutputStream(fallbackFile)).use { dos ->
            dos.writeInt(MAGIC)
            dos.writeInt(VERSION)
            dos.writeInt(header.kdfId)
            dos.writeInt(header.iterations)
            dos.writeInt(header.salt.size)
            dos.write(header.salt)
            dos.writeInt(entries.size)
            for (entry in entries) {
                dos.writeUTF(entry.name)
                dos.writeInt(entry.iv.size)
                dos.write(entry.iv)
                dos.writeInt(entry.ciphertext.size)
                dos.write(entry.ciphertext)
            }
        }
        restrictPermissions()
    }

    /** Writes the file in the version the files written before it used. */
    private fun writeLegacyFile(entries: List<Entry>) {
        DataOutputStream(Files.newOutputStream(fallbackFile)).use { dos ->
            dos.writeInt(MAGIC)
            dos.writeInt(LEGACY_VERSION)
            dos.writeInt(entries.size)
            for (entry in entries) {
                dos.writeUTF(entry.name)
                dos.writeInt(entry.iv.size)
                dos.write(entry.iv)
                dos.writeInt(entry.ciphertext.size)
                dos.write(entry.ciphertext)
            }
        }
        restrictPermissions()
    }

    /** The file is readable by its owner and by nobody else. */
    private fun restrictPermissions() {
        fallbackFile.toFile().setReadable(false, false)
        fallbackFile.toFile().setWritable(false, false)
        fallbackFile.toFile().setReadable(true, true)
        fallbackFile.toFile().setWritable(true, true)
    }

    private companion object {
        private const val SERVICE_NAME = "singularity"
        private const val MAGIC = 0x53494E47 // "SING"

        // The version the file is written in. The version before it is read, not
        // written: a file written by an older build keeps its secrets.
        private const val VERSION = 2
        private const val LEGACY_VERSION = 1

        // How the master key was obtained, as the file says it was.
        private const val KDF_LEGACY = 0
        private const val KDF_KEYRING = 1
        private const val KDF_PBKDF2 = 2
        private val IS_LINUX =
            System
                .getProperty("os.name", "")
                .lowercase()
                .contains("linux")

        // Bounds for the fallback file's untrusted lengths. A corrupted or hostile file must
        // not be able to drive an allocation; exceeding these is treated as corruption, which
        // read/write turn into a single erase-and-retry and delete leaves alone.
        private const val MAX_ENTRIES = 1024
        private const val MAX_IV_BYTES = 16
        private const val MAX_CT_BYTES = 64 * 1024
        private const val MAX_SALT_BYTES = 64
        private const val MAX_ITERATIONS = 1_000_000
    }
}
