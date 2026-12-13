package com.singularity.todo.core.sync

/**
 * One source of documents for the one-time bootstrap upload (REQ-OS-013).
 *
 * ## What a contributor is for
 *
 * The sync engine can push any document it is handed; it has no opinion about
 * which features have documents worth pushing. That opinion belongs to the
 * application, and this interface is the seam between the two: the generic
 * planner asks its contributors for the documents they own, and the application
 * says who those contributors are.
 *
 * So a contributor knows two things — the type of document it produces, and how
 * to read the documents this device already holds — and nothing else. It does not
 * know about the outbox, the push path or the seed marker, and `core/sync` never
 * names a feature repository or a feature model to build one.
 *
 * ## Profile isolation
 *
 * A contributor reads through a profile-aware repository, so the documents it
 * returns are the active profile's and no other's. The seed marker is keyed by
 * the same scope, so a second profile seeds for itself and a retry seeds for the
 * profile that failed — never for both.
 */
internal interface SeedContributor {
    /**
     * The type of document this contributor produces.
     *
     * The declaration is a contract, and the planner holds it to it: every
     * document [collect] returns must carry this type, and one that does not
     * fails the seed before it reaches the outbox. A contributor wired to the
     * wrong repository is a wiring mistake, and it is caught where it is made.
     */
    val docType: DocType

    /**
     * The documents this device already holds, for the active profile.
     *
     * An empty list is a legitimate answer: the device may hold nothing of this
     * type, or the observation may not have produced a value yet. It is not a
     * failure — the seed then uploads nothing of this type, and the ordinary edit
     * path carries anything that appears later.
     */
    suspend fun collect(): List<SyncableEntity>
}
