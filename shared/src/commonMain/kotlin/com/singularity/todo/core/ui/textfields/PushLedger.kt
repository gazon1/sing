package com.singularity.todo.core.ui.textfields

import okio.ByteString.Companion.encodeUtf8

/**
 * The longest value the push ledger stores as itself.
 *
 * A longer value is stored under a bounded fingerprint of itself — see [PushLedger].
 */
internal const val PUSH_LEDGER_MAX_KEY_LENGTH: Int = 1024

/**
 * The ledger of the values a bridged field pushed.
 *
 * The ledger answers one question — "did the field push this value?" — and the answer
 * needs a key that stands for the value, not the value itself. A value longer than
 * [PUSH_LEDGER_MAX_KEY_LENGTH] is therefore stored under a bounded fingerprint of
 * itself: without that, one paste of a large description would put the ledger over its
 * own character budget, and the budget would be a promise the ledger cannot keep.
 *
 * The fingerprint is the value's length and the SHA-256 of its bytes. Two values of
 * the same length do not share a key unless their bytes hash alike, and SHA-256 makes
 * that practically unreachable: the ledger's identity is still probabilistic, because
 * no bounded key can stand for every value of every length without a collision, but
 * the chance of one is far below the chance of a cosmic-ray bit flip in the same key.
 *
 * The two kinds of keys live in separate spaces: a value is stored under a marker of
 * its own, a fingerprint under another. Without that separation a value that happens to
 * read like a fingerprint would be taken for the long value that fingerprint stands for.
 *
 * The ledger's order is the order of the pushes. A value that is pushed again becomes
 * the newest entry: `LinkedHashMap.put` keeps the old slot of an existing key, and the
 * eviction walks the ledger from the front — a re-pushed value that stayed in its old
 * slot could be evicted while a newer value was still in flight, and its late echo
 * would then be read as an external rewrite and overwrite newer text.
 */
internal class PushLedger {
    /** The pushes the ledger holds, keyed by their internal key, oldest first. */
    private val records: LinkedHashMap<String, Long> = LinkedHashMap()

    /** The characters the ledger holds: the keys it stores, and nothing else. */
    var characters: Int = 0
        private set

    /** How many pushes the ledger holds. */
    val size: Int get() = records.size

    /**
     * Records a push of [value] under [generation].
     *
     * The value moves to the newest slot — the ledger's order is the order of the
     * pushes, and the eviction forgets the oldest entries first.
     */
    fun record(
        value: String,
        generation: Long,
    ) {
        val key = keyFor(value)
        if (records.remove(key) != null) characters -= key.length
        records[key] = generation
        characters += key.length
    }

    /** The generation of the push of [value], or null when the field never pushed it. */
    fun generationOf(value: String): Long? = records[keyFor(value)]

    /** Whether the field pushed [value]. */
    operator fun contains(value: String): Boolean = records.containsKey(keyFor(value))

    /** Forgets the pushes the upstream has already acknowledged. */
    fun removeAcknowledged(ackedThrough: Long) {
        val entries = records.entries.iterator()
        while (entries.hasNext()) {
            val entry = entries.next()
            if (entry.value <= ackedThrough) {
                entries.remove()
                characters -= entry.key.length
            }
        }
    }

    /**
     * Forgets the oldest pushes until the ledger holds at most [limit] characters.
     *
     * The newest push is never forgotten: it is the one a lagging upstream is most
     * likely to echo back, and the whole point of the ledger is to recognise that echo.
     */
    fun evictOldest(limit: Int) {
        val entries = records.entries.iterator()
        while (entries.hasNext() && characters > limit) {
            if (records.size == 1) return
            val entry = entries.next()
            entries.remove()
            characters -= entry.key.length
        }
    }

    /**
     * The key a value is stored under: the value itself while it is short enough, and a
     * bounded fingerprint of it otherwise.
     */
    private fun keyFor(value: String): String =
        if (value.length <= PUSH_LEDGER_MAX_KEY_LENGTH) {
            VALUE_MARKER + value
        } else {
            FINGERPRINT_MARKER + fingerprint(value)
        }

    /**
     * A bounded stand-in for a value: its length and the SHA-256 of its bytes.
     *
     * SHA-256 rather than a short non-cryptographic hash: a collision here is not a
     * lost keystroke but a merged push, and the bridge reads a merged push as an
     * external rewrite — which overwrites newer text. The hash is not used as a
     * security primitive; it only has to tell two different values apart, and the
     * cheap hashes are the ones that fail to.
     */
    private fun fingerprint(value: String): String = value.encodeUtf8().sha256().hex() + ":" + value.length

    companion object {
        /** The marker that keeps a value's key apart from a fingerprint's key. */
        private const val VALUE_MARKER = "\u0001"

        /** The marker that keeps a fingerprint's key apart from a value's key. */
        private const val FINGERPRINT_MARKER = "\u0002"

        /** A ledger that holds the given pushes. */
        internal fun of(vararg pushes: Pair<String, Long>): PushLedger =
            PushLedger().apply { pushes.forEach { (value, generation) -> record(value, generation) } }
    }
}
