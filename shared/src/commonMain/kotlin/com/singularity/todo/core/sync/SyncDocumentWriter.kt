package com.singularity.todo.core.sync

import com.singularity.todo.core.ids.TimeEntryId
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.notes.domain.port.NotesRepository
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.profile.ProfileDocument
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.feature.profile.domain.port.ProfileRepository
import com.singularity.todo.feature.profile.scopedUserIdFor
import com.singularity.todo.feature.projects.domain.model.INHERITED_TAG_GROUP_IDS_WIRE_NAME
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.projects.domain.model.ProjectDocument
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.tags.Tag
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tags.TagsRepository
import com.singularity.todo.feature.tags.domain.model.TagGroup
import com.singularity.todo.feature.tags.domain.model.TagGroupId
import com.singularity.todo.feature.tags.domain.port.TagGroupRepository
import com.singularity.todo.feature.tasks.domain.logic.TaskSeriesShape
import com.singularity.todo.feature.tasks.domain.model.BLOCKED_BY_WIRE_NAME
import com.singularity.todo.feature.tasks.domain.model.TAGS_WIRE_NAME
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskDocument
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.feature.timetracking.domain.TimeEntry
import com.singularity.todo.feature.timetracking.domain.port.TimeTrackingRepository
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.serializer

/**
 * Writes a sync document to the local store, by type.
 *
 * ## Why this is its own class
 *
 * "Put this document into the right table" was a lambda closed over six repositories,
 * built inside `SyncBootstrapper.registerHandlers` and reachable only from the pull
 * handlers. That was enough while the only document to write was one the server had
 * just sent.
 *
 * It stopped being enough for #203. Resolving a lost race means writing a document the
 * *server did not send* — the state the device recorded as confirmed — back over the
 * row the losing patch had changed. That is the same write, per type, by a caller that
 * is not a pull handler. Reaching into the handlers for it would mean driving the pull
 * path to perform a push-side correction, and the two have different failure
 * semantics: a pull that cannot apply holds the cursor back and is retried, while a
 * revert that cannot apply must not be retried into a loop.
 *
 * So the per-type knowledge moves here, and both callers share one statement of it.
 * That is also what keeps the six repositories a *single* list: adding a synced type
 * now means adding it in one place rather than in two that were allowed to disagree.
 *
 * ## The delete half is here for the same reason
 *
 * `SyncedEntityDeleteIsSoftTest` reads the dispatch table and asserts each named
 * repository deletes softly. Keeping [delete] beside [upsert] keeps that table whole:
 * splitting them would put the assertion's subject in one file and its guarantee in
 * another.
 */
internal class SyncDocumentWriter(
    private val taskRepo: TaskRepository,
    private val noteRepo: NotesRepository,
    private val projectRepo: ProjectsRepository,
    private val tagRepo: TagsRepository,
    private val tagGroupRepo: TagGroupRepository,
    private val timeTrackingRepo: TimeTrackingRepository,
    private val profileRepo: ProfileRepository,
    private val currentUser: ProfileAwareCurrentUser,
) {
    /** The types this writer can store — the dispatch table, read as data. */
    val supportedTypes: Set<DocType> =
        setOf(
            DocType.Task,
            DocType.Note,
            DocType.Project,
            DocType.Tag,
            DocType.TagGroup,
            DocType.TimeEntry,
            DocType.Profile,
        )

    /**
     * The server's row, completed into a document this device can decode.
     *
     * The server keeps a **row**, not a document: the row's identity is the id the
     * event names and the owner the session has, and the fields it stores are the
     * ones the server writes. A row therefore arrives without the two fields every
     * model cannot do without — the `id` and the `userId` — and a document decoded
     * from it fails on the first missing one.
     *
     * The id is the event's own: the event names the row it is about. The owner is
     * the session's: the server serves only the rows of the account that asks for
     * them, so a row that arrived here belongs to this session.
     *
     * A document that carries either of them keeps it. The owner of a document is
     * never overwritten from the session when the document states one — see [upsert].
     *
     * The [type] decides **whose** owner the row belongs to. A row of an ordinary
     * type belongs to the profile this device is working in, so its owner is the
     * scoped id — `profile/user`. A profile document belongs to the **account**, so
     * its owner is the raw account id: a device working in `work` still receives the
     * profiles of the account, and the row they arrive in says the account they
     * belong to.
     */
    fun documentFromRow(
        type: DocType,
        entityId: String,
        row: JsonObject,
        scope: SyncScope? = null,
    ): JsonObject {
        val completed = LinkedHashMap(row)
        completed.putIfAbsent(ID_WIRE_NAME, JsonPrimitive(entityId))
        val owner =
            scope?.let {
                if (type.isAccountScoped) {
                    UserId(it.ownerId)
                } else {
                    scopedUserIdFor(ProfileId.fromString(it.profileId), UserId(it.ownerId))
                }
            } ?: ownerOf(type)
        completed.putIfAbsent(OWNER_WIRE_NAME, JsonPrimitive(owner.value))
        return JsonObject(completed)
    }

    /**
     * The owner a row of [type] belongs to.
     *
     * The scoped id for an ordinary row, and the raw account id for an account-scoped
     * one. The two are the same account and different namespaces, and the namespace a
     * profile document lives in is the account itself.
     */
    private fun ownerOf(type: DocType): UserId =
        if (type.isAccountScoped) {
            currentUser.userId.value
        } else {
            currentUser.scopedUserId.value
        }

    /**
     * Decodes [document] as [type] and upserts it.
     *
     * The document's own `userId` and ids are used as they are. The owner of the
     * document is never overwritten from the session, because the caller decides
     * which account a document belongs to: on the pull path that is the scope the
     * event was accepted for, and on the lost-race path it is the row's own
     * shadow. Overwriting it from the session would be a second answer to a
     * question the document already answers.
     *
     * The profile this device is signed in to *is* read, and for one thing
     * only: to decide whether the row that is already here may be read into
     * the document. The row is read to keep the fields the document is silent
     * about, and the row of this profile is the only row this device may
     * speak about — see [belongsToThisProfile].
     */
    suspend fun upsert(
        type: DocType,
        document: JsonObject,
    ) {
        when (type) {
            DocType.Task -> {
                val taskDocument = taskDocument(document)
                // A rule implies a series (FR-001). A document from a device that
                // predates the series model carries a rule and no series id, and on
                // a device that has no local row to merge it against there is
                // nothing to keep. Writing it would store the forbidden shape;
                // failing the event would hold the cursor forever, because the same
                // bytes arrive every cycle. The event is skipped instead — the
                // upgraded sender's next push carries the repaired series — which
                // is the pull path's version of "never store the bare shape".
                if (TaskSeriesShape.ruleLivesOutsideSeries(taskDocument.task)) {
                    throw InadmissibleTaskDocumentException(
                        "the task ${taskDocument.task.id.value} carries a repeat rule without " +
                            "a series id; the document predates the series model",
                    )
                }
                taskRepo.upsert(taskDocument)
            }

            DocType.Note -> {
                noteRepo.upsert(noteDocument(document))
            }

            DocType.Project -> {
                projectRepo.upsert(projectDocument(document))
            }

            DocType.Tag -> {
                tagRepo.upsert(tagDocument(document))
            }

            DocType.TagGroup -> {
                tagGroupRepo.upsert(tagGroupDocument(document))
            }

            DocType.TimeEntry -> {
                timeTrackingRepo.upsert(timeEntryDocument(document)).getOrThrow()
            }

            DocType.Profile -> {
                // A profile document carries its own tombstone, so the write is one
                // decision rather than two: a document without a tombstone creates or
                // updates the profile, and a document with one removes it. The
                // repository owns that difference, because the removal of a profile
                // is a removal of a namespace — with its content — and not the write
                // of a row.
                // The failure is thrown rather than returned: the pull path reads a
                // thrown write as "not applied, and maybe later" and holds the cursor
                // there, and a profile that was not written is exactly that.
                profileRepo.applyRemote(profileDocument(document)).getOrThrow()
            }
        }
    }

    /**
     * The document as a profile document.
     *
     * The server's row carries the fields the server writes and the two the model
     * cannot do without, and the model reads them as they are. A profile's own row
     * is **not** merged with the local one: a profile is a namespace, and a namespace
     * is either there or not — there is no half a profile, and no field of it that a
     * device may fill in from the row it already holds.
     */
    private fun profileDocument(document: JsonObject): ProfileDocument {
        // Legacy profile rows could have a NULL emoji, which the migrated document
        // preserves as JSON null. The local entity stores a non-null string, so
        // normalize only at the decode boundary instead of changing server data.
        val normalized =
            if (document["emoji"] is kotlinx.serialization.json.JsonNull) {
                document + ("emoji" to JsonPrimitive(""))
            } else {
                document
            }
        return StableJson.decodeFromString(serializer<ProfileDocument>(), normalized.toString())
    }

    /**
     * The document as a task document: the row, and the parts the sender spoke about.
     *
     * A document carries the fields the sending device knew about. A device that
     * predates the tags sends no `tags` key; a device that predates the
     * dependencies sends no `dependsOn` key. A key that is **absent** is not a
     * claim that the part is empty — it is the absence of a claim — and reading
     * it as an empty list would take the tags off every task this device pulls.
     *
     * The parts the document does not carry stay `null`, and the pull leaves them
     * alone. The key names come from the model itself, so a rename of the wire
     * field cannot leave this check behind.
     *
     * The row is read against the row that is already here: where the document
     * speaks, it wins; where it says nothing, the local row keeps saying what it
     * says. A device that predates the series sends no `seriesId` key, and
     * writing that absence as "no series" would take the task out of its series
     * on this device — an invisible deletion, because the row is written and the
     * pull reports success. See `mergeWithLocalRow` and
     * `docs/decisions/2026-10-23-the-row-keeps-what-the-document-does-not-say.md`.
     */
    private suspend fun taskDocument(document: JsonObject): TaskDocument {
        // The keys are read before the decode, because after it the two cases
        // are the same task: the fields the model cannot do without have
        // defaults, and the difference between "no tags" and "no claim about
        // the tags" is gone.
        val carriesTags = document.containsKey(TAGS_WIRE_NAME)
        val carriesDependencies = document.containsKey(BLOCKED_BY_WIRE_NAME)
        // The parts live outside the row — they are cross-reference tables, not
        // columns — so the row does not speak about them and the merge leaves
        // those keys to the document alone.
        val task =
            mergedRow(
                document = document,
                read = { id: String -> taskRepo.get(TaskId.fromString(id)) },
                toJson = { task: Task ->
                    JsonObject(task.toJson().filterKeys { it !in PARTS_OUTSIDE_THE_ROW })
                },
                decode = { merged -> StableJson.decodeFromString(serializer<Task>(), merged.toString()) },
            )
        return TaskDocument(
            task = task,
            tags = if (carriesTags) task.tags else null,
            blockedBy = if (carriesDependencies) task.blockedBy else null,
        )
    }

    /**
     * The document as a note, read against the row that is already here.
     *
     * The same rule as the task's: the document wins wherever it speaks, and
     * where it says nothing the note that is already here keeps saying what it
     * says. A note document from a device that predates a field carries no key
     * for it, and writing that absence as "no body" would empty the note on this
     * device — silently, because the note is written whole.
     */
    private suspend fun noteDocument(document: JsonObject): Note =
        mergedRow(
            document = document,
            read = { id: String -> noteRepo.get(NoteId.fromString(id)) },
            toJson = { note: Note -> note.toJson() },
            decode = { merged -> StableJson.decodeFromString(serializer<Note>(), merged.toString()) },
        )

    /**
     * The document as a project, read against the row that is already here.
     *
     * The same rule as the task's and the note's: the document wins wherever it
     * speaks, and where it says nothing the project that is already here keeps
     * saying what it says. A project document from a device that predates a
     * field carries no key for it, and writing that absence as the model's
     * default would empty the field on this device — silently, because the
     * project is written whole.
     *
     * The inheritance is not a field of the row: it lives in a cross-reference
     * table, and the row that is read cannot see it. So the merge leaves the
     * key alone — the local row makes no claim about the inheritance — and the
     * claim the document makes about it travels beside the project.
     */
    private suspend fun projectDocument(document: JsonObject): ProjectDocument {
        // The key is read before the decode, because after it the two cases are
        // the same project: the field the model cannot do without has a default,
        // and the difference between "inherits nothing" and "says nothing about
        // the inheritance" is gone.
        val carriesInheritance = document.containsKey(INHERITED_TAG_GROUP_IDS_WIRE_NAME)
        val project =
            mergedRow(
                document = document,
                read = { id: String -> projectRepo.get(ProjectId.fromString(id)) },
                toJson = { project: Project ->
                    JsonObject(project.toJson().filterKeys { it != INHERITED_TAG_GROUP_IDS_WIRE_NAME })
                },
                decode = { merged -> StableJson.decodeFromString(serializer<Project>(), merged.toString()) },
            )
        return ProjectDocument(
            project = project,
            inheritedTagGroupIds = if (carriesInheritance) project.inheritedTagGroupIds else null,
        )
    }

    /** The document as a tag, read against the row that is already here. */
    private suspend fun tagDocument(document: JsonObject): Tag =
        mergedRow(
            document = document,
            read = { id: String -> tagRepo.get(TagId.fromString(id)) },
            toJson = { tag: Tag -> tag.toJson() },
            decode = { merged -> StableJson.decodeFromString(serializer<Tag>(), merged.toString()) },
        )

    /** The document as a tag group, read against the row that is already here. */
    private suspend fun tagGroupDocument(document: JsonObject): TagGroup =
        mergedRow(
            document = document,
            read = { id: String -> tagGroupRepo.get(TagGroupId.fromString(id)) },
            toJson = { group: TagGroup -> group.toJson() },
            decode = { merged -> StableJson.decodeFromString(serializer<TagGroup>(), merged.toString()) },
        )

    /** The document as a time entry, read against the row that is already here. */
    private suspend fun timeEntryDocument(document: JsonObject): TimeEntry =
        mergedRow(
            document = document,
            read = { id: String ->
                timeTrackingRepo.get(TimeEntryId.fromString(id), currentUser.scopedUserId.value)
            },
            toJson = { entry: TimeEntry -> entry.toJson() },
            decode = { merged -> StableJson.decodeFromString(serializer<TimeEntry>(), merged.toString()) },
        )

    /**
     * The document as a row of the type it names, read against the row that is
     * already here.
     *
     * The document wins wherever it speaks. Where it says nothing, the row that
     * is already here keeps saying what it says: a field the document does not
     * carry is not a claim that the field is empty, and an empty field is a
     * deletion.
     *
     * The row that is read is this profile's row, and the document is read
     * against a row only when it belongs to this profile. A document of another
     * profile is not read against anything: a row is keyed by its id alone, so
     * a foreign document that names an id this device holds lands on this
     * profile's row, and the row of this profile must not fill it.
     *
     * @param document the document that arrived — it wins wherever it speaks.
     * @param read how to read the row the document is about, by its id.
     * @param toJson how the row writes itself — the same names the document uses.
     * @param decode how the merged document becomes a row.
     */
    private suspend fun <T> mergedRow(
        document: JsonObject,
        read: suspend (String) -> T?,
        toJson: (T) -> JsonObject,
        decode: (JsonObject) -> T,
    ): T {
        val id = (document["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val row = if (id != null && belongsToThisProfile(document)) read(id) else null
        return decode(mergeWithLocalRow(document, row?.let(toJson)))
    }

    /**
     * Whether the document belongs to the profile this device is signed in to.
     *
     * A document that names no owner is a document that says nothing about it,
     * and the row is read for it — the read is scoped to this profile anyway.
     */
    private suspend fun belongsToThisProfile(document: JsonObject): Boolean {
        val owner = (document["userId"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return true
        return owner == currentUser.scopedUserId.value.value
    }

    /**
     * Soft-deletes the row of [type] with [id].
     *
     * This is the delete of the app's own runtime, and it lands in the namespace
     * this device writes into — the namespace of the profile the device works in.
     * The published engine's path is [deleteInScope], which binds the delete to the
     * scope of the event it applies; the two are kept apart on purpose, because the
     * legacy runtime reads its scope from the coroutine context it installs and has
     * no scope to hand over. See ADR
     * `2026-12-27-the-app-composes-the-published-sync-engine.md`.
     *
     * Every repository reached here makes this a soft delete — `TaskRepositoryImpl`
     * delegates to `softDelete`, the rest call `softDeleteForUser` — which is what
     * keeps the trash item on a receiving device. That is a property of those
     * repositories and not of this dispatch, and nothing here checks it: a new synced
     * type whose `delete` were a genuine hard delete would silently remove the row,
     * trash and all, on every other device. `SyncedEntityDeleteIsSoftTest` reads
     * [supportedTypes] and checks each repository it names. See #195.
     *
     * The one exception is the **profile**: a profile is a namespace of the account,
     * and a namespace has no trash — there is nothing to restore it from and no row
     * of it that may be kept under a tombstone. Its delete removes the profile and
     * its content, and the gate is taught that exception by name rather than left to
     * pass by accident.
     */
    suspend fun delete(
        type: DocType,
        id: String,
    ): Result<Unit> = deleteRow(type, id)

    /**
     * Soft-deletes the row of [type] with [id], in the scope of the event.
     *
     * ## Why the scope decides, and not the session
     *
     * The repositories resolve the owner of a row themselves: the row of an ordinary
     * document belongs to the scoped user id of the profile this device works in, and
     * the row of a profile document belongs to the account of the session. A delete
     * that does not say which scope it belongs to therefore deletes *in the namespace
     * the device works in now* — and when the profile changed under the cycle that
     * delivered the event, that is not the namespace the event is about.
     *
     * The lease does not answer this. The lease says that the incarnation of the
     * scope is still the live one; it says nothing about which namespace a delete
     * lands in. Those are two different invariants, and only one of them is the
     * lease's.
     *
     * So the delete is bound to the scope of the event, and it is refused when the
     * write would land in another namespace. A refused delete changes nothing: the
     * event is not applied, the cursor holds, and the event is offered again in the
     * cycle of the scope it belongs to.
     *
     * ## The binding is in the mutation, and not only in the check
     *
     * A check that compares the scope with the identity of the device is a *reading*,
     * and a reading is a moment: between it and the mutation the profile can change,
     * and then the mutation lands in the namespace the device works in *now* — the row
     * of another profile goes away, and the event that named it is reported as
     * applied. A transaction does not close that window: a transaction is about the
     * database, and the identity that decides the namespace lives in the process.
     * The lease does not close it either — the lease says that the incarnation of the
     * scope is still the live one, and a profile switch does not have to invalidate
     * the lease of the old profile.
     *
     * So the namespace travels *into* the mutation: the delete names the owner its
     * scope resolves to, and the row is found by that owner in the where clause. The
     * delete either takes the row of the namespace it names or changes nothing, and
     * a delete that matched no row is refused rather than reported as applied.
     *
     * The check that is left is the early refusal — this device does not write into
     * that namespace at all — and it is a refusal, not a redirection: it never sends
     * a delete to another namespace.
     *
     * ## The delete of an event queues nothing
     *
     * This is the apply of a delete that **arrived**: the server's own event, and
     * not the user's action. The server already holds the delete, so a patch queued
     * on the way in would travel back as an echo of it under a new identity — the
     * account would see a change that nobody asked for, and every delivery of the
     * event would make another one. The namespace-bound delete therefore changes the
     * local state of the namespace and stops there.
     *
     * The user's own delete is a different operation: it announces itself to the
     * server, and it queues its patch exactly as it always did.
     *
     * @param scope the scope the event was accepted for.
     */
    suspend fun deleteInScope(
        type: DocType,
        id: String,
        scope: SyncScope,
    ): Result<Unit> {
        val owner =
            ownerOfScope(type, scope)
                ?: return Result.failure(
                    ForeignScopeWriteException(
                        "the delete of $id belongs to the account scope of " +
                            "${scope.ownerId}, and a document of type $type has no namespace there",
                    ),
                )
        if (!writesInto(type, scope)) {
            return Result.failure(
                ForeignScopeWriteException(
                    "the delete of $id belongs to the scope ${scope.ownerId}/${scope.profileId}, " +
                        "and this device writes into another one",
                ),
            )
        }
        return deleteRow(type, id, owner)
    }

    /**
     * Whether a write for [scope] lands in the namespace this device writes into.
     *
     * An ordinary document belongs to the profile of the scope, and a profile
     * document belongs to the account of the scope — the same two namespaces the
     * repositories write into.
     *
     * ## The identity is read live, and not from the cache
     *
     * The check asks a question about *now*: does this device write into the
     * namespace of the scope, at the moment the event is applied? The cached
     * identity (`currentUser.scopedUserId` / `currentUser.userId`) cannot answer
     * it: those are `StateFlow`s that are seeded at construction and corrected by
     * a collector that runs asynchronously, so right after a profile or account
     * switch they still report the **previous** identity — up to one dispatch
     * late. That window is harmless for a write driven by a UI action and it is
     * not harmless here: the check runs inside an asynchronous sync cycle, which
     * is exactly where a stale read decides that a delete of an old scope may go
     * ahead. So the identity is read from the live derivations
     * (`liveScopedUserId` / `liveLocalUserId`), which answer with the truth at
     * subscription time.
     *
     * ## What this reading does not promise
     *
     * A live read is not an atomic one: the identity can change between this
     * check and the mutation that follows it, and no reading of a flow closes
     * that window — the identity lives in the process, not in the database, so a
     * Room transaction cannot make the two one thing. This check is therefore the
     * *early refusal*, and the namespace-bound mutation (`deleteInNamespace` with
     * the owner the scope resolves to) is what actually keeps the delete inside
     * the namespace of the event. Neither of the two replaces the other: the check
     * refuses a delete this device has no business making, and the mutation
     * cannot be redirected into another namespace.
     */
    private suspend fun writesInto(
        type: DocType,
        scope: SyncScope,
    ): Boolean {
        val target =
            if (type.isAccountScoped) {
                UserId.fromString(scope.ownerId)
            } else if (scope.isAccountScoped) {
                // The account scope holds the profile documents and nothing else,
                // so an ordinary document has no namespace there.
                return false
            } else {
                scopedUserIdFor(ProfileId.fromString(scope.profileId), UserId.fromString(scope.ownerId))
            }
        val active =
            if (type.isAccountScoped) {
                currentUser.liveLocalUserId.first()
            } else {
                currentUser.liveScopedUserId.first()
            }
        return target == active
    }

    /**
     * The delete of one row, in the namespace this device writes into.
     *
     * Every repository reached here makes this a soft delete — `TaskRepositoryImpl`
     * delegates to `softDelete`, the rest call `softDeleteForUser` — which is what
     * keeps the trash item on a receiving device. That is a property of those
     * repositories and not of this dispatch, and nothing here checks it: a new synced
     * type whose `delete` were a genuine hard delete would silently remove the row,
     * trash and all, on every other device. `SyncedEntityDeleteIsSoftTest` reads
     * [supportedTypes] and checks each repository it names. See #195.
     *
     * The one exception is the **profile**: a profile is a namespace of the account,
     * and a namespace has no trash — there is nothing to restore it from and no row
     * of it that may be kept under a tombstone. Its delete removes the profile and
     * its content, and the gate is taught that exception by name rather than left to
     * pass by accident.
     */
    private suspend fun deleteRow(
        type: DocType,
        id: String,
        owner: UserId? = null,
    ): Result<Unit> =
        if (owner == null) {
            // The delete of the app's own runtime: the namespace is the one this
            // device works in, and the repository resolves it at the moment of the
            // call. The legacy runtime reads its scope from the coroutine context
            // it installs and has none to hand over.
            when (type) {
                DocType.Task -> taskRepo.delete(TaskId.fromString(id))

                DocType.Note -> noteRepo.delete(NoteId.fromString(id))

                DocType.Project -> projectRepo.delete(ProjectId.fromString(id))

                DocType.Tag -> tagRepo.delete(TagId.fromString(id))

                DocType.TagGroup -> tagGroupRepo.delete(TagGroupId.fromString(id))

                DocType.TimeEntry -> timeTrackingRepo.delete(TimeEntryId.fromString(id))

                // A profile is a namespace, not a document: there is no trash for a
                // namespace, so the delete is a real one — with the profile's content.
                // The gate `SyncedEntityDeleteIsSoftTest` knows this one exception and
                // says so.
                DocType.Profile -> profileRepo.delete(ProfileId.fromString(id))
            }
        } else {
            // The delete of a scope: the namespace is named here and not read by the
            // repository, so the row is found by the owner the scope resolves to —
            // either the row of that namespace goes, or nothing changes.
            when (type) {
                DocType.Task -> taskRepo.deleteInNamespace(TaskId.fromString(id), owner)

                DocType.Note -> noteRepo.deleteInNamespace(NoteId.fromString(id), owner)

                DocType.Project -> projectRepo.deleteInNamespace(ProjectId.fromString(id), owner)

                DocType.Tag -> tagRepo.deleteInNamespace(TagId.fromString(id), owner)

                DocType.TagGroup -> tagGroupRepo.deleteInNamespace(TagGroupId.fromString(id), owner)

                DocType.TimeEntry -> timeTrackingRepo.deleteInNamespace(TimeEntryId.fromString(id), owner)

                // A profile is a namespace, not a document: there is no trash for a
                // namespace, so the delete is a real one — with the profile's content.
                // The gate `SyncedEntityDeleteIsSoftTest` knows this one exception and
                // says so.
                DocType.Profile -> profileRepo.deleteInNamespace(ProfileId.fromString(id), owner)
            }
        }
}

/**
 * The namespace the row of [type] belongs to in [scope].
 *
 * An ordinary row belongs to the profile of the scope — the scoped id of that
 * profile under the account of the scope — and a profile document belongs to the
 * **account** itself, because a profile is a namespace of the account rather than
 * of one of its profiles. An ordinary row has no namespace in the account scope:
 * the account scope holds the profile documents and nothing else, so there is
 * nothing an ordinary row of [scope] could be in.
 */
private fun ownerOfScope(
    type: DocType,
    scope: SyncScope,
): UserId? =
    if (type.isAccountScoped) {
        UserId.fromString(scope.ownerId)
    } else if (scope.isAccountScoped) {
        null
    } else {
        scopedUserIdFor(ProfileId.fromString(scope.profileId), UserId.fromString(scope.ownerId))
    }

/**
 * A task document whose row the write path must not store.
 *
 * The pull path has one of these: a rule on a row with no series id. It is not a
 * storage failure and not a decode failure — the document is readable, and the
 * same bytes will arrive again on every delivery. [PullEventHandler] turns it
 * into a skip, so the cursor advances; retrying it would wedge the account.
 */
internal class InadmissibleTaskDocumentException(message: String) : RuntimeException(message)

/**
 * A write that belongs to a scope this device does not write into.
 *
 * The delete of a pulled document is bound to the scope of the event: the row it
 * removes belongs to the profile of that scope, and a delete that landed in another
 * namespace would take a row of another profile away — or, for a profile document,
 * the profile of this account. The write is refused instead of redirected: the row of
 * the other profile stays, and the event of this scope is offered again in the cycle
 * of the scope it belongs to.
 */
internal class ForeignScopeWriteException(message: String) : IllegalStateException(message)

/**
 * The keys of the parts of a task document that live outside the row.
 *
 * The tags and the blocking edges are not columns of the row — they live in
 * cross-reference tables, and their claims are their own business. So the
 * local row does not speak about them here: the merge leaves those keys to the
 * document alone, and a document that carries no `tags` key is still a
 * document that carries no `tags` key afterwards.
 *
 * The row itself is a different matter — see
 * `docs/decisions/2026-10-23-the-row-keeps-what-the-document-does-not-say.md`.
 */
private val PARTS_OUTSIDE_THE_ROW = setOf(TAGS_WIRE_NAME, BLOCKED_BY_WIRE_NAME)

/** The wire name of the row's own key — the one field of the four the server stores as a column. */
private const val ID_WIRE_NAME = "id"

/** The wire name of the row's owner — the account the server keeps the row for. */
private const val OWNER_WIRE_NAME = "userId"
