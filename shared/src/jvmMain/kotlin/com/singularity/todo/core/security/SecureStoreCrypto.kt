package com.singularity.todo.core.security

import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * The cryptography of the JVM fallback store: how its key is derived, how one
 * entry is separated from another, and how the file says which of the two it
 * was written with.
 *
 * ## What the store kept before
 *
 * The store derived one key from one password and used it for every entry it
 * held. The derivation had a fixed salt — the same bytes for every install on
 * every machine — and a round count that was written in the code rather than in
 * the file. Both are the two things a key derivation file must not have:
 *
 *  - a fixed salt means one table of derived keys answers for every store
 *    everywhere, so the cost of guessing the material is paid once for the
 *    world instead of once per install;
 *  - a round count that lives in the code means the file cannot say which
 *    round count it was written with, so the count can only ever go up, and
 *    the files written with the old count are the ones nobody can read.
 *
 * ## What the store keeps now
 *
 * The file says how it was written: the version, the derivation, the round
 * count and the salt. The salt is random per file, so two stores — even two
 * copies of the same directory — do not derive the same key, and the file says
 * which derivation to use, so a file written by an older build is read with the
 * older derivation and not with the newer one.
 *
 * ## Key separation
 *
 * One master key, one key per entry: the entry's key is an HMAC of the master
 * key under a label that names the entry. Two entries therefore do not share a
 * key, so a nonce that is ever repeated under one of them is a failure of that
 * entry alone, and a reader that is given the key of one entry learns nothing
 * about the others.
 *
 * ## Argon2id
 *
 * Argon2id is the derivation this store would rather have — it is what the
 * password KDF of the archive uses next, and it is what a memory-hard KDF buys
 * against a machine that guesses in parallel. It is not here: it needs a
 * dependency this project does not have, and a dependency added for one store is
 * a decision of its own. What the version tag buys is the place to put it: a
 * third derivation is one more case in the file's header, and the files written
 * with the two older ones keep being readable.
 */
internal object SecureStoreCrypto {
    /** The cipher: AES in Galois/Counter Mode, without padding. */
    const val TRANSFORM = "AES/GCM/NoPadding"

    /** The key derivation: PBKDF2 with HMAC-SHA256. */
    const val KDF = "PBKDF2WithHmacSHA256"

    /** The HMAC that separates one entry's key from another's. */
    const val SEPARATION_MAC = "HmacSHA256"

    /** How many times the derivation is repeated for a file written now. */
    const val ITERATIONS = 210_000

    /** The salt's length, in bytes. */
    const val SALT_BYTES = 16

    /** The derived key's length, in bits. */
    const val KEY_BITS = 256

    /** The GCM authentication tag's length, in bits. */
    const val TAG_BITS = 128

    /** The nonce's length, in bytes. */
    const val NONCE_BYTES = 12

    /**
     * The label that separates one entry's key from another's.
     *
     * The name of the entry is part of the label, so the label names what it
     * separates — a key for the API key is not a key for the refresh token, and
     * a reader that is handed one cannot read the other.
     */
    const val SEPARATION_LABEL = "singularity/secure-store/v2/"

    /**
     * The round count the files written before the version did were derived with.
     *
     * Kept for reading those files and for nothing else: no file written from
     * now on is derived with it.
     */
    const val LEGACY_ITERATIONS = 100_000

    /**
     * The salt the files written before the version did were derived with.
     *
     * A constant, and the reason the derivation is in the file now. Kept for
     * reading those files and for nothing else.
     */
    const val LEGACY_SALT = "singularity-v1"

    /**
     * The key the material is turned into.
     *
     * @param material what the store derives from — the directory it was given.
     * @param salt the salt the file carries. Different per file, so two stores do
     *   not derive the same key even when they are given the same material.
     * @param iterations how many times the derivation is repeated.
     */
    fun deriveKey(
        material: String,
        salt: ByteArray,
        iterations: Int,
    ): SecretKeySpec {
        val factory = SecretKeyFactory.getInstance(KDF)
        val spec = PBEKeySpec(material.toCharArray(), salt, iterations, KEY_BITS)
        try {
            return SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
        } finally {
            // The password is a copy of a string that cannot be wiped, but the
            // copy PBKDF2 keeps of it can be.
            spec.clearPassword()
        }
    }

    /**
     * The key one entry is encrypted under.
     *
     * The master key is not the entry's key: it is the input to it. Two entries
     * therefore never share a key, and the label names the entry, so the key of
     * one entry cannot be used on another.
     */
    fun entryKey(
        master: SecretKeySpec,
        name: String,
    ): SecretKeySpec {
        val mac = Mac.getInstance(SEPARATION_MAC)
        mac.init(SecretKeySpec(master.encoded, SEPARATION_MAC))
        val label = (SEPARATION_LABEL + name).toByteArray(Charsets.UTF_8)
        return SecretKeySpec(mac.doFinal(label), "AES")
    }

    /** Encrypts [plaintext] under [key]. */
    fun encrypt(
        key: SecretKeySpec,
        plaintext: ByteArray,
        iv: ByteArray,
    ): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(plaintext)
    }

    /**
     * Decrypts [ciphertext] under [key], or returns null when it does not fit.
     *
     * Null and not an exception: a wrong key and a tampered ciphertext look the
     * same, and the caller that has more than one key to try needs to be able to
     * say "not this one" without unwinding.
     */
    fun decrypt(
        key: SecretKeySpec,
        iv: ByteArray,
        ciphertext: ByteArray,
    ): ByteArray? =
        runCatching {
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            cipher.doFinal(ciphertext)
        }.getOrNull()
}
