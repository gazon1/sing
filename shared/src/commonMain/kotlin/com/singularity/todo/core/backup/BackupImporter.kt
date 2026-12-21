package com.singularity.todo.core.backup

import co.touchlab.kermit.Logger
import com.singularity.todo.core.attachments.AttachmentDao
import com.singularity.todo.core.attachments.AttachmentEntity
import com.singularity.todo.core.attachments.AttachmentStorage
import com.singularity.todo.core.attachments.annotation.AttachmentAnnotationDao
import com.singularity.todo.core.attachments.annotation.AttachmentAnnotationEntity
import com.singularity.todo.core.database.AgendaViewDao
import com.singularity.todo.core.database.AgendaViewEntity
import com.singularity.todo.core.database.ChecklistDao
import com.singularity.todo.core.database.ChecklistItemEntity
import com.singularity.todo.core.database.NoteDao
import com.singularity.todo.core.database.NoteEntity
import com.singularity.todo.core.database.ProfileDao
import com.singularity.todo.core.database.ProfileEntity
import com.singularity.todo.core.database.ProjectDao
import com.singularity.todo.core.database.ProjectEntity
import com.singularity.todo.core.database.ProjectInheritedTagGroupCrossRef
import com.singularity.todo.core.database.ProjectInheritedTagGroupDao
import com.singularity.todo.core.database.ProjectReminderDao
import com.singularity.todo.core.database.ProjectReminderEntity
import com.singularity.todo.core.database.ReminderDao
import com.singularity.todo.core.database.SavedSearchDao
import com.singularity.todo.core.database.SavedSearchEntity
import com.singularity.todo.core.database.TagDao
import com.singularity.todo.core.database.TagEntity
import com.singularity.todo.core.database.TagGroupDao
import com.singularity.todo.core.database.TagGroupEntity
import com.singularity.todo.core.database.TaskDao
import com.singularity.todo.core.database.TaskDependencyCrossRef
import com.singularity.todo.core.database.TaskEntity
import com.singularity.todo.core.database.TaskReminderEntity
import com.singularity.todo.core.database.TaskTagCrossRef
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.files.FileSourceFactory
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.core.tasks.TasksSettingsRepository
import com.singularity.todo.feature.ai.chat.data.ChatConversationDao
import com.singularity.todo.feature.ai.chat.data.ChatConversationEntity
import com.singularity.todo.feature.ai.chat.data.ChatMessageDao
import com.singularity.todo.feature.ai.chat.data.ChatMessageEntity
import com.singularity.todo.feature.ai.chat.data.ChatOwnerRow
import com.singularity.todo.feature.timetracking.data.TimeEntryDao
import com.singularity.todo.feature.timetracking.data.TimeEntryEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Reads an archive back.
 *
 * The repository's half of the contract with the importer: it asks for an archive at a
 * path and gets a result. The port exists so the repository can be tested without the
 * importer's twenty-odd database dependencies — a repository that cannot be tested is a
 * repository whose decisions nobody checks.
 */
interface ArchiveImporter {
    /** Restores the archive at [options]'s source path. */
    suspend fun import(options: ImportOptions): Result<RestoreResult>
}

/**
 * Reads an archive back into the database.
 *
 * ## The timestamps of a restored row
 *
 * A restored row keeps the **source** timestamps: the `created_at` and the
 * `updated_at` the archive carries. The restore time is not written over them
 * — the row was not changed by the restore, it was copied, and the archive
 * already says when the person last changed it.
 *
 * What the restore does reset is the *engine's* state of the row: the sync
 * columns come back empty (`SyncColumns()`), so a restored row is a local
 * change the sync engine pushes. The engine's clock is the HLC, not
 * `updated_at`, and the HLC is minted by the push — so the source's
 * `updated_at` says nothing about the row's place in the sync order.
 *
 * The alternative — stamping every restored row with the restore time — is
 * what this importer used to do, and it cost the person the order their
 * content had: the full-text search and the related-task picker both read
 * `ORDER BY updated_at DESC`, and after a restore every row looked equally
 * fresh. The chat transcript already kept its timestamps, and the test that
 * says so is the oldest witness of the contract.
 *
 * See `docs/decisions/2026-12-09-a-restored-row-keeps-its-source-timestamps.md`.
 */
class BackupImporter(
    private val log: Logger,
    private val taskDao: TaskDao,
    private val noteDao: NoteDao,
    private val projectDao: ProjectDao,
    private val tagDao: TagDao,
    private val reminderDao: ReminderDao,
    private val projectReminderDao: ProjectReminderDao,
    private val checklistDao: ChecklistDao,
    private val tagGroupDao: TagGroupDao,
    private val projectTagGroupDao: ProjectInheritedTagGroupDao,
    private val savedSearchDao: SavedSearchDao,
    private val timeEntryDao: TimeEntryDao,
    private val profileDao: ProfileDao,
    private val agendaViewDao: AgendaViewDao,
    private val attachmentDao: AttachmentDao,
    private val annotationDao: AttachmentAnnotationDao,
    private val chatConversationDao: ChatConversationDao,
    private val chatMessageDao: ChatMessageDao,
    private val attachmentStorage: AttachmentStorage,
    private val codec: BackupCodec,
    private val createFileSource: FileSourceFactory,
    private val tasksSettings: TasksSettingsRepository,
    /**
     * The transaction the restore runs in.
     *
     * The importer used to take the database and decide for itself whether to
     * open a transaction - and a caller that passed nothing got a restore
     * without one. A restore that can lose its atomicity is a restore nobody
     * can reason about, so the boundary is a parameter: the caller says which
     * transaction the restore runs in, and there is no way to say "none".
     */
    private val unitOfWork: UnitOfWork,
) : ArchiveImporter {
    private val json = StableJson

    /**
     * Restores the archive, and the changes that follow it.
     *
     * ## What a restore is, now
     *
     * An archive may be a **chain**: a base and the changes that follow it. The
     * base is imported first and every change is applied after it, in order —
     * through the **same** code path the base goes through, because a change is
     * a set of whole rows, and applying a set of whole rows is what the base is.
     *
     * The result counts the **merged** state, not the base's: a restore that
     * reports the base's numbers says less than the account that was restored.
     */
    override suspend fun import(options: ImportOptions): Result<RestoreResult> =
        runCatchingCancellable {
            // 1. Read zip — use FileSource so content:// URIs from SAF work on Android
            val read = codec.importFromSource(createFileSource(options.sourcePath)).getOrThrow()

            // 2. Validate manifest
            val manifest: BackupManifest = readManifest(read.manifestBytes)

            // 3. Where the payload is.
            //
            // The manifest says which encoding the payload is in, and the
            // container version says which entry carries it: `payload.pb` in an
            // archive of v2, `payload.json` in an archive of v1 — the one the
            // rollout wrote its Protobuf under. The entry is not guessed and
            // the bytes are not sniffed: an archive that does not carry the
            // entry its manifest promises is refused, and an archive that
            // carries both names is refused as the ambiguous thing it is.
            val payloadBytes: ByteArray = BackupPayloadLocator.payloadBytes(manifest, read.payloadEntries)
            BackupDomain.validateManifest(manifest, payloadBytes).getOrThrow()

            // 4. Decode payload — route by explicit manifest metadata, never guess.
            val payload: BackupPayload = BackupPayloadReader.decode(manifest, payloadBytes)

            // 5. Apply migrations if needed
            val migrated = migratePayload(payload, payloadBytes)

            // 6. The manifest's counts against the payload's own rows.
            //
            // The manifest says how many rows of each kind the archive
            // carries, and the payload is the rows. The two have to agree: an
            // archive that does not hold together is refused here, before the
            // first row of it is written, and the account is left exactly as
            // it was found.
            BackupDomain.validateCounts(manifest, migrated)

            // 7. Fail-closed validation of the whole chain BEFORE any write.
            //
            // The base is already decoded and migrated above. The changes are
            // decoded and migrated here, outside the transaction, so a corrupt
            // or schema-incompatible entry fails the whole import before a single
            // row is touched — the previous data stays intact (no partial apply).
            // shortcut: validation is structural/decode only; per-row constraints
            // are still enforced at apply time, upgrade when per-row pre-checks
            // become a requirement.
            val decodedChanges =
                options.entries.map { entry ->
                    val delta = json.decodeFromString(BackupDelta.serializer(), entry.decodeToString())
                    migratePayload(delta.payload, json.encodeToString(delta.payload).encodeToByteArray())
                }

            // 8. The base, and the changes that follow it.
            //
            // The base goes in first and the changes go in after it, in order.
            // Both go in through the same path: a change carries whole rows, and
            // whole rows are what the base carries too.
            // What the account already holds, when the caller asked for it to be
            // kept. Read once, before anything is written: "already there" is the
            // state the restore found, not the archive's own earlier entry — the
            // base and the changes behind it stay one story, in their own order.
            // The snapshot is read before the files are planned, so the plan of
            // the files and the filter of the rows are made against the same
            // answer.
            val kept = BackupKeptRows()
            // The files this restore is about to write, and the copies of the
            // ones the account already has. SQLite's rollback does not reach
            // the disk, so a restore that fails has to give the files back
            // itself - and a file the account had is put back the way it was.
            //
            // The copies are taken inside the transaction, right before the
            // files are written. A copy is a snapshot of the file as the
            // account has it, and the account has it as the last restore that
            // landed left it: a snapshot taken before the transaction can be
            // a snapshot of a file another restore has replaced in the
            // meantime, and the restore that fails would put that stale file
            // back where the account's newest one was.
            val (outcome, merged) =
                AttachmentStorage.pathLock.withLock {
                    var attachmentPlan: RestoreAttachmentPlan? = null
                    // The compensation belongs where it runs on both paths: a
                    // cancellation and a commit that did not make it are not less
                    // of a failure than an exception in the middle of the chain.
                    var landed = false
                    try {
                        val applied =
                            unitOfWork.write {
                                applyChain(
                                    options = options,
                                    migrated = migrated,
                                    decodedChanges = decodedChanges,
                                    attachments = read.attachments,
                                    kept = kept,
                                    // The plan of the files is handed over the
                                    // moment it is made: the copies it takes
                                    // belong to the account, and the account
                                    // gets them back when the restore does not
                                    // land.
                                    onFilesPlanned = { plan -> attachmentPlan = plan },
                                )
                            }
                        landed = true
                        applied
                    } finally {
                        withContext(NonCancellable) {
                            val plan = attachmentPlan
                            if (plan != null) {
                                if (landed) {
                                    plan.release(attachmentStorage, log, lockPaths = false)
                                } else {
                                    plan.giveBack(attachmentStorage, log, lockPaths = false)
                                }
                            }
                        }
                    }
                }

            clearSeriesRepairMarker(options.targetUserId.value, tasksSettings, log)

            RestoreResult(
                manifest = manifest,
                entityCounts = BackupDomain.countsOf(merged),
                restoredAttachmentCount = outcome.restored,
                missingAttachmentIds = outcome.missing,
                keptEntityCounts = kept.counts(),
            )
        }

    /**
     * The chain written into the database, and the state it merged into.
     *
     * The base goes in first and every change goes in after it, through the
     * same path: a change carries whole rows, and whole rows are what the base
     * carries too. What the account already holds, when the caller asked for it
     * to be kept, is read once, before anything is written - and before the
     * files of the restore are planned, because the plan needs the same
     * answer: the files that are written are the files of the rows the
     * account does not hold.
     *
     * The plan of the files is made here, before the first row of the chain
     * is written, and it is handed over through [onFilesPlanned]: the copies
     * it takes belong to the account, and the account gets them back when the
     * restore does not land.
     */
    private suspend fun applyChain(
        options: ImportOptions,
        migrated: BackupPayload,
        decodedChanges: List<BackupPayload>,
        attachments: Map<String, ByteArray>,
        kept: BackupKeptRows,
        onFilesPlanned: (RestoreAttachmentPlan) -> Unit,
    ): Pair<AttachmentOutcome, BackupPayload> {
        val ownerId = options.ownerId ?: options.ownerUserId
        val targetUser = options.targetUserId
        // The chat transcript is checked against the rows the account holds
        // before the first row of the chain is written: the ids of the chat
        // tables are the primary key on their own, so a row of another profile
        // can stand where the archive's row wants to be. A restore that wrote
        // over it would move another profile's transcript into this one, so the
        // restore refuses — and it refuses here, inside the transaction and
        // over the whole chain, before anything is written at all.
        assertChatOwnership(
            chatConversationDao = chatConversationDao,
            chatMessageDao = chatMessageDao,
            payloads = listOf(migrated) + decodedChanges,
            targetUserId = targetUser,
        )
        // The snapshot of the rows the account holds. It is read before the
        // files are planned, because the plan needs it: the files the restore
        // writes are the files of the rows that are NOT held. See the ADR of
        // 2026-12-16.
        val existing =
            if (options.keepExistingRows) {
                // The chat messages are read once: the ids the filter matches
                // on and the places the account holds are one read of one
                // table, and a snapshot read twice is two snapshots.
                val chatMessages = chatMessageDao.listAllForUser(targetUser.value)
                existingRows(
                    taskDao = taskDao,
                    ids = existingRowKeys(targetUser, ownerId, chatMessages),
                    chatMessages = chatMessages,
                    userId = targetUser,
                )
            } else {
                null
            }
        val plan =
            planRestoreFiles(
                attachmentStorage,
                migrated,
                attachments,
                log,
                lockPaths = false,
                // The attachments the account holds keep their files, so they
                // are not reserved: a copy of a file the restore is not going
                // to write can only fail the restore over nothing.
                keptAttachmentIds = existing?.ids?.get(BackupEntityKind.ATTACHMENTS).orEmpty(),
            )
        onFilesPlanned(plan)
        planChainExclusions(migrated, decodedChanges, existing, kept)
        // The rows that are still there when the chain has run.
        // Every reference the restore writes is resolved against this set —
        // the rule and the decision for each kind of reference are with
        // [BackupWriteTargets].
        val targets =
            writeTargets(
                payloads = listOf(migrated) + decodedChanges,
                userId = targetUser,
                existing = existing,
                kept = kept,
            )
        val outcome =
            applyPayload(
                migrated,
                targetUser,
                ownerId,
                attachments,
                targets,
                existing,
                kept,
            )
        var merged = migrated
        for (changePayload in decodedChanges) {
            applyPayload(
                changePayload,
                targetUser,
                ownerId,
                emptyMap(),
                targets,
                existing,
                kept,
            )
            merged = merge(merged, changePayload)
        }
        return outcome to merged
    }

    /**
     * The rows of [payload], written into the database.
     *
     * ## The one path
     *
     * The base of a chain and every change in it come through here. That is
     * deliberate: a restore that applies the base one way and the changes
     * another way is a restore with two sets of rules, and the change is the
     * part nobody tested.
     *
     * LAYER EXCEPTION — this writes DAOs directly instead of going through
     * repositories, and that is deliberate rather than an oversight.
     *
     * Every user-scoped repository resolves its target from the *ambient*
     * profile (`ProfileAwareCurrentUser.scopedUserId`) and its writes are
     * constrained to that user: `assertCanWrite` rejects a foreign `userId`,
     * and the `*ForUser` DAO queries filter on it. An import, by contrast,
     * targets an arbitrary `options.targetUserId` — restoring a backup on
     * behalf of another account is the whole point of the feature. Routing
     * this through the repositories would either be rejected by the guard or
     * would require temporarily switching the active profile, which is a
     * user-visible side effect for the duration of the import.
     *
     * It is also why the two unscoped `@Upsert` cross-ref methods in TaskDao
     * are retained: `upsertTagCrossRef` and `upsertDependency` have no
     * user-scoped counterpart because only this path needs them.
     *
     * Tracked as known debt in docs/decisions/2026-09-27-write-layer-soundness.md
     * (ledger #2). The proper resolution is a dedicated bulk-import port that
     * takes an explicit userId, not a pass through the ambient-scoped
     * repositories.
     */
    private suspend fun applyPayload(
        payload: BackupPayload,
        targetUserId: UserId,
        ownerId: UserId?,
        attachmentBytes: Map<String, ByteArray>,
        targets: BackupWriteTargets,
        existing: BackupExistingRows?,
        kept: BackupKeptRows,
    ): AttachmentOutcome {
        // The transcript of this payload is checked before the first row of
        // it is written. A payload that carries the same message twice — the
        // same id, or the same place in a conversation — cannot be written:
        // the importer resolves such a collision by taking the row that
        // stands in the way out, so the second message would delete the first
        // and the restore would succeed without saying that a message of the
        // archive was lost. The check is over this payload alone: the same id
        // in two payloads of one chain is a change, not a contradiction.
        assertChatTranscript(payload, chatConversationDao, targetUserId)
        // A restore that keeps existing rows narrows the payload before it is
        // applied, rather than branching inside every writer: the one path stays
        // one path, and what it writes is exactly what the account did not have.
        val applied = if (existing == null) payload else withoutExistingRows(payload, existing, kept)

        applyRows(applied, targetUserId, targets)
        applyLinks(applied, targets)
        applyViews(applied, targetUserId)
        applyGroups(applied, targetUserId, targets)
        savedSearchDao.applySavedSearches(applied.savedSearches, targetUserId)
        applyReminders(applied, targetUserId, targets)
        applyChecklistItems(applied.checklistItems, targets)
        applyTimeEntries(applied.timeEntries, targetUserId, targets)
        applyChat(applied, targetUserId)
        val attachments = applyAttachments(applied.attachments, targetUserId, attachmentBytes)

        // The removals go last, and they go last for the same reason the merge
        // puts them after the upserts: everything this payload carries is written
        // before anything is taken out. The link tables have no `user_id` of their
        // own, so their statements reach their row through the parent that owns
        // it — and a parent this payload has just written is alive, while one this
        // payload is about to remove would take the statement's guard with it and
        // leave the link behind.
        //
        // The removals come from `applied`, not from the payload as it arrived: a
        // restore that keeps existing rows has already dropped them, and reading
        // the original here would delete exactly the rows the person asked to keep.
        applyRemovals(applied.removals, targetUserId, ownerId, targets.tasks)

        return attachments
    }

    /**
     * The rows that are there when the chain has run, by kind.
     *
     * Every reference the restore writes is resolved against this set — a link
     * to a row that is not among them is a link to nothing. The set is the
     * state of the whole chain, not the state of one payload: a removal in a
     * later payload takes a row out of the base as well, and the base's
     * children are written before that removal is seen.
     *
     * The rows the account holds are in it: a restore is additive everywhere
     * but the removals, so a row the account has is there afterwards, and a
     * row the archive brings with it may name it.
     */
    private suspend fun writeTargets(
        payloads: List<BackupPayload>,
        userId: UserId,
        existing: BackupExistingRows?,
        kept: BackupKeptRows,
    ): BackupWriteTargets {
        val removalsApply = existing == null
        // The account's ids are read once: the keep-existing filter needs them
        // too, and a snapshot read twice is two snapshots.
        val account =
            existing?.ids
                ?: targetAccountIds(taskDao, noteDao, projectDao, tagDao, tagGroupDao, userId)
        return BackupWriteTargets(
            tasks =
                survivingTaskIds(
                    payloads = payloads,
                    removalsApply = removalsApply,
                    accountTaskIds = account[BackupEntityKind.TASKS].orEmpty(),
                ) - kept.excludedTasks(),
            notes = survivingIds(payloads, BackupEntityKind.NOTES, removalsApply, account),
            projects = survivingIds(payloads, BackupEntityKind.PROJECTS, removalsApply, account),
            tags = survivingIds(payloads, BackupEntityKind.TAGS, removalsApply, account),
            tagGroups = survivingIds(payloads, BackupEntityKind.TAG_GROUPS, removalsApply, account),
        )
    }

    /**
     * The rows the payload says are gone, taken out of the database.
     *
     * ## Why the restore deletes rows
     *
     * Everywhere else a restore is additive: the rows the archive holds are
     * written, and the rows the account already had are left alone. A removal is
     * the one statement that cannot be additive — the row has to go, or the
     * account keeps a task the person deleted on the other device.
     *
     * ## The order comes from the kinds
     *
     * The order the removals go in is a fact about the tables, and it is
     * declared next to the kinds: every kind says which phase it is removed in,
     * and the phases have an order of their own. This method reads that
     * declaration instead of the reader counting lines.
     *
     * See `docs/decisions/2026-10-27-the-removal-order-is-a-declaration.md`.
     */
    private suspend fun applyRemovals(
        removals: Map<BackupEntityKind, List<String>>,
        userId: UserId,
        ownerId: UserId?,
        survivingIds: Set<String>,
    ) {
        for (phase in BackupRemovalPhase.entries) {
            for (kind in phase.kinds) {
                removals[kind]?.forEach { key -> removeRow(kind, key, userId, ownerId, survivingIds) }
            }
        }
    }

    /**
     * One row of one kind, taken out of the table it belongs to.
     *
     * ## One kind, one statement
     *
     * Every kind is taken out of the table it belongs to, under the profile being
     * restored, by the statement that knows that table. There is no generic
     * "delete a row" here: a removal names a key, and only the table's own
     * statement knows what the key means.
     *
     * ## The keys
     *
     * A removal travels as a key — the key of the row that is not there any more
     * — so the link tables' keys, which are the pair of ids they join, are taken
     * apart again here.
     *
     * ## The `when` is exhaustive
     *
     * A kind this build does not know how to delete does not compile: the branch
     * for it is missing, and the compiler says so before a restore ever runs.
     */
    private suspend fun removeRow(
        kind: BackupEntityKind,
        key: String,
        userId: UserId,
        ownerId: UserId?,
        survivingIds: Set<String>,
    ) {
        when (kind) {
            BackupEntityKind.TASK_TAGS -> {
                val (taskId, tagId) = key.linkParts()
                taskDao.removeTagRefForUser(taskId, tagId, userId.value)
            }

            BackupEntityKind.TASK_DEPENDENCIES -> {
                val (taskId, dependsOnTaskId) = key.linkParts()
                taskDao.removeDependencyForUser(taskId, dependsOnTaskId, userId.value)
            }

            BackupEntityKind.CHECKLIST_ITEMS -> {
                checklistDao.deleteForUser(key, userId.value)
            }

            BackupEntityKind.PROJECT_TAG_GROUPS -> {
                val (projectId, tagGroupId) = key.linkParts()
                projectTagGroupDao.delete(projectId, tagGroupId, userId.value)
            }

            BackupEntityKind.ATTACHMENT_ANNOTATIONS -> {
                annotationDao.deleteForUser(key, userId.value)
            }

            BackupEntityKind.ATTACHMENTS -> {
                attachmentDao.deleteForUser(key, userId.value)
            }

            BackupEntityKind.AGENDA_VIEWS -> {
                agendaViewDao.delete(userId.value, key)
            }

            BackupEntityKind.SAVED_SEARCHES -> {
                savedSearchDao.delete(userId.value, key)
            }

            BackupEntityKind.TASK_REMINDERS -> {
                reminderDao.delete(key, userId.value)
            }

            BackupEntityKind.PROJECT_REMINDERS -> {
                projectReminderDao.delete(key, userId.value)
            }

            BackupEntityKind.TIME_ENTRIES -> {
                timeEntryDao.delete(key, userId.value)
            }

            BackupEntityKind.TAGS -> {
                tagDao.deleteForUser(key, userId.value)
            }

            BackupEntityKind.TAG_GROUPS -> {
                tagGroupDao.deleteForUser(key, userId.value)
            }

            BackupEntityKind.TASKS -> {
                taskDao.removeTaskRow(key, userId, survivingIds)
            }

            BackupEntityKind.NOTES -> {
                noteDao.deleteForUser(key, userId.value)
            }

            BackupEntityKind.PROJECTS -> {
                projectDao.deleteForUser(key, userId.value)
            }

            BackupEntityKind.CHAT_MESSAGES -> {
                chatMessageDao.deleteForUser(key, userId.value)
            }

            BackupEntityKind.CHAT_CONVERSATIONS -> {
                chatConversationDao.removeConversationRow(key, userId)
            }

            BackupEntityKind.PROFILES -> {
                profileDao.removeProfileRow(key, ownerId)
            }
        }
    }

    /**
     * The keys the account already holds, by kind.
     *
     * The kinds are read one by one out of an exhaustive `when`: a kind added
     * afterwards has no branch here, and the importer does not compile until it
     * has one. Before this was a `mapOf` of the kinds it knew about, and a kind
     * added afterwards was not in the map at all — so the keep-existing filter
     * saw no rows of that kind in the account, and the restore wrote the
     * archive's row over the account's row instead of keeping it.
     *
     * The key of a row is the rule of its kind — the id of the row, or the pair
     * of ids a join row joins — and it is the same rule the filter reads out of
     * [rowKeyOf], so the two agree on what "the row the account holds" means.
     */
    private suspend fun existingRowKeys(
        userId: UserId,
        ownerId: UserId?,
        chatMessages: List<ChatMessageEntity>,
    ): Map<BackupEntityKind, Set<String>> =
        BackupEntityKind.entries.associateWith { kind ->
            when (kind) {
                BackupEntityKind.TASKS -> {
                    taskDao.listAllForUser(userId.value).mapTo(mutableSetOf(), TaskEntity::id)
                }

                BackupEntityKind.NOTES -> {
                    noteDao.listAllForUser(userId.value).mapTo(mutableSetOf(), NoteEntity::id)
                }

                BackupEntityKind.PROJECTS -> {
                    projectDao.listAllForUser(userId.value).mapTo(mutableSetOf(), ProjectEntity::id)
                }

                BackupEntityKind.TAGS -> {
                    tagDao.listAllForUser(userId.value).mapTo(mutableSetOf(), TagEntity::id)
                }

                BackupEntityKind.TAG_GROUPS -> {
                    tagGroupDao.listAllForUser(userId.value).mapTo(mutableSetOf(), TagGroupEntity::id)
                }

                BackupEntityKind.PROJECT_TAG_GROUPS -> {
                    projectTagGroupDao.listAllForUser(userId.value).mapTo(mutableSetOf(), ::projectTagGroupKey)
                }

                BackupEntityKind.ATTACHMENTS -> {
                    attachmentDao.listAllForUser(userId.value).mapTo(mutableSetOf(), AttachmentEntity::id)
                }

                BackupEntityKind.ATTACHMENT_ANNOTATIONS -> {
                    annotationDao.listAllForUser(userId.value).mapTo(mutableSetOf(), AttachmentAnnotationEntity::id)
                }

                BackupEntityKind.TASK_TAGS -> {
                    taskDao.listAllTagsForUser(userId.value).mapTo(mutableSetOf(), ::taskTagKey)
                }

                BackupEntityKind.TASK_DEPENDENCIES -> {
                    taskDao.listAllDependenciesForUser(userId.value).mapTo(mutableSetOf(), ::taskDependencyKey)
                }

                BackupEntityKind.AGENDA_VIEWS -> {
                    agendaViewDao.listAllForUser(userId.value).mapTo(mutableSetOf(), AgendaViewEntity::id)
                }

                BackupEntityKind.TASK_REMINDERS -> {
                    reminderDao.listAllForUser(userId.value).mapTo(mutableSetOf(), TaskReminderEntity::id)
                }

                BackupEntityKind.PROJECT_REMINDERS -> {
                    projectReminderDao.listAllForUser(userId.value).mapTo(mutableSetOf(), ProjectReminderEntity::id)
                }

                BackupEntityKind.CHECKLIST_ITEMS -> {
                    checklistDao.listAllForUser(userId.value).mapTo(mutableSetOf(), ChecklistItemEntity::id)
                }

                BackupEntityKind.SAVED_SEARCHES -> {
                    savedSearchDao.listAllForUser(userId.value).mapTo(mutableSetOf(), SavedSearchEntity::id)
                }

                BackupEntityKind.TIME_ENTRIES -> {
                    timeEntryDao.listAllForUser(userId.value).mapTo(mutableSetOf(), TimeEntryEntity::id)
                }

                BackupEntityKind.PROFILES -> {
                    profilesOf(profileDao, ownerId).mapTo(mutableSetOf(), ProfileEntity::id)
                }

                BackupEntityKind.CHAT_CONVERSATIONS -> {
                    chatConversationDao.listAllForUser(userId.value).mapTo(mutableSetOf(), ChatConversationEntity::id)
                }

                BackupEntityKind.CHAT_MESSAGES -> {
                    chatMessages.mapTo(mutableSetOf(), ChatMessageEntity::id)
                }
            }
        }

    /**
     * The rows that carry the account itself: tasks, projects, notes and tags.
     *
     * The projects land before the notes because `notes.project_id` is a foreign key:
     * a note that belongs to a project the archive brings with it fails to insert
     * otherwise ("FOREIGN KEY constraint failed"). Tasks go first for the same reason.
     *
     * Every reference a row carries is resolved against the rows the restore
     * will write — the rule and the decision for each kind of reference are
     * with [BackupWriteTargets].
     */
    private suspend fun applyRows(
        payload: BackupPayload,
        userId: UserId,
        targets: BackupWriteTargets,
    ) {
        for (task in payload.tasks) {
            taskDao.upsert(
                task.withResolvedReferences(targets).toEntity(userId.value),
            )
        }
        for (project in payload.projects) {
            projectDao.upsert(
                project.withResolvedReferences(targets).toEntity(userId.value),
            )
        }
        for (note in payload.notes) {
            noteDao.upsert(
                note.withResolvedReferences(targets).toEntity(userId.value),
            )
        }
        // The tags, with names made unique the way the account's index demands.
        // `tags` carries a unique `(user_id, name_normalized)`, and two tags of the
        // same name are legitimate on the way in: a foreign backup can hold both,
        // and one of them may already be in the account under another id. The
        // second row keeps its id and its links and takes a numbered name;
        // dropping it would take the tasks tagged with it along.
        val owners =
            tagDao
                .listAllForUser(userId.value)
                .associateTo(HashMap()) { it.nameNormalized to it.id }
        for (tag in payload.tags) {
            var entity =
                tag.withResolvedReferences(targets).toEntity(userId.value)
            val owner = owners[entity.nameNormalized]
            if (owner != null && owner != entity.id) {
                val base = entity.name.trim()
                var n = 2
                // A re-import is stable: the row may already own the numbered
                // name an earlier restore gave it.
                while (owners["$base ($n)".lowercase()]?.let { it != entity.id } == true) n++
                val name = "$base ($n)"
                entity = entity.copy(name = name, nameNormalized = name.lowercase())
            }
            owners[entity.nameNormalized] = entity.id
            tagDao.upsert(entity)
        }
    }

    /** The link tables: the pairs that join one row to another. */
    private suspend fun applyLinks(
        payload: BackupPayload,
        targets: BackupWriteTargets,
    ) {
        for (taskTag in payload.taskTags) {
            // A link whose end is not there is a link to nothing: the link
            // tables carry no foreign key, so nothing would ever take it back.
            if (!taskTag.isWritable(targets)) continue
            taskDao.upsertTagCrossRef(taskTag.toEntity())
        }
        for (dep in payload.taskDependencies) {
            if (!dep.isWritable(targets)) continue
            taskDao.upsertDependency(dep.toEntity())
        }
    }

    /**
     * The saved views and the annotations.
     *
     * The annotations land after the rows they reference, though nothing enforces the order:
     * the table has no foreign key (see AttachmentAnnotationEntity), and adding one
     * would block restoring a note whose file is not in the archive.
     */
    private suspend fun applyViews(
        payload: BackupPayload,
        userId: UserId,
    ) {
        for (view in payload.agendaViews) {
            agendaViewDao.upsert(
                view.toEntity(userId.value),
            )
        }
        for (annotation in payload.attachmentAnnotations) {
            annotationDao.upsert(
                annotation.toEntity(userId.value),
            )
        }
    }

    /**
     * The profiles and the groups.
     *
     * The profiles are restored with their original userId intact (not stamped
     * with the target's). The tag groups land before the tags that reference
     * them, and the project's link to a group lands after the groups.
     */
    private suspend fun applyGroups(
        payload: BackupPayload,
        userId: UserId,
        targets: BackupWriteTargets,
    ) {
        for (profile in payload.profiles) {
            profileDao.upsert(profile.toEntity())
        }
        for (tagGroup in payload.tagGroups) {
            tagGroupDao.upsert(
                tagGroup.toEntity(userId.value),
            )
        }
        for (ptg in payload.projectTagGroups) {
            if (!ptg.isWritable(targets)) continue
            projectTagGroupDao.insert(ptg.toEntity())
        }
    }

    /**
     * Task reminders and project reminders have no cross-entity foreign keys.
     *
     * They still hang off a row: a reminder of a task that will not exist is a
     * reminder of nothing, and the column that names the task cannot be
     * cleared — so the reminder is not written.
     */
    private suspend fun applyReminders(
        payload: BackupPayload,
        userId: UserId,
        targets: BackupWriteTargets,
    ) {
        for (reminder in payload.taskReminders) {
            if (!reminder.isWritable(targets)) continue
            reminderDao.upsert(
                reminder.toEntity(userId.value),
            )
        }
        for (reminder in payload.projectReminders) {
            if (!reminder.isWritable(targets)) continue
            projectReminderDao.upsert(
                reminder.toEntity(userId.value),
            )
        }
    }

    /**
     * Checklist items reference the restoring user's tasks, so upsert is safe.
     *
     * The item of a task that will not exist has nowhere to hang: the column
     * that names the task cannot be cleared, so the item is not written.
     */
    private suspend fun applyChecklistItems(
        items: List<ChecklistItemDto>,
        targets: BackupWriteTargets,
    ) {
        for (item in items) {
            if (!item.isWritable(targets)) continue
            checklistDao.upsert(
                item.toEntity(),
            )
        }
    }

    /**
     * Time entries reference the restoring user's tasks.
     *
     * The entry of a task that will not exist has nowhere to hang, so it is
     * not written.
     */
    private suspend fun applyTimeEntries(
        entries: List<TimeEntryDto>,
        userId: UserId,
        targets: BackupWriteTargets,
    ) {
        for (entry in entries) {
            if (!entry.isWritable(targets)) continue
            timeEntryDao.upsert(
                entry.toEntity(userId.value),
            )
        }
    }

    /**
     * The built-in chat transcript.
     *
     * The conversations land before the messages: the messages hang off the
     * conversation by a foreign key, and a message whose conversation is not
     * there yet has nothing to hang off.
     *
     * A message that was still being written when the archive was made comes
     * back **interrupted** — see [ChatMessageDto.toEntity]. A generation is
     * never replayed by a restore.
     *
     * The writes are scoped to the profile being restored into: a row of
     * another profile that stands under the same id is not touched. See
     * [restoreConversation] and [restoreMessage].
     *
     * What the payload carries is checked before it gets here — see
     * [assertChatTranscript].
     */
    private suspend fun applyChat(
        payload: BackupPayload,
        userId: UserId,
    ) {
        for (conversation in payload.chatConversations) {
            chatConversationDao.restoreConversation(conversation, userId)
        }
        for (message in payload.chatMessages) {
            chatMessageDao.restoreMessage(message, userId)
        }
    }

    /**
     * The attachment files, written next to their rows.
     *
     * A change carries no bytes — the file is in the snapshot, not in the entry
     * — so a change's payload holds no attachments at all, and this writes
     * nothing for it.
     */
    private suspend fun applyAttachments(
        attachments: List<AttachmentDto>,
        userId: UserId,
        attachmentBytes: Map<String, ByteArray>,
    ): AttachmentOutcome {
        var restoredCount = 0
        val missingIds = mutableListOf<String>()

        for (att in attachments) {
            val entryName = "${att.id}.dat"
            val bytes = attachmentBytes[entryName]
            if (bytes != null && isIntact(att, bytes)) {
                try {
                    val ext = att.mimeType?.substringAfterLast('/') ?: ""
                    // Both halves matter, and neither subsumes the other.
                    //
                    // The row, not just the bytes: until it was inserted the importer used
                    // the attachment DTO only to find the entry in the zip, so a restore
                    // put every file on disk with nothing pointing at it — and every
                    // annotation restored below at a file the database had no record of.
                    //
                    // `getOrThrow()` because the try/catch below is written against a
                    // throwing contract: `saveBytes` returns a Result, so without the
                    // unwrap a failed write fell through to `restoredCount++` and the catch
                    // was never entered. The restore report then counted an attachment that
                    // was not on disk.
                    //
                    // Order matters: the write has to follow the copy, because `localPath`
                    // comes back from `saveBytes`.
                    val path =
                        attachmentStorage
                            .saveBytes(att.taskId, att.id, bytes, ext)
                            .getOrThrow()
                    attachmentDao.upsert(
                        att.toEntity(userId.value).copy(localPath = path),
                    )
                    restoredCount++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.w(e) { "Attachment restore failed [id=${att.id}]" }
                    missingIds.add(att.id)
                }
            } else {
                // The row is still inserted when the bytes are absent — or when they
                // are not the bytes the row describes: the attachment exists as a
                // record of what was there, marked by a null `localPath` rather than by
                // its absence, and dropping it would also orphan the annotations written
                // against it.
                attachmentDao.upsert(
                    att.toEntity(userId.value).copy(localPath = null),
                )
                missingIds.add(att.id)
            }
        }

        return AttachmentOutcome(restored = restoredCount, missing = missingIds)
    }

    /** What the attachment files did: how many landed, and which did not. */
    private class AttachmentOutcome(val restored: Int, val missing: List<String>)
}

/**
 * The manifest of the archive, read.
 *
 * A manifest that cannot be read is a damaged archive, and the refusal says
 * so in the backup's own words: the person is told that the manifest cannot
 * be read, and a report groups the failure under the backup's own code — not
 * under the code of "the import failed" (FR-039).
 *
 * The library's own failure is kept as the cause, so the report still has the
 * details of what the bytes were; what the person reads is the backup's
 * sentence.
 */
private fun readManifest(manifestBytes: ByteArray): BackupManifest =
    try {
        StableJson.decodeFromString(
            BackupManifest.serializer(),
            manifestBytes.decodeToString(),
        )
    } catch (failure: IllegalArgumentException) {
        // `SerializationException` is an `IllegalArgumentException`, so this
        // one catch holds the failure of the JSON library as well.
        throw failure.asManifestFailure()
    }

/**
 * The failure of reading the manifest, said in the backup's own words.
 *
 * An encoding nobody knows is its own refusal: the archive named an encoding
 * this build does not have, and the name of it is what the person is told.
 * The refusal happens where the manifest is read — before the entries of the
 * archive are looked at and before a byte of the payload is read. Every other
 * failure of reading the manifest is a manifest that cannot be read.
 */
private fun IllegalArgumentException.asManifestFailure(): BackupPayloadError {
    val unknownEncoding =
        generateSequence<Throwable>(this) { it.cause }
            .filterIsInstance<BackupPayloadError.UnknownPayloadEncoding>()
            .firstOrNull()
    return unknownEncoding ?: BackupPayloadError.MalformedManifest("the manifest cannot be read", this)
}

/** Saved searches are standalone, with no cross-entity references. */
private suspend fun SavedSearchDao.applySavedSearches(
    searches: List<SavedSearchDto>,
    userId: UserId,
) {
    for (search in searches) {
        upsert(
            SavedSearchEntity(
                id = search.id,
                userId = userId.value,
                name = search.name,
                queryString = search.queryString,
                createdAt = search.createdAt,
                updatedAt = search.updatedAt,
            ),
        )
    }
}

/**
 * The key of a join row: the pair of ids it joins.
 *
 * The rule is the one the archive side uses ([rowKeyOf]), so the account and
 * the archive agree on what "the row the account holds" means.
 */
private fun projectTagGroupKey(row: ProjectInheritedTagGroupCrossRef): String = row.projectId.link(row.tagGroupId)

private fun taskTagKey(row: TaskTagCrossRef): String = row.taskId.link(row.tagId)

private fun taskDependencyKey(row: TaskDependencyCrossRef): String = row.taskId.link(row.dependsOnTaskId)

/** The profiles of the account: the ones it owns, or every profile there is. */
private suspend fun profilesOf(
    dao: ProfileDao,
    ownerId: UserId?,
): List<ProfileEntity> = if (ownerId != null) dao.listOwnedBy(ownerId.value) else dao.listAll()

/**
 * The rows the account already holds, with the series of its task rows.
 *
 * The ids are what the filter matches on. The series of the task rows are what
 * the group rule needs: a series is kept as a group, and the account holds a
 * series even when the archive carries none of its members — the member the
 * account has is the whole evidence there is.
 *
 * The snapshot is read once, before the restore writes anything, so every
 * payload of the chain is filtered against the same answer.
 */
private suspend fun existingRows(
    taskDao: TaskDao,
    ids: Map<BackupEntityKind, Set<String>>,
    chatMessages: List<ChatMessageEntity>,
    userId: UserId,
): BackupExistingRows =
    BackupExistingRows(
        ids = ids,
        taskSeries =
            taskDao
                .listAllForUser(userId.value)
                .mapNotNull { row -> row.seriesId?.let { row.id to it } }
                .toMap(),
        chatPlaces =
            chatMessages.mapTo(mutableSetOf()) { it.conversationId to it.position },
    )

/**
 * The ids the account holds, for the kinds a reference is resolved against.
 *
 * The ids are read once, before anything is written: the set of rows that are
 * there when the restore has run is asked for by every reference of every row
 * the archive carries.
 */
private suspend fun targetAccountIds(
    taskDao: TaskDao,
    noteDao: NoteDao,
    projectDao: ProjectDao,
    tagDao: TagDao,
    tagGroupDao: TagGroupDao,
    userId: UserId,
): Map<BackupEntityKind, Set<String>> =
    mapOf(
        BackupEntityKind.TASKS to taskDao.listAllForUser(userId.value).mapTo(mutableSetOf()) { it.id },
        BackupEntityKind.NOTES to noteDao.listAllForUser(userId.value).mapTo(mutableSetOf()) { it.id },
        BackupEntityKind.PROJECTS to projectDao.listAllForUser(userId.value).mapTo(mutableSetOf()) { it.id },
        BackupEntityKind.TAGS to tagDao.listAllForUser(userId.value).mapTo(mutableSetOf()) { it.id },
        BackupEntityKind.TAG_GROUPS to tagGroupDao.listAllForUser(userId.value).mapTo(mutableSetOf()) { it.id },
    )

/**
 * The task rows the whole chain leaves out, planned before the first write.
 *
 * The rows that hang off a task are filtered against the tasks the chain
 * leaves out, and the answer has to be the same for the base and for every
 * change behind it: a link in the base that names a task the change behind it
 * leaves out is written before the change has been seen, and nothing takes it
 * back. So the plan is computed over the whole chain here, and every payload
 * of the chain is filtered against it.
 *
 * A restore that was not asked to keep the rows the account holds has no
 * snapshot to plan against, and keeps nothing out.
 */
private fun planChainExclusions(
    base: BackupPayload,
    changes: List<BackupPayload>,
    existing: BackupExistingRows?,
    kept: BackupKeptRows,
) {
    if (existing == null) return
    kept.planExclusions(planExcludedTasks(listOf(base) + changes, existing))
}

/**
 * Clears the recurring-series repair marker for [scope], best-effort.
 *
 * A restored archive can contain rows from before the series model: a rule with
 * no series id. The launch repair is gated by a per-profile marker, and the
 * profile it is restoring into may already carry that marker — a backup
 * restored after the upgrade would otherwise leave the legacy rows unvisited
 * forever. The marker is cleared here, so the next launch repairs the restored
 * rows.
 *
 * The rows are already committed. A settings write that failed must not turn a
 * completed restore into a failed one — the archive would be deleted by the
 * caller — so the marker reset is best-effort: a profile that keeps its marker
 * pays one skipped repair, not a lost restore.
 */
private suspend fun clearSeriesRepairMarker(
    scope: String,
    tasksSettings: TasksSettingsRepository,
    log: Logger,
) {
    runCatchingCancellable { tasksSettings.setRecurringSeriesRepairVersion(scope, 0) }
        .onFailure { error ->
            log.w(error) { "The recurring-series repair marker was not cleared for $scope" }
        }
}

/**
 * The task, and the links its children hold to it.
 *
 * The children of a task that is gone lose their link to it.
 *
 * The tasks table carries no foreign key and no cascade, so a child that keeps
 * its link points at a task that is not there — and a dangling parent id hides
 * the child from every list that asks for top-level tasks. The link is taken
 * away for the children the restore did not write too: they are the account's
 * own rows, and the restore is what took their parent away.
 *
 * A task the chain takes out and writes again is there at the end, so its
 * children keep their link: the set says which tasks are there, and the set is
 * the same one the parent links of the rows the restore writes are resolved
 * against.
 */
private suspend fun TaskDao.removeTaskRow(
    key: String,
    userId: UserId,
    survivingIds: Set<String>,
) {
    if (key !in survivingIds) {
        clearParentLinksForUser(key, userId.value)
    }
    deleteForUser(key, userId.value)
}

/** The profile, under the profile that owns it. */
private suspend fun ProfileDao.removeProfileRow(
    key: String,
    ownerId: UserId?,
) {
    val owner = ownerId ?: throw IllegalStateException("ownerId required to remove profile")
    if (deleteForUser(key, owner.value) > 0) {
        eraseSyncHistory(owner.value, key)
    }
}

/**
 * The conversation, taken out of the account — and the words that hang off it.
 *
 * The messages hang off the conversation by a foreign key, and that key
 * carries a cascade: taking the conversation out takes its messages with it.
 * The key checks the id and not the owner, so a message of another profile that
 * hangs off this conversation would be taken away with it — and a restore that
 * was only asked to take a conversation out may not take another profile's
 * words away. So the restore looks before it takes the conversation out, and
 * refuses when another profile has a message in it.
 *
 * The refusal happens inside the transaction of the restore, so the account is
 * left as it was.
 */
private suspend fun ChatConversationDao.removeConversationRow(
    key: String,
    userId: UserId,
) {
    val foreign = ownerOfForeignMessageInConversation(key, userId.value)
    if (foreign != null) {
        throw BackupPayloadError.ForeignProfileOwnership(
            table = "chat_conversations",
            id = key,
            owner = foreign,
            reason =
                "another profile ('$foreign') has a message in the conversation, and " +
                    "the conversation carries its messages away with it",
        )
    }
    deleteForUser(key, userId.value)
}

/**
 * The chat rows the chain carries, against the rows the account holds.
 *
 * ## Why the check is over the whole chain
 *
 * A chain is a base and the changes that follow it, and a change is applied
 * just as much as the base is. A row that only a change carries is written
 * just as much as a row the base carries, so a check over the base alone
 * would let the change take a row of another profile.
 *
 * ## Why the check refuses
 *
 * The ids of the chat tables are the primary key on their own, so the id
 * alone does not say whose row this is: a row of another profile can stand
 * where the archive's row wants to be. A restore that wrote over it would
 * move another profile's transcript into this one, and one that took it out
 * would take the other profile's words away. Neither is something a restore
 * may decide on its own, so the restore refuses and leaves the account as it
 * was.
 *
 * The check runs inside the transaction that writes the chain, and before
 * the first row of it: a refusal that came after the writes would have to be
 * undone by the rollback, and the account would have been written and undone
 * for nothing.
 *
 * ## Why the owners are read in batches
 *
 * The check asks the same question of every id the chain carries: whose row
 * is this? Asked id by id, the answer costs one query per row of the
 * transcript, and a transcript is the one kind of row that grows without a
 * bound — a thousand messages are a thousand questions about one thing. The
 * owners are therefore read in batches, and the batches are bounded by what
 * SQLite lets one statement bind.
 */
private suspend fun assertChatOwnership(
    chatConversationDao: ChatConversationDao,
    chatMessageDao: ChatMessageDao,
    payloads: List<BackupPayload>,
    targetUserId: UserId,
) {
    for (payload in payloads) {
        val conversationOwners =
            ownersOf(payload.chatConversations.map { it.id }) { chatConversationDao.ownersOfConversations(it) }
        for (conversation in payload.chatConversations) {
            val owner = conversationOwners[conversation.id]
            if (owner != null && owner != targetUserId.value) {
                throw BackupPayloadError.ForeignProfileOwnership(
                    table = "chat_conversations",
                    id = conversation.id,
                    owner = owner,
                    reason = "another profile ('$owner') owns that id",
                )
            }
        }
        val messageOwners = ownersOf(payload.chatMessages.map { it.id }) { chatMessageDao.ownersOfMessages(it) }
        for (message in payload.chatMessages) {
            val owner = messageOwners[message.id]
            if (owner != null && owner != targetUserId.value) {
                throw BackupPayloadError.ForeignProfileOwnership(
                    table = "chat_messages",
                    id = message.id,
                    owner = owner,
                    reason = "another profile ('$owner') owns that id",
                )
            }
        }
    }
}

/**
 * The transcript of one payload, against the rows the account holds.
 *
 * ## Why the check is before the writes
 *
 * A payload that carries the same message twice — the same id, or the same
 * place in a conversation — cannot be written. The importer resolves such a
 * collision by taking the row that stands in the way out, which is the right
 * thing to do for a transcript the account already holds and the wrong thing
 * to do for a transcript the archive carries twice: the second message takes
 * the place of the first, the first is deleted, and the restore succeeds
 * without saying that a message of the archive was lost on the way in.
 *
 * The check therefore runs before the first row of the payload is written,
 * and the payload is refused rather than repaired.
 *
 * ## Why the check is per payload
 *
 * A change of a chain carries the rows the base carries — that is what a
 * change is. The same id in two payloads of one chain is an update, and a
 * check that read it as a contradiction would refuse every chain that changes
 * a row. The check is over one payload at a time.
 *
 * ## What the conversation has to be
 *
 * A message hangs off a conversation by a foreign key, and that key checks
 * the id and not the owner. So the owner of the conversation is read here: a
 * message of this profile must not come to hang off another profile's
 * conversation, and a message must not hang off a conversation that is not
 * there at all.
 */
private suspend fun assertChatTranscript(
    payload: BackupPayload,
    chatConversationDao: ChatConversationDao,
    targetUserId: UserId,
) {
    validateChatTranscript(payload)
    val carried = payload.chatConversations.map { it.id }.toSet()
    // The conversations the messages hang off, read in one go: the owner of a
    // conversation is asked for once per message that hangs off it, and a
    // transcript is a long list of messages.
    val owners =
        ownersOf(
            payload.chatMessages
                .map { it.conversationId }
                .filterNot { it in carried }
                .distinct(),
        ) { chatConversationDao.ownersOfConversations(it) }
    for (message in payload.chatMessages) {
        if (message.conversationId in carried) continue
        val owner = owners[message.conversationId]
        if (owner == null) {
            throw BackupPayloadError.InvalidChatTranscript(
                "the message '${message.id}' hangs off the conversation " +
                    "'${message.conversationId}', which the archive does not carry and the account " +
                    "does not hold",
            )
        }
        if (owner != targetUserId.value) {
            throw BackupPayloadError.ForeignProfileOwnership(
                table = "chat_conversations",
                id = message.conversationId,
                owner = owner,
                reason = "another profile ('$owner') owns the conversation it hangs off",
            )
        }
    }
}

/**
 * The owners of the rows with these ids — the ids that exist, and who owns them.
 *
 * The ids are bound as the parameters of one statement, and SQLite has a limit
 * on how many a statement may bind: the list is therefore read in pieces, and
 * the answers are put together. An id that is not in the answer is an id that
 * is free — nobody owns it.
 *
 * @param ids: the ids whose owners are asked for.
 * @param read: the read that answers for one batch of ids.
 * @return the owner of every id that exists, by id.
 */
private suspend fun ownersOf(
    ids: List<String>,
    read: suspend (List<String>) -> List<ChatOwnerRow>,
): Map<String, String> {
    val owners = LinkedHashMap<String, String>()
    var start = 0
    while (start < ids.size) {
        val end = minOf(start + OWNER_BATCH_SIZE, ids.size)
        read(ids.subList(start, end)).forEach { owners[it.id] = it.userId }
        start = end
    }
    return owners
}

/**
 * How many ids one statement binds.
 *
 * SQLite has a limit on the number of parameters a statement may bind — a
 * thousand on the versions that are still in the field — and a statement that
 * binds more is refused by the database rather than by the code. The batch is
 * well under the limit, so a long transcript is read in a few pieces instead
 * of not at all.
 */
private const val OWNER_BATCH_SIZE = 500

/**
 * The conversation, written under the profile being restored into.
 *
 * ## Why this is not an upsert
 *
 * The conversation's id is the table's primary key on its own, so the id
 * alone does not say whose row this is. An upsert resolves the conflict by
 * that key, and the row it writes carries the profile being restored into —
 * so an upsert would move another profile's conversation into this one.
 *
 * The write is therefore scoped: the conversation of this profile that
 * stands under this id is updated, and a conversation of another profile that
 * stands under this id is not touched at all. The row that is taken is the
 * one this profile owns, and it is taken by the archive's own words.
 */
private suspend fun ChatConversationDao.restoreConversation(
    conversation: ChatConversationDto,
    userId: UserId,
) {
    val updated =
        updateForUser(
            id = conversation.id,
            userId = userId.value,
            createdAt = conversation.createdAt,
            updatedAt = conversation.updatedAt,
        )
    if (updated > 0) return
    val inserted = insertIfAbsent(conversation.toEntity(userId.value))
    if (inserted == -1L) {
        val owner = ownerOfConversation(conversation.id)
        throw BackupPayloadError.ForeignProfileOwnership(
            table = "chat_conversations",
            id = conversation.id,
            owner = owner,
            reason =
                if (owner != null) {
                    "another profile ('$owner') owns that id"
                } else {
                    "the id is taken"
                },
        )
    }
}

/**
 * The message, written under the profile being restored into.
 *
 * ## The rows that give way
 *
 * A message stands at a place in its conversation, and the place is unique:
 * two messages cannot stand at the same place. So the message that stands
 * where the archive's message wants to be gives way — and the one that gives
 * way is the one this profile owns. A message of another profile is not
 * taken out; the restore refuses instead, because taking it out would take
 * the other profile's words away.
 *
 * The account's own messages at the other places stay: the archive's
 * transcript is written over the account's transcript place by place. A place
 * the archive claims is written over — the place is unique, so the message
 * that stood there gives way to the archive's word. The account's own words
 * at the places the archive does not claim are not the archive's to take
 * away.
 */
private suspend fun ChatMessageDao.restoreMessage(
    message: ChatMessageDto,
    userId: UserId,
) {
    deleteForUser(message.id, userId.value)
    deleteAtPositionForUser(message.conversationId, message.position, userId.value)
    val inserted = insertIfAbsent(message.toEntity(userId.value))
    if (inserted == -1L) {
        val idOwner = ownerOfMessage(message.id)
        val placeOwner = ownerAtPosition(message.conversationId, message.position)
        throw BackupPayloadError.ForeignProfileOwnership(
            table = "chat_messages",
            id = message.id,
            owner = idOwner ?: placeOwner,
            reason =
                when {
                    idOwner != null -> "another profile ('$idOwner') owns that id"
                    placeOwner != null -> "another profile ('$placeOwner') owns the message at that place"
                    else -> "another message already stands at that place in the conversation"
                },
        )
    }
}
