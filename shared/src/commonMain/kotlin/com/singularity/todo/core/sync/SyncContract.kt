package com.singularity.todo.core.sync

import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.profile.ProfileDocument
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.tags.Tag
import com.singularity.todo.feature.tags.domain.model.TagGroup
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.timetracking.domain.TimeEntry
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.serializer

/**
 * Single declarative source of truth for the sync protocol contract.
 *
 * Everything the sync protocol defines — versions, RPC methods, synchronisable
 * document types, and the field lists — is declared here.  All other sync code
 * derives from this object rather than repeating the facts.
 *
 * ## The field lists are derived, not written
 *
 * The list of names a device may put on the wire is the model's own list: the
 * element names of the model's serial descriptor, which is what the encoder
 * writes from.  A list written out by hand beside the model is a copy, and a
 * copy has to be kept in step by somebody's memory.
 *
 * Two lists come out of that derivation, and each means one thing:
 *
 * - [WIRE_FIELDS] — the names a device puts on the wire.  Every field of every
 *   model has a name here, and the device puts every one of them on the wire:
 *   the model is put on the wire whole, and the three fields that live outside
 *   the row — `tags`, `dependsOn` and `inheritedTagGroupIds` — travel as parts
 *   of the document rather than as columns of it.  A field that does not travel
 *   is a field the model does not have.
 * - [SERVER_FIELDS] — the names the server accepts in a patch, which is the wire's names
 *   minus the fields the server owns.  This is the one hand-written part of the
 *   contract, and it is four names long.
 *
 * The server's list must agree with the server-side `sync_field_allowlist`
 * table: a field that is absent from that table cannot be written by any
 * patch, whatever the client sends.  The JVM test
 * `SyncContractIsTheSourceOfTruthTest` says that the wire and the wire's list
 * are the same set, and the gate `sync allowlist seed matches contract`
 * compares the server's table with the derived list.
 *
 * ## Version history
 *
 * - protocol v1: initial release (2026-10-05)
 *
 * There is one version, not two. The events the server emits carry the protocol
 * version of the event, and that is the version this constant names. A second
 * constant for "the event schema version" was the same number under another name,
 * and it was never used: two constants for one number is a second answer to a
 * question that has one, and the one that was not used was the one a reader
 * checked. The server states the same policy in
 * `sync_protocol_policy()` — the versions it accepts and the one it emits.
 */
object SyncContract {
    // ── Versions ───────────────────────────────────────────────────────────────

    /**
     * Protocol version sent in every [DeltaPatch]. Events with a higher version are dropped.
     *
     * ## Why adding a document type does not bump this
     *
     * Protocol version is the transport's breaking-change declaration, not a feature
     * list. The profile document joined the protocol without changing the shape of
     * the old events, so bumping the version would have made every old client drop
     * legacy events it can still apply. Compatibility with older clients is decided
     * by [capabilities], which names the document types a client understands.
     */
    const val CURRENT_PROTOCOL_VERSION = 1

    // ── Capabilities ───────────────────────────────────────────────────────────

    /**
     * The document types that existed before [DocType.Profile] was added.
     *
     * Explicit, and deliberately not derived from [DocType.entries]: `entries` already
     * contains `Profile`, and a legacy client is defined by *not* understanding it.
     * This is the single source of that legacy set for the Kotlin side.
     */
    val LEGACY_CAPABILITIES: Set<DocType> =
        setOf(
            DocType.Task,
            DocType.Note,
            DocType.Project,
            DocType.Tag,
            DocType.TagGroup,
            DocType.TimeEntry,
        )

    /**
     * Every document type this build understands, including the account-scoped
     * profile document. The single source of truth for the Kotlin side.
     */
    val CURRENT_CAPABILITIES: Set<DocType> = LEGACY_CAPABILITIES + DocType.Profile

    // ── Synchronisable document types ─────────────────────────────────────────

    /** Every [DocType] this client can sync. */
    val SYNCABLE_DOC_TYPES: Set<DocType> = CURRENT_CAPABILITIES

    /**
     * How a client that gained a capability catches up on the events it never received.
     *
     * ## Why the matrix is in code and not only in a document
     *
     * The server filters the feed by capability, so a client that did not know a type
     * never received that type's events, and its cursor moved past them. What the
     * client does about that depends on the type — and a rule that lives only in a
     * document is a rule the next document type ships without. So the strategy is
     * declared per type here, and the contract's own test says every syncable type has
     * one.
     *
     * This is a table and not a framework: there is one snapshot shape today (the
     * account's profile documents), and a second type that needs a snapshot of its own
     * is what would make a shared mechanism worth building. Until then the type says
     * which snapshot it is and the pull applies it.
     */
    enum class CatchUp {
        /**
         * The type was in the protocol before capabilities existed, so every build that
         * understands it has received its events from the beginning. A client cannot
         * have a cursor past events of a type it has always understood.
         */
        AlwaysReceived,

        /**
         * The type joined the protocol after capabilities existed. A client that was
         * upgraded past its events asks the server for the current state of the type
         * and applies it, tombstones included.
         */
        ServerSnapshot,
    }

    /**
     * The catch-up strategy of every syncable document type.
     *
     * The six types that existed before capabilities are [CatchUp.AlwaysReceived]; the
     * profile document, which joined with them, is [CatchUp.ServerSnapshot]. A type
     * added from now on is [CatchUp.ServerSnapshot] unless it existed before
     * capabilities — the profile snapshot is not a general mechanism, and a new type
     * has to bring its own recovery rather than count on this one.
     */
    val CATCH_UP: Map<DocType, CatchUp> =
        LEGACY_CAPABILITIES.associateWith { CatchUp.AlwaysReceived } +
            mapOf(DocType.Profile to CatchUp.ServerSnapshot)

    /**
     * The catch-up strategy of [docType].
     *
     * Every syncable type is in [CATCH_UP] — the contract's own test says so — so this
     * never has to answer for a type it does not know.
     */
    fun catchUp(docType: DocType): CatchUp = CATCH_UP.getValue(docType)

    /**
     * The wire form of a capability set: the entity type keys the server understands
     * as a JSON array of strings, sorted so the request bytes are deterministic.
     */
    fun wireCapabilityKeys(capabilities: Set<DocType>): List<String> = capabilities.map { it.key }.sorted()

    /**
     * Reads capability keys from the wire. Unknown keys are ignored — the caller's
     * capability set is what this build supports, not what a future server might name.
     */
    fun capabilitiesFromWire(keys: Iterable<String>): Set<DocType> =
        keys.mapNotNull { key -> DocType.entries.firstOrNull { it.key == key } }.toSet()

    /** Whether [capabilities] covers every type in [CURRENT_CAPABILITIES]. */
    fun isCurrent(capabilities: Set<DocType>): Boolean = capabilities.containsAll(CURRENT_CAPABILITIES)

    /**
     * How long a device or legacy-client observation stays "active" in the registry.
     *
     * Declared here once and matched by `sync_device_active_window()` on the server;
     * the server computes the `active` flag from its own clock, the UI trusts the
     * flag and never repeats this timeout.
     */
    const val DEVICE_ACTIVE_WINDOW_DAYS = 30

    /** How often a signed-in device refreshes its heartbeat when the payload is unchanged. */
    const val DEVICE_HEARTBEAT_INTERVAL_MINUTES = 5

    // ── The field lists ─────────────────────────────────────────────────────────
    //
    // The names a device puts on the wire are the model's own names.  The
    // derivation reads the model's serial descriptor — the same descriptor the
    // encoder writes from — and takes its element names, so a `@SerialName`
    // comes out as the wire name and a field added to a model is in the list
    // the moment the model changes.
    //
    // What is written by hand is the exception, not the list: the four fields
    // the server owns.

    /**
     * The fields the server owns, and no document may write.
     *
     * - `serverVersion` — the server's own counter.  The device's copy is its
     *   own reading of it, and the server does not take it from a patch.
     * - `hlc` — the clock.  A patch carries its clock separately, and the
     *   server orders by that one.
     * - `userId` — the owner.  It comes from the session, not from the
     *   document: a device that could write it would be writing down whose
     *   work this is.
     * - `id` — the key of the row, not a field of the document.
     *
     * The same four for every type: every model here has them, and the server
     * owns them all the same way.  A name here that a model does not have is a
     * name the subtraction does not subtract: the field stays in the server's
     * list, the server is told it may write it, and the model's own
     * bookkeeping becomes writable — `SyncContractIsTheSourceOfTruthTest` says
     * so.
     *
     * Internal rather than private: the test reads it, because the check that
     * a subtracted name is a name the model has has to read the subtraction.
     */
    internal val SERVER_OWNED: Set<String> = setOf("serverVersion", "hlc", "userId", "id")

    /**
     * The model each document type is an instance of.
     *
     * The descriptor is the model's own: the same one the encoder writes the
     * document from, so the names it holds are the names on the wire.
     */
    private val MODEL_DESCRIPTORS: Map<DocType, SerialDescriptor> =
        mapOf(
            DocType.Task to serializer<Task>().descriptor,
            DocType.Note to serializer<Note>().descriptor,
            DocType.Project to serializer<Project>().descriptor,
            DocType.Tag to serializer<Tag>().descriptor,
            DocType.TagGroup to serializer<TagGroup>().descriptor,
            DocType.TimeEntry to serializer<TimeEntry>().descriptor,
            DocType.Profile to serializer<ProfileDocument>().descriptor,
        )

    /**
     * The names a device puts on the wire, per document type.
     *
     * The model's own names.  Every field of every model has a name here, and
     * the device puts every one of them on the wire — the model is put on the
     * wire whole, and the three fields that live outside the row travel as
     * parts of the document rather than as columns of it.  So a field that
     * does not travel is a field the model does not have, and there is nothing
     * to subtract here.
     *
     * The order is the model's declaration order, which is the order the
     * encoder writes them in.
     */
    val WIRE_FIELDS: Map<DocType, List<String>> =
        MODEL_DESCRIPTORS.mapValues { (_, descriptor) ->
            descriptor.wireNames()
        }

    /**
     * The names the server accepts in a patch, per document type.
     *
     * The wire's names, minus the fields the server owns.  This is what the
     * server's `sync_field_allowlist` table holds, and the seed is generated
     * from it.
     */
    val SERVER_FIELDS: Map<DocType, List<String>> =
        WIRE_FIELDS.mapValues { (_, fields) ->
            fields - SERVER_OWNED
        }

    /**
     * The names a device puts on the wire for [docType], or an empty list if the
     * type is not a known syncable document type.
     */
    fun wireFieldsFor(docType: DocType): List<String> = WIRE_FIELDS[docType] ?: emptyList()

    /**
     * The names the server accepts in a patch for [docType], or an empty list if the type
     * is not a known syncable document type.
     */
    fun serverFieldsFor(docType: DocType): List<String> = SERVER_FIELDS[docType] ?: emptyList()

    init {
        // Every document type needs a model, or its list would be missing and
        // everything the type carries would look like a field nobody sends.
        require(MODEL_DESCRIPTORS.keys == DocType.entries.toSet()) {
            "every document type needs a model: " +
                "the models are ${MODEL_DESCRIPTORS.keys.map { it.key }}, " +
                "the types are ${DocType.entries.map { it.key }}"
        }
    }
}

/**
 * The names the descriptor holds, in the order it holds them.
 *
 * `getElementName` returns the *serial* name, so a `@SerialName` comes out as
 * the wire name and not as the Kotlin property's name.
 */
private fun SerialDescriptor.wireNames(): List<String> = (0 until elementsCount).map { getElementName(it) }
