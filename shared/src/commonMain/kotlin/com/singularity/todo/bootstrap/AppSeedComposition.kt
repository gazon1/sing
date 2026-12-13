package com.singularity.todo.bootstrap

import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.sync.SeedContributor
import com.singularity.todo.feature.notes.domain.port.NotesRepository
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.tags.TagsRepository
import com.singularity.todo.feature.tags.domain.port.TagGroupRepository
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import kotlinx.coroutines.flow.firstOrNull

/**
 * The application's seed composition: which features contribute their documents to
 * the one-time bootstrap upload, in which order, and which of them a profile is
 * incomplete without.
 *
 * ## Why the composition lives here and not in `core/sync`
 *
 * The seed planner used to name five feature repositories and read their tables
 * itself. That made the sync layer's bootstrap path a statement about *this
 * product's* features — a generic engine that happened to know what a task and a
 * tag are. The engine could not be lifted out of the app, and the question
 * "what does this app seed?" had its answer in the middle of the transport code.
 *
 * The split is therefore: `core/sync` keeps the mechanics (queue everything, mark
 * the scope only after everything is queued, per scope), and this package holds
 * the product decision (which features contribute, in which order, which of them
 * are mandatory). The seam between the two is [SeedContributor].
 *
 * ## Why the order is the one it is
 *
 * The documents are queued in the order the contributors are listed, and the
 * receiving device applies them in that order. The order is the historical one —
 * tasks, notes, projects, tags, tag groups — and it is kept exactly: a device
 * that signed in before this change and a device that signs in after it must
 * upload the same documents in the same order, or the receiving side sees a
 * sequence it has never seen. The order is a statement about this product's data,
 * so it is stated here rather than inherited from a repository order.
 *
 * ## Which contributors are mandatory
 *
 * All five are mandatory today. A missing contributor is not a smaller seed, it is
 * a permanently incomplete one: the documents of that feature would never be
 * uploaded, and the scope would still be marked seeded, so nothing would ever
 * come back for them. The composition therefore refuses to be built with a
 * mandatory contributor absent — it fails at composition time, where the mistake
 * is, rather than letting the profile be quietly incomplete.
 *
 * A document type outside [MANDATORY_TYPES] is optional: its absence leaves the
 * profile complete, and the composition allows it.
 *
 * ## Time entries are deliberately not seeded
 *
 * Seeding a time entry enqueues a `time_entry` patch, and the pull side had no
 * handler for that type — a handler that can *delete* an entry but not create or
 * update one, because `TimeTrackingRepository` models tracking as a state machine
 * (`startEntry` / `stopEntry`) and had no upsert to apply a remote document with.
 * So the second device to sync this account hit an event it could not apply, and
 * an unappliable event does not advance the cursor: the account's sync stopped
 * there, forever, for everything and not just time entries.
 *
 * Not seeding is not a decision that tracked time is device-local. It is the
 * smaller change: today a second device receives nothing and its sync breaks
 * instead, so nobody is worse off. What the right answer is — an upsert on the
 * port and a sixth handler, or time entries staying on one device — is a product
 * question, tracked in #177. `SyncBootstrapperDispatchTest` pins the asymmetry: the
 * type is appliable and still not seeded.
 */
internal class AppSeedComposition(
    /** The contributors, in the order their documents are queued. */
    contributors: List<SeedContributor>,
) {
    /** Defensive copy: callers cannot mutate the verified composition through the input list. */
    val contributors: List<SeedContributor> = contributors.toList()

    init {
        val types = this.contributors.map { it.docType }
        val duplicates =
            types
                .groupingBy { it }
                .eachCount()
                .filterValues { it > 1 }
                .keys
        check(duplicates.isEmpty()) {
            "two seed contributors claim the same document type: $duplicates"
        }
        val undeclared = types - SEEDED_TYPES
        check(undeclared.isEmpty()) {
            "the seed composition seeds document types the application does not declare: $undeclared"
        }
        val missing = MANDATORY_TYPES - types.toSet()
        check(missing.isEmpty()) {
            "the seed composition is missing mandatory contributors: $missing. The documents " +
                "of a missing feature would never be uploaded, and the scope would still be " +
                "marked seeded."
        }
        val declaredOrder = SEEDED_TYPES.filter { it in types }
        check(types == declaredOrder) {
            "the seed contributors are not in the declared seed order: $types, expected $declaredOrder"
        }
    }

    companion object {
        /**
         * The document types the application seeds, in the order they are queued.
         *
         * Compared by `SyncBootstrapperDispatchTest` against the registered pull
         * handlers: a seeded type with no handler stalls the receiving account's
         * cursor on that event, forever.
         */
        val SEEDED_TYPES: List<DocType> =
            listOf(
                DocType.Task,
                DocType.Note,
                DocType.Project,
                DocType.Tag,
                DocType.TagGroup,
            )

        /**
         * The types a profile is incomplete without.
         *
         * Every seeded type is mandatory today. A type is dropped from this set to
         * become optional — its absence then leaves the profile complete, and the
         * composition allows the contributor to be missing.
         */
        @Suppress("ktlint:standard:property-naming")
        var MANDATORY_TYPES: Set<DocType> = SEEDED_TYPES.toSet()

        /**
         * The composition the application runs: one contributor per seeded type, in
         * the declared order.
         */
        fun of(
            taskRepo: TaskRepository,
            noteRepo: NotesRepository,
            projectRepo: ProjectsRepository,
            tagRepo: TagsRepository,
            tagGroupRepo: TagGroupRepository,
        ): AppSeedComposition =
            AppSeedComposition(
                listOf(
                    RepositorySeedContributor(DocType.Task) { taskRepo.observeAll().firstOrNull().orEmpty() },
                    RepositorySeedContributor(DocType.Note) { noteRepo.observeAll().firstOrNull().orEmpty() },
                    RepositorySeedContributor(DocType.Project) { projectRepo.observeAll().firstOrNull().orEmpty() },
                    RepositorySeedContributor(DocType.Tag) { tagRepo.observeAll().firstOrNull().orEmpty() },
                    RepositorySeedContributor(DocType.TagGroup) { tagGroupRepo.observeAll().firstOrNull().orEmpty() },
                ),
            )
    }
}
