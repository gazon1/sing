package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/*
 * Every `@Entity` constructor parameter must appear in its corresponding `toX()` mapper.
 *
 * Room `@Upsert` is a full-row REPLACE: any column not set takes its Kotlin default.
 * If a mapper omits a field, that field is silently destroyed on every write.
 * This caught the bugs fixed in MR 0.2 (`estimateMinutes` missing from `TaskEntity.toTask`,
 * duplicate `toProject` losing `serverVersion`/`hlc`).
 *
 * Join/cross-ref tables are excluded (trivial many-to-many with no domain model).
 * [ChecklistItemEntity] is excluded because its private mapper `toItem()` is internal
 * to `ChecklistRepositoryImpl` and intentionally omits `createdAt`/`updatedAt`/`rowVersion`
 * — the repository manages those via `existing?.createdAt` in `toEntity()`.
 *
 * Supplemental parameters (`tags`, `blockedBy`) are passed to mappers but are NOT entity
 * columns — they are loaded from join tables by the repository and merged separately.
 * The phantom-param check uses [SUPPLEMENTAL_PARAMS] to exclude these intentionally.
 *
 * See: `docs/decisions/2026-10-03-entity-mapper-completeness.md`
 *
 * Split into 4 parallel subclasses (A–D) to exploit `maxParallelForks = 4`.
 * Each subclass runs in its own JVM process; `DECLARED_ENTITIES` is evaluated once
 * per process, not once per test method.
 *
 * The 4 subclasses each carry @Tag("slow") because every run scans the full
 * production Kotlin tree via `declaredEntities()` — a codebase-wide regex pass.
 * They are excluded from the fast gate by design.
 */

// Top-level so that the companion object's `lazy { declaredEntities() }` can reference it
// without depending on class-body member ordering.
private val ENTITY_DECLARATION =
    Regex("""@Entity\b[\s\S]{0,600}?\bdata class (\w+)\(""")

private fun declaredEntities(): Set<String> {
    val roots = SourceScan.productionRoots()
    check(roots.isNotEmpty()) {
        "no production source root is configured — the entity-completeness rules would pass over zero entities"
    }
    val blockComment = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL)
    val lineComment = Regex("""//[^\n]*""")
    val declared =
        roots
            .asSequence()
            .flatMap { root -> root.walkTopDown() }
            .filter { it.isFile && it.extension == "kt" }
            .filterNot { it.path.contains("${File.separator}test${File.separator}") }
            .flatMap { file ->
                val source =
                    file
                        .readText()
                        .replace(blockComment, "")
                        .replace(lineComment, "")
                ENTITY_DECLARATION
                    .findAll(source)
                    .map { it.groupValues[1] }
                    .toList()
                    .asSequence()
            }.toSet()
    check(declared.isNotEmpty()) {
        "no @Entity classes found under ${roots.map { it.path }} — " +
            "the entity-completeness rules would pass over zero entities"
    }
    return declared
}

// The gate's registry: the tables the rules below read. They sit at file level rather
// than in the companion because the companion outgrew detekt's 600-line class limit —
// and a registry is data, not behaviour.

/**
 * Entities that are join/cross-ref tables with no domain model,
 * or private mappers that intentionally omit fields managed by the repository.
 */
private val SKIP_ENTITIES =
    setOf(
        "TaskTagCrossRef",
        "TaskDependencyCrossRef",
        "ProjectInheritedTagGroupCrossRef", // join table: no domain model, by design
        "AttachmentEntity",
        "SyncOutboxEntity",
        "ChecklistItemEntity", // toItem() is private; createdAt/updatedAt/rowVersion managed by repo
    )

/**
 * Supplemental parameters passed to toX() mappers that are NOT entity columns.
 * These are loaded from join tables by the repository and merged separately.
 * The "phantom param" check excludes these so they don't false-positive.
 */
private val SUPPLEMENTAL_PARAMS = setOf("tags", "blockedBy")

/**
 * Entities whose mapper intentionally drops a nullable field.
 * MUST be documented in an ADR before adding here.
 */
private val FIELD_ALLOWLIST = mapOf<String, Set<String>>()

/**
 * All entity constructor params, by the entity's name.
 *
 * The entities live in several places — the database, the attachments, the
 * feature that owns a table of its own — so what matters here is the name and
 * the params, not the file. Updated manually when the schema changes.
 */
private val ENTITY_PARAMS =
    mapOf(
        // Mapped both ways by the annotation repository, so it belongs here rather
        // than in UNMAPPED_ENTITIES: an entry in that map asserts the entity has *no*
        // domain mapper, which is the opposite of what is true here.
        "AttachmentAnnotationEntity" to
            setOf(
                "id",
                "attachmentId",
                "userId",
                "rangeStart",
                "rangeEnd",
                "quote",
                "note",
                "syncStatus",
                "createdAt",
                "updatedAt",
                "deletedAt",
                "serverVersion",
                "hlc",
            ),
        "TaskEntity" to
            setOf(
                "id",
                "title",
                "description",
                "descriptionHtml",
                "priority",
                "kind",
                "projectId",
                "parentTaskId",
                "dueDate",
                "dueTime",
                "startDate",
                "startTime",
                "endDate",
                "endTime",
                "accentColor",
                "emoji",
                "estimateMinutes",
                "completedAt",
                "someday",
                "archivedAt",
                "isPinned",
                "recurrenceRule",
                "outgoingLinks",
                "aiSuppressedTagIds",
                "createdAt",
                "updatedAt",
                "userId",
                "sync",
            ),
        "NoteEntity" to
            setOf(
                "id",
                "userId",
                "title",
                "bodyMarkdown",
                "bodyHtml",
                "isFolder",
                "kind",
                "parentNoteId",
                "isPinned",
                "pinnedAt",
                "color",
                "sortOrder",
                "wordCount",
                "charCount",
                "outgoingLinks",
                "taskId",
                "createdAt",
                "updatedAt",
                "deletedAt",
                "archivedAt",
                "sync",
            ),
        "ProjectEntity" to
            setOf(
                "id",
                "userId",
                "name",
                "color",
                "icon",
                "description",
                "createdAt",
                "updatedAt",
                "isDefault",
                "dueDate",
                "team",
                "isDeleted",
                "deletedAt",
                "parentId",
                "sortOrder",
                "idempotencyKey",
                "externalId",
                "sync",
            ),
        "TagEntity" to
            setOf(
                "id",
                "userId",
                "name",
                "color",
                "createdAt",
                "updatedAt",
                "groupId",
                "sortOrder",
                "deletedAt",
                "sync",
            ),
        "TagGroupEntity" to
            setOf(
                "id",
                "userId",
                "name",
                "color",
                "createdAt",
                "updatedAt",
                "deletedAt",
                "sync",
            ),
        "TaskReminderEntity" to
            setOf(
                "id",
                "taskId",
                "userId",
                "type",
                "offsetMinutes",
                "fireAt",
                "recurringPattern",
                "viewId",
                "lastFiredAt",
                "createdAt",
                "updatedAt",
            ),
        // Added 2026-10-04 by the self-completeness check below, which found this
        // entity had a real mapper (TimeEntryMapper) that no completeness rule had
        // ever been applied to: an omitted column here would be reset by @Upsert
        // on every write, silently.
        "TimeEntryEntity" to
            setOf(
                "id",
                "taskId",
                "userId",
                "startedAt",
                "endedAt",
                "kind",
                "source",
                "note",
                "createdAt",
                "updatedAt",
                "deletedAt",
                "sync",
            ),
        // Also found by the self-completeness check on 2026-10-04. All five have
        // mappers that were never checked: a column omitted by a mapper is reset by
        // @Upsert on every write, and nothing here would have noticed.
        "AgendaViewEntity" to
            setOf(
                "id",
                "userId",
                "name",
                "sectionsJson",
                "createdAt",
                "updatedAt",
            ),
        "AiProposalEntity" to
            setOf(
                "id",
                "userId",
                "source",
                "status",
                "targetKind",
                "targetId",
                "createdAt",
                "updatedAt",
                "sync",
            ),
        "ProposalItemEntity" to
            setOf(
                "id",
                "proposalId",
                "kindJson",
                "targetId",
                "humanSummary",
                "status",
                "fingerprint",
                "sortOrder",
                "decidedAt",
                "decidedActor",
                "rejectionReason",
            ),
        "RemoteConfigEntity" to
            setOf(
                "id",
                "supabaseUrl",
                "anonKey",
                "updatedAt",
            ),
        "SavedSearchEntity" to
            setOf(
                "id",
                "userId",
                "name",
                "queryString",
                "createdAt",
                "updatedAt",
            ),
        // The built-in chat's two tables: profile-scoped rows with real mappers in
        // ChatConversationRepositoryImpl.kt, checked here like every other entity.
        "ChatConversationEntity" to
            setOf(
                "id",
                "userId",
                "createdAt",
                "updatedAt",
            ),
        "ChatMessageEntity" to
            setOf(
                "id",
                "conversationId",
                "userId",
                "role",
                "content",
                "status",
                "position",
                "createdAt",
                "updatedAt",
            ),
    )

/**
 * Entity field names actually accessed by each public/internal `toX()` mapper,
 * enumerated manually from the mapper source.
 *
 * Format: "mapperName" to ("EntityName" to setOf(accessed entity field names))
 *
 * Supplemental params (tags, blockedBy) are NOT included here — they are
 * handled via SUPPLEMENTAL_PARAMS to avoid false phantom-param positives.
 */
private val MAPPER_ENTITY_FIELDS_ACCESSED =
    mapOf(
        "toTask" to (
            "TaskEntity" to
                setOf(
                    "id",
                    "title",
                    "description",
                    "descriptionHtml",
                    "priority",
                    "kind",
                    "projectId",
                    "parentTaskId",
                    "dueDate",
                    "dueTime",
                    "startDate",
                    "startTime",
                    "endDate",
                    "endTime",
                    "accentColor",
                    "emoji",
                    "completedAt",
                    "someday",
                    "archivedAt",
                    "isPinned",
                    "recurrenceRule",
                    "outgoingLinks",
                    "aiSuppressedTagIds",
                    "estimateMinutes",
                    "createdAt",
                    "updatedAt",
                    "userId",
                    "sync",
                )
        ),
        "toNote" to (
            "NoteEntity" to
                setOf(
                    "id",
                    "userId",
                    "title",
                    "bodyMarkdown",
                    "bodyHtml",
                    "isFolder",
                    "kind",
                    "parentNoteId",
                    "isPinned",
                    "pinnedAt",
                    "color",
                    "sortOrder",
                    "wordCount",
                    "charCount",
                    "outgoingLinks",
                    "taskId",
                    "createdAt",
                    "updatedAt",
                    "deletedAt",
                    "archivedAt",
                    "sync",
                )
        ),
        "toProject" to (
            "ProjectEntity" to
                setOf(
                    "id",
                    "name",
                    "color",
                    "icon",
                    "description",
                    "createdAt",
                    "updatedAt",
                    "isDefault",
                    "dueDate",
                    "team",
                    "isDeleted",
                    "deletedAt",
                    "parentId",
                    "sortOrder",
                    "idempotencyKey",
                    "externalId",
                    "userId",
                    "sync",
                )
        ),
        "toTag" to (
            "TagEntity" to
                setOf(
                    "id",
                    "name",
                    "color",
                    "createdAt",
                    "updatedAt",
                    "groupId",
                    "sortOrder",
                    "deletedAt",
                    "userId",
                    "sync",
                )
        ),
        "toTagGroup" to (
            "TagGroupEntity" to
                setOf(
                    "id",
                    "name",
                    "color",
                    "createdAt",
                    "updatedAt",
                    "deletedAt",
                    "userId",
                    "sync",
                )
        ),
        "toReminder" to (
            "TaskReminderEntity" to
                setOf(
                    "id",
                    "taskId",
                    "userId",
                    "type",
                    "offsetMinutes",
                    "fireAt",
                    "recurringPattern",
                    "viewId",
                    "lastFiredAt",
                    "createdAt",
                    "updatedAt",
                )
        ),
    )

/**
 * All params passed to each toX() mapper (supplemental + entity field names).
 * Used only for the phantom-param check.
 */
private val MAPPER_ALL_PARAMS =
    mapOf(
        "toTask" to ("TaskEntity" to setOf("tags", "blockedBy")),
        "toNote" to ("NoteEntity" to setOf()),
        "toProject" to ("ProjectEntity" to setOf()),
        "toTag" to ("TagEntity" to setOf()),
        "toTagGroup" to ("TagGroupEntity" to setOf()),
        "toReminder" to ("TaskReminderEntity" to setOf()),
    )

// Mappers that are not named `toX()` but map an entity both ways
// (`TimeEntryEntity.toDomain()` / `TimeEntry.toEntity()`). The completeness rule
// reads by entity name rather than by mapper name, so an entity with a
// non-standard mapper is reached only by appearing in ENTITY_PARAMS *and* here.
private val MAPPER_NON_STANDARD_ACCESSED =
    mapOf(
        "TimeEntry.toEntity" to (
            "TimeEntryEntity" to
                setOf(
                    "id",
                    "taskId",
                    "userId",
                    "startedAt",
                    "endedAt",
                    "kind",
                    "source",
                    "note",
                    "createdAt",
                    "updatedAt",
                    "deletedAt",
                    "sync",
                )
        ),
        "SavedAgendaView.toEntity" to (
            "AgendaViewEntity" to
                setOf(
                    "id",
                    "userId",
                    "name",
                    "sectionsJson",
                    "createdAt",
                    "updatedAt",
                )
        ),
        "ProposalRepositoryImpl.save" to (
            "AiProposalEntity" to
                setOf(
                    "id",
                    "userId",
                    "source",
                    "status",
                    "targetKind",
                    "targetId",
                    "createdAt",
                    "updatedAt",
                    "sync",
                )
        ),
        "ProposalRepositoryImpl.hydrate" to (
            "ProposalItemEntity" to
                setOf(
                    "id",
                    "proposalId",
                    "kindJson",
                    "targetId",
                    "humanSummary",
                    "status",
                    "fingerprint",
                    "sortOrder",
                    "decidedAt",
                    "decidedActor",
                    "rejectionReason",
                )
        ),
        "RemoteConfigRepositoryImpl.getConfig" to (
            "RemoteConfigEntity" to
                setOf(
                    "id",
                    "supabaseUrl",
                    "anonKey",
                    "updatedAt",
                )
        ),
        "SavedSearch.toEntity" to (
            "SavedSearchEntity" to
                setOf(
                    "id",
                    "userId",
                    "name",
                    "queryString",
                    "createdAt",
                    "updatedAt",
                )
        ),
        // The annotation's write path: `dao.upsert(entity)` is a full-row REPLACE,
        // so a column the mapper leaves out is reset on every write. The read mapper
        // (`toAnnotation()`) is not registered: it deliberately has no domain model
        // for the three sync columns, and it is not the write that resets them.
        "AttachmentAnnotation.toEntity" to (
            "AttachmentAnnotationEntity" to
                setOf(
                    "id",
                    "attachmentId",
                    "userId",
                    "rangeStart",
                    "rangeEnd",
                    "quote",
                    "note",
                    "syncStatus",
                    "createdAt",
                    "updatedAt",
                    "deletedAt",
                    "serverVersion",
                    "hlc",
                )
        ),
        // The chat's two mappers, both directions: the row is written by
        // `toEntity()` and read back by `toDomain()`, and a column left out of
        // either one is a column the transcript loses.
        "ChatConversation.toEntity" to (
            "ChatConversationEntity" to
                setOf(
                    "id",
                    "userId",
                    "createdAt",
                    "updatedAt",
                )
        ),
        "ChatConversationEntity.toDomain" to (
            "ChatConversationEntity" to
                setOf(
                    "id",
                    "userId",
                    "createdAt",
                    "updatedAt",
                )
        ),
        "ChatMessageRecord.toEntity" to (
            "ChatMessageEntity" to
                setOf(
                    "id",
                    "conversationId",
                    "userId",
                    "role",
                    "content",
                    "status",
                    "position",
                    "createdAt",
                    "updatedAt",
                )
        ),
        "ChatMessageEntity.toDomain" to (
            "ChatMessageEntity" to
                setOf(
                    "id",
                    "conversationId",
                    "userId",
                    "role",
                    "content",
                    "status",
                    "position",
                    "createdAt",
                    "updatedAt",
                )
        ),
    )

// Entities whose mapper is a **partial projection** by design: the domain model
// deliberately omits some columns, so a completeness rule over the full
// constructor would report a false failure. Naming the omitted columns and why
// is the only honest option — declaring such an entity "unmapped" would be a
// false statement in a file whose whole purpose is to be true.
private val PARTIAL_MAPPERS =
    mapOf(
        "CalendarSyncTaskMapEntity" to
            "toSyncedEventRef() omits `userId` (the scoping column, applied by the " +
            "DAO query) and `syncedAt` (a sync audit stamp with no domain meaning)",
        "RemoteConfigCacheEntity" to
            "refresh() omits `id` — the row is the constant 'default' singleton, so " +
            "the key is written by the @Insert strategy rather than the mapper",
    )

// `@Entity` data classes that intentionally have no domain mapper, with the
// reason. An entity in neither this map nor ENTITY_PARAMS is a hole in the gate,
// not a fact about the schema — which is what the self-completeness test catches.
private val UNMAPPED_ENTITIES =
    mapOf(
        "TaskFtsEntity" to
            "the full-text index of the tasks: a virtual table whose content is the " +
            "tasks table itself, read through the index and never mapped to a domain model",
        "NoteFtsEntity" to
            "the full-text index of the notes: a virtual table whose content is the " +
            "notes table itself, read through the index and never mapped to a domain model",
        "ProjectFtsEntity" to
            "the full-text index of the projects: a virtual table whose content is the " +
            "projects table itself, read through the index and never mapped to a domain model",
        "TagFtsEntity" to
            "the full-text index of the tags: a virtual table whose content is the " +
            "tags table itself, read through the index and never mapped to a domain model",
        "LlmUsageEntity" to
            "usage rows are written by the recorder and read back as projections; " +
            "no domain model, so there is no mapper to be incomplete",
        "ProfileEntity" to
            "the profiles table is manipulated directly by the profile bootstrap and " +
            "sync; Profile is not a mapped domain entity",
        "ProjectReminderEntity" to
            "project-level reminders are queried as rows and converted at the call " +
            "site; there is no ProjectReminder domain model",
        "SyncDeadLetterEntity" to
            "a transport shelf, not an entity: rows are moved between it and " +
            "sync_outbox verbatim, never mapped to a domain model. Nothing " +
            "upserts it, so there is no column to be silently reset.",
        "SyncShadowEntity" to
            "transport bookkeeping, not domain data: the state the server is known to " +
            "hold for one entity, and the state a queued patch will bring it to. " +
            "Written by narrow column-level UPDATEs that name every column they " +
            "change, so the 'unchecked column is reset by @Upsert' rule this gate " +
            "protects against cannot bite — the one write that is an upsert, " +
            "build(), sets all seven columns together.",
        "SyncStateEntity" to
            "sync bookkeeping, not domain data: the download cursor, the last " +
            "successful sync time, the device id and the sync preferences. It " +
            "is written by narrow column-level UPDATEs, never @Upsert, so the " +
            "'unchecked column is reset by @Upsert' rule this gate protects " +
            "against does not apply to it.",
        "CalendarSyncStateEntity" to
            "a cursor, not domain data: the per-calendar Google incremental token " +
            "and the last pull/push times. It has no domain model because nothing " +
            "outside the sync engine reasons about it — the pull reads the token, " +
            "writes a new one, and that is the whole contract. Every write is a " +
            "whole-row @Insert(REPLACE) that sets all seven columns, so no column " +
            "can be left unchecked and reset.",
        "GoogleEventShadowEntity" to
            "the 3-way merge's common ancestor, deliberately not a mapped domain " +
            "entity: the merge reads it as a set of field values and writes it back " +
            "whole, and turning it into a mapper would add a translation that could " +
            "drop a field — the exact failure this table exists to make impossible, " +
            "since a dropped field reads as 'that value was never agreed'. The " +
            "payload is serialised by EventShadowCodec and round-trip tested.",
        "CalendarImportEventEntity" to
            "a staging shelf for foreign events, not a domain entity: a row exists " +
            "until the user adopts it, at which point it becomes a Task and this row " +
            "is a record of the link. Read as rows and converted at the call site, " +
            "in the same shape as ProjectReminderEntity above.",
        "AttachmentCleanupEntity" to
            "the cleanup queue of a profile reset, not a domain entity: a row names " +
            "the path of a file the device has to delete, and the coordinator reads " +
            "the paths and deletes the files. There is no domain model behind it — " +
            "the file system is the thing it talks about — so there is no mapper to " +
            "be incomplete. Every write is a whole-row @Insert(REPLACE) that sets " +
            "both columns, so no column can be left unchecked and reset.",
        "ProfileCleanupObligationEntity" to
            "the journal of the work a profile wipe owes, not a domain entity: a row " +
            "names the kind of the work and the profile it is about, and the resume " +
            "run reads the rows and pays them. What it talks about is the file " +
            "system and the draft store, so there is no domain model behind it and " +
            "no mapper to be incomplete. Every write is a whole-row " +
            "@Insert(REPLACE) that sets all five columns, so no column can be left " +
            "unchecked and reset.",
        "OwnerIncarnation" to
            "the identity of an account's local sync history, not domain data: a " +
            "row names the owner and the token that says which incarnation the " +
            "device still trusts. The sync engine reads it as a row and reasons " +
            "about it as a lifetime, so there is no domain model behind it and no " +
            "mapper to be incomplete. Every write is a narrow INSERT/UPDATE that " +
            "names every column it changes, so no column can be left unchecked and " +
            "reset.",
        "ProfileIncarnation" to
            "the identity of one local profile, not domain data: the same lifetime " +
            "idea as OwnerIncarnation, one row per profile, deleted with the " +
            "profile it belongs to. It is written by narrow INSERT/UPDATE statements " +
            "that name every column they change, so the 'unchecked column is reset " +
            "by @Upsert' rule this gate protects against does not apply to it.",
    )

/**
 * The columns of an entity that a mapper never touches — the ones `@Upsert` resets.
 */
private fun fieldsMissingFrom(
    entityParams: Set<String>,
    accessedFields: Set<String>,
    allowlist: Set<String>,
): Set<String> = entityParams - accessedFields - allowlist

/**
 * Every way an entity's registration is incomplete.
 *
 * An entity nobody registered a mapper for is a hole: its columns are checked by
 * nothing, and a column added to it would fail nothing. A mapper that leaves a
 * column out is the bug this gate exists for.
 */
private fun registrationOffenders(
    entityParams: Map<String, Set<String>>,
    mappers: Map<String, Pair<String, Set<String>>>,
    allowlist: Map<String, Set<String>>,
): List<String> {
    val offenders = mutableListOf<String>()
    for ((entityName, params) in entityParams) {
        val entityMappers = mappers.filter { it.value.first == entityName }
        if (entityMappers.isEmpty()) {
            offenders.add(
                "$entityName has no registered mapper — its columns are checked by nothing",
            )
            continue
        }
        for ((mapperName, pair) in entityMappers) {
            val missing =
                fieldsMissingFrom(params, pair.second, allowlist[entityName] ?: emptySet())
            if (missing.isNotEmpty()) {
                offenders.add(
                    "$mapperName(): entity constructor param(s) ${missing.joinToString()} " +
                        "not accessed — check $entityName ↔ $mapperName()",
                )
            }
        }
    }
    return offenders
}

@Tag("slow")
@Tag("slow:data")
abstract class EntityMapperCompletenessTest {
    companion object {
        /** Cached per-process; the top-level `declaredEntities()` is called once. */
        val DECLARED_ENTITIES: Set<String> by lazy { declaredEntities() }
    }

    @Test
    open fun positiveControlDetectsMissingField() {
        // Synthetic: entity has 3 fields, mapper accesses only title — missing id and missing
        val entityParams = setOf("id", "title", "missing")
        val accessedFields = setOf("title") // only title
        val missing = fieldsMissingFrom(entityParams, accessedFields, emptySet())
        if (missing != setOf("id", "missing")) {
            fail(
                "positive control: expected to detect {id, missing} but found $missing. " +
                    "The rule has stopped detecting.",
            )
        }
    }

    @Test
    open fun positiveControlDetectsANewChatField() {
        // Synthetic: the chat message's own columns, plus one that a new column would add,
        // and a mapper that does not read it. The gate has to name the column.
        val entityParams =
            setOf(
                "id",
                "conversationId",
                "userId",
                "role",
                "content",
                "status",
                "position",
                "createdAt",
                "updatedAt",
                "editedAt",
            )
        val offenders =
            registrationOffenders(
                entityParams = mapOf("ChatMessageEntity" to entityParams),
                mappers =
                    mapOf(
                        "ChatMessageRecord.toEntity" to
                            ("ChatMessageEntity" to (entityParams - "editedAt")),
                    ),
                allowlist = emptyMap(),
            )
        assertTrue(
            offenders.any { it.contains("editedAt") },
            "a new chat column that no mapper reads must fail the gate: $offenders",
        )
    }

    @Test
    open fun positiveControlDetectsAnEntityWithNoMapper() {
        // Synthetic: an entity nobody registered a mapper for is checked by nothing, and a
        // column added to it would fail nothing. The gate has to say so.
        val offenders =
            registrationOffenders(
                entityParams = mapOf("ChatMessageEntity" to setOf("id", "position")),
                mappers = emptyMap(),
                allowlist = emptyMap(),
            )
        assertEquals(1, offenders.size)
        assertTrue(
            offenders.single().contains("ChatMessageEntity"),
            "the offender must name the entity nobody checked: $offenders",
        )
    }

    @Test
    open fun everyEntityParamAppearsInMapper() {
        val offenders =
            registrationOffenders(
                ENTITY_PARAMS,
                MAPPER_ENTITY_FIELDS_ACCESSED + MAPPER_NON_STANDARD_ACCESSED,
                FIELD_ALLOWLIST,
            )
        if (offenders.isEmpty()) return
        fail(
            "Entity mapper registration incomplete:\\n" +
                offenders.joinToString("\\n") { "  - $it" },
        )
    }

    /**
     * The gate's own completeness: an `@Entity` nobody registered is an entity whose
     * mapper is never checked, and adding a new one would not fail anything.
     *
     * This test is why the coverage of the other rules can be quoted at all. Before it,
     * the table held 6 of 11 entities and a seventh could be added in silence — the same
     * "declared but never applied" shape as
     * `2026-09-30-draft-save-failure-and-testtag-honesty`, in a different registry.
     */
    @Test
    open fun everyEntityIsEitherCheckedOrDeclaredUnmapped() {
        val registered =
            ENTITY_PARAMS.keys + SKIP_ENTITIES +
                UNMAPPED_ENTITIES.keys + PARTIAL_MAPPERS.keys
        val unregistered = DECLARED_ENTITIES - registered
        if (unregistered.isEmpty()) return
        fail(
            "@Entity class(es) present in the schema but absent from this gate:\n" +
                unregistered.joinToString("\n") { "  - $it" } +
                "\n\nAdd it to ENTITY_PARAMS + MAPPER_ENTITY_FIELDS_ACCESSED if it has a " +
                "mapper, or to UNMAPPED_ENTITIES with the reason it has none. An unchecked " +
                "column is reset by @Upsert on every write.",
        )
    }

    @Test
    open fun everyUnmappedDeclarationStatesAReason() {
        assertTrue(
            UNMAPPED_ENTITIES.values.none { it.isBlank() },
            "an UNMAPPED_ENTITIES entry without a reason is a hole with paperwork",
        )
    }

    @Test
    open fun everyUnmappedEntityStillExists() {
        """A stale exemption is an exemption nobody is looking at any more."""
        val stale = UNMAPPED_ENTITIES.keys - DECLARED_ENTITIES
        assertTrue(stale.isEmpty(), "UNMAPPED_ENTITIES names entities that no longer exist: $stale")
    }

    @Test
    open fun everyPartialMapperStillExists() {
        val stale = PARTIAL_MAPPERS.keys - DECLARED_ENTITIES
        assertTrue(stale.isEmpty(), "PARTIAL_MAPPERS names entities that no longer exist: $stale")
    }

    @Test
    open fun everyPartialMapperStatesWhyItIsPartial() {
        assertTrue(
            PARTIAL_MAPPERS.values.none { it.isBlank() },
            "a PARTIAL_MAPPERS entry without a reason is a silent exemption",
        )
    }

    @Test
    open fun theCategoriesDoNotOverlap() {
        """An entity in two categories is checked in one and exempted in the other."""
        val unmapped = UNMAPPED_ENTITIES.keys
        val partial = PARTIAL_MAPPERS.keys
        val checked = ENTITY_PARAMS.keys
        assertTrue(SKIP_ENTITIES.intersect(unmapped).isEmpty(), "entity is both skipped and unmapped")
        assertTrue(SKIP_ENTITIES.intersect(partial).isEmpty(), "entity is both skipped and partial")
        assertTrue(checked.intersect(unmapped).isEmpty(), "entity is both checked and unmapped")
        assertTrue(checked.intersect(partial).isEmpty(), "entity is both checked and partial")
    }

    @Test
    open fun everySkippedEntityStillExists() {
        val stale = SKIP_ENTITIES - DECLARED_ENTITIES
        assertTrue(stale.isEmpty(), "SKIP_ENTITIES names entities that no longer exist: $stale")
    }

    @Test
    open fun positiveControlDetectsAnUnregisteredEntity() {
        """The rule has to fail on the case it exists for, not merely pass on the real one."""
        val declared = setOf("TaskEntity", "LlmUsageEntity")
        val registered = setOf("TaskEntity")
        val skipped = emptySet<String>()
        val unmapped = emptyMap<String, String>()
        assertEquals(setOf("LlmUsageEntity"), declared - (registered + skipped + unmapped.keys))
    }

    @Test
    open fun everyMapperParamExistsInEntityOrIsSupplemental() {
        val offenders = mutableListOf<String>()
        for ((mapperName, pair) in MAPPER_ALL_PARAMS) {
            val (entityName, params) = pair
            val entityParams = ENTITY_PARAMS[entityName] ?: continue
            for (param in params) {
                if (param !in entityParams && param !in SUPPLEMENTAL_PARAMS) {
                    offenders.add(
                        "$mapperName: param '$param' is neither an entity field " +
                            "nor a known supplemental param",
                    )
                }
            }
        }
        if (offenders.isEmpty()) return
        fail(
            "Mapper param(s) not recognized:\\n" +
                offenders.joinToString("\\n") { "  - $it" },
        )
    }
}

// ── Parallel sub-suites (exploit maxParallelForks = 4) ────────────────────────
//
// Each subclass runs in its own JVM (forkEvery=1). The companion object's
// `DECLARED_ENTITIES` lazy val is evaluated once per subclass per JVM — one
// `declaredEntities()` scan, shared by all test methods in that subclass.
// Base-class tests that are overridden with empty bodies cost nothing.
//
// Group A: completeness of entity ↔ mapper field coverage
@Tag("slow")
@Suppress("EmptyFunctionBlock") // empty overrides delegate to parent; cost = zero
class EntityMapperCompletenessTestA : EntityMapperCompletenessTest() {
    override fun positiveControlDetectsAnEntityWithNoMapper() {}

    override fun everySkippedEntityStillExists() {}

    override fun everyUnmappedDeclarationStatesAReason() {}

    override fun everyUnmappedEntityStillExists() {}

    override fun everyPartialMapperStillExists() {}

    override fun everyPartialMapperStatesWhyItIsPartial() {}

    override fun theCategoriesDoNotOverlap() {}

    override fun positiveControlDetectsAnUnregisteredEntity() {}

    override fun everyMapperParamExistsInEntityOrIsSupplemental() {}
}

// Group B: entity registration completeness (unmapped / skipped / allowlist)
@Tag("slow")
@Suppress("EmptyFunctionBlock") // empty overrides delegate to parent; cost = zero
class EntityMapperCompletenessTestB : EntityMapperCompletenessTest() {
    override fun positiveControlDetectsANewChatField() {}

    override fun positiveControlDetectsMissingField() {}

    override fun everyEntityParamAppearsInMapper() {}

    override fun everyPartialMapperStillExists() {}

    override fun everyPartialMapperStatesWhyItIsPartial() {}

    override fun theCategoriesDoNotOverlap() {}

    override fun everyMapperParamExistsInEntityOrIsSupplemental() {}
}

// Group C: partial-mapper declarations and their reasons
@Tag("slow")
@Suppress("EmptyFunctionBlock") // empty overrides delegate to parent; cost = zero
class EntityMapperCompletenessTestC : EntityMapperCompletenessTest() {
    override fun positiveControlDetectsANewChatField() {}

    override fun positiveControlDetectsAnEntityWithNoMapper() {}

    override fun positiveControlDetectsMissingField() {}

    override fun everyEntityParamAppearsInMapper() {}

    override fun everySkippedEntityStillExists() {}

    override fun everyUnmappedDeclarationStatesAReason() {}

    override fun everyUnmappedEntityStillExists() {}

    override fun theCategoriesDoNotOverlap() {}

    override fun positiveControlDetectsAnUnregisteredEntity() {}

    override fun everyMapperParamExistsInEntityOrIsSupplemental() {}
}

// Group D: cross-category consistency + supplemental param contracts
@Tag("slow")
@Suppress("EmptyFunctionBlock") // empty overrides delegate to parent; cost = zero
class EntityMapperCompletenessTestD : EntityMapperCompletenessTest() {
    override fun positiveControlDetectsANewChatField() {}

    override fun positiveControlDetectsAnEntityWithNoMapper() {}

    override fun positiveControlDetectsMissingField() {}

    override fun everyEntityParamAppearsInMapper() {}

    override fun everySkippedEntityStillExists() {}

    override fun everyUnmappedDeclarationStatesAReason() {}

    override fun everyUnmappedEntityStillExists() {}

    override fun everyPartialMapperStillExists() {}

    override fun everyPartialMapperStatesWhyItIsPartial() {}

    override fun positiveControlDetectsAnUnregisteredEntity() {}
}
