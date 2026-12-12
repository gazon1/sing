package com.singularity.todo.core.sync

import co.touchlab.kermit.Logger
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.error.runCatchingResult

/**
 * Uploads the data a device already held before the user signed in (REQ-OS-013).
 *
 * ## "Exactly once" is a claim about the second sign-in, not about the first
 *
 * The requirement has two halves and they pull in opposite directions. A second
 * sign-in on the same account must upload nothing further, and an interrupted seed
 * must resume rather than lose the rest. Both are satisfied by one ordering:
 * **mark the scope seeded only after every entity has been enqueued**, never
 * before.
 *
 * Marking first would make an interrupted seed look finished, and the documents
 * that never made it into the outbox would never be uploaded — silently, and
 * permanently, because the flag now says there is nothing to do. Marking last
 * costs nothing: re-running the planner re-enqueues what is already enqueued, and
 * the outbox coalesces per entity, so the second run replaces rather than
 * duplicates. `SeedPlannerTest` asserts both halves against a real outbox.
 *
 * ## Why there is no separate upload path
 *
 * The requirement says "through the same push path used for any other change", and
 * that is the part that makes the rest work. A second path would need its own
 * retry, its own backoff, its own dead-letter handling and its own shadow settling
 * — and it would be the path that is never exercised until a user with a year of
 * data signs in, which is the worst moment to discover it is broken. Seeding is
 * `SyncEngine.enqueue` called once per entity. Everything downstream is the code
 * that already runs all day.
 *
 * ## What this class does not know
 *
 * Which features have data worth uploading is not a property of the sync engine;
 * it is a property of this application. The planner therefore holds its
 * [contributors] and knows nothing else — not a repository, not a model. The
 * contributors are assembled by the application
 * (`com.singularity.todo.bootstrap.AppSeedComposition`), which is also where the
 * order the documents are queued in, and the set a profile is incomplete without,
 * are decided and written down.
 *
 * The one thing the planner does check is that a contributor's documents carry
 * the type the contributor declared: the declaration is the contract the
 * application states, and a contributor that breaks it is a wiring mistake that
 * would otherwise upload a document of a type the seed never meant to send.
 *
 * The mechanics are unchanged by that move: same order of operations, same marker
 * semantics, same per-scope isolation.
 */
internal class SeedPlanner(
    private val stateRepository: SyncStateRepository,
    private val enqueue: suspend (SyncableEntity) -> Result<Unit>,
    private val contributors: List<SeedContributor>,
    private val log: Logger = Logger.withTag("SeedPlanner"),
) {
    /**
     * Queues everything this scope already holds, once.
     *
     * Returns the number of entities enqueued; zero means the scope was already
     * seeded, which is the normal answer for every sign-in after the first.
     */
    suspend fun plan(scope: SyncScope): Result<Int> =
        runCatchingResult {
            if (stateRepository.isSeedCompleted(scope)) {
                log.d { "Scope $scope has already been seeded" }
                return@runCatchingResult 0
            }

            val entities = collect()
            var enqueued = 0
            var failed = 0
            entities.forEach { entity ->
                enqueue(entity)
                    .onSuccess { enqueued++ }
                    .onFailure { e ->
                        failed++
                        log.e(e) { "Could not queue ${entity.docType.key}/${entity.syncId} for seeding" }
                    }
            }

            // The marker is written only when nothing was left behind. Marking a
            // partial run complete is how a document is stranded: the flag says there
            // is nothing to come back for, and the data is still only on the device.
            // The cost of getting this wrong in the other direction is a re-scan of
            // tables that are usually empty, plus enqueues that coalesce to the rows
            // already queued — cheap, and the alternative is permanent loss.
            val complete = failed == 0
            stateRepository.setSeedCompleted(scope, complete)
            log.i { "Seeded $enqueued of ${entities.size} documents for $scope (complete=$complete)" }
            enqueued
        }

    /**
     * Every entity the device already holds, in the contributors' order.
     *
     * The order is the application's, not this class's: the contributors are
     * handed over in the order their documents are to be queued, and the queue
     * order is the order the receiving device applies them in.
     *
     * A contributor that returns a document of another type fails the seed here,
     * before anything is queued: the mismatched document must not reach the
     * outbox, and the scope must not be marked seeded — a scope marked seeded
     * with a document left behind is a document that is never uploaded.
     */
    private suspend fun collect(): List<SyncableEntity> =
        buildList {
            contributors.forEach { contributor ->
                val entities = contributor.collect()
                entities.forEach { entity ->
                    if (entity.docType != contributor.docType) {
                        throw AppError.Validation(
                            "A seed contributor for ${contributor.docType.key} returned a " +
                                "${entity.docType.key} document (${entity.syncId})",
                            code = "sync.seed.type_mismatch",
                        )
                    }
                }
                addAll(entities)
            }
        }
}
