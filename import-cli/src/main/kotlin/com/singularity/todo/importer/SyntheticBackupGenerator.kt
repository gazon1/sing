package com.singularity.todo.importer

import com.singularity.todo.core.backup.AgendaViewDto
import com.singularity.todo.core.backup.BackupFormat
import com.singularity.todo.core.backup.BackupPayload
import com.singularity.todo.core.backup.ChecklistItemDto
import com.singularity.todo.core.backup.NoteDto
import com.singularity.todo.core.backup.ProjectDto
import com.singularity.todo.core.backup.ProjectReminderDto
import com.singularity.todo.core.backup.ProjectTagGroupDto
import com.singularity.todo.core.backup.SavedSearchDto
import com.singularity.todo.core.backup.TagDto
import com.singularity.todo.core.backup.TagGroupDto
import com.singularity.todo.core.backup.TaskDependencyDto
import com.singularity.todo.core.backup.TaskDto
import com.singularity.todo.core.backup.TaskReminderDto
import com.singularity.todo.core.backup.TaskTagDto
import com.singularity.todo.core.backup.TimeEntryDto
import com.singularity.todo.feature.agenda.domain.logic.AgendaPresets
import com.singularity.todo.feature.agenda.domain.model.toSectionsJson
import kotlinx.datetime.LocalTime
import kotlinx.serialization.Serializable
import org.jgrapht.generate.GnmRandomGraphGenerator
import org.jgrapht.graph.DefaultEdge
import org.jgrapht.graph.SimpleGraph
import org.jgrapht.util.SupplierUtil
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.random.Random

/** Named scale profiles. Actual support is gated by archive budget + import verification. */
enum class GenerateProfile(val taskCount: Int) {
    TASKS_1K(1_000),
    TASKS_10K(10_000),
    TASKS_50K(50_000),
    TASKS_100K(100_000),
    ;

    val cliName: String = name.removePrefix("TASKS_").lowercase()

    companion object {
        fun fromCliName(value: String): GenerateProfile? =
            entries.firstOrNull { it.cliName.equals(value, ignoreCase = true) }
    }
}

@Serializable
data class GenerateParams(
    val seed: Long,
    val profile: String? = null,
    val tasks: Int,
    val projects: Int,
    val taskHierarchyDepth: Int,
    val subtaskShare: Double,
    val tags: Int,
    val dependencyDensity: Double,
    val notes: Int,
    val checklistItems: Int,
    val agendaViews: Int = 0,
    val taskReminders: Int = 0,
    val projectReminders: Int = 0,
    val tagGroups: Int = 0,
    val projectTagGroups: Int = 0,
    val savedSearches: Int = 0,
    val timeEntries: Int = 0,
    /** Share of tasks that carry a due date, `0.0..1.0`. */
    val dueDateShare: Double = 0.75,
    /** First day of the due-date window, inclusive, as an offset in days from the base epoch. */
    val dueDateWindowStartDays: Int = -30,
    /** End of the due-date window, **exclusive**, as an offset in days from the base epoch. */
    val dueDateWindowEndDays: Int = 120,
    /** Share of tasks that are completed, `0.0..1.0`. */
    val completedShare: Double = 0.20,
    /** Share of the not-completed tasks claimed as `next_up`, `0.0..1.0`. */
    val nextUpShare: Double = 0.19,
    /** Share of the not-completed tasks claimed as `in_progress`, `0.0..1.0`. */
    val inProgressShare: Double = 0.13,
    /**
     * Relative weight of each priority, in the order `none, low, medium, high,
     * urgent`. Weights are normalised, so `[0.0, 0.0, 0.0, 0.0, 1.0]` gives every
     * task `urgent` and `[1, 1, 1, 1, 1]` is uniform. Every weight is non-negative
     * and at least one is positive.
     */
    val priorityWeights: List<Double> = listOf(1.0, 1.0, 1.0, 1.0, 1.0),
)

@Serializable
data class GenerateManifest(
    val generatorVersion: Int = GENERATOR_VERSION,
    val seed: Long,
    val profile: String? = null,
    val params: GenerateParams,
    val actualCounts: ActualCounts,
    val schemaVersion: Int,
    val payloadChecksum: String,
    /** Schema version of the scenario config this dataset was generated from; null for flat-flag runs. */
    val configVersion: Int? = null,
)

@Serializable
data class ActualCounts(
    val tasks: Int,
    val projects: Int,
    val tags: Int,
    val notes: Int,
    val checklistItems: Int,
    val taskDependencies: Int,
    val taskTags: Int,
    val agendaViews: Int = 0,
    val taskReminders: Int = 0,
    val projectReminders: Int = 0,
    val tagGroups: Int = 0,
    val projectTagGroups: Int = 0,
    val savedSearches: Int = 0,
    val timeEntries: Int = 0,
)

/**
 * The logical result of generation. Its [manifest] is generation metadata only:
 * [GenerateManifest.payloadChecksum] is finalized by [SyntheticBackupPreparation],
 * so consumers that need the published checksum must use [PreparedDataset].
 */
data class GeneratedDataset(val payload: BackupPayload, val manifest: GenerateManifest)

/** Everything a named profile fixes besides its task count. */
data class ProfileComposition(
    val projects: Int,
    val taskHierarchyDepth: Int,
    val subtaskShare: Double,
    val tags: Int,
    val dependencyDensity: Double,
    val notes: Int,
    val checklistItems: Int,
)

@Suppress("TooManyFunctions", "LargeClass")
object SyntheticBackupGenerator {
    private const val BASE_EPOCH_MS = 1_735_689_600_000L // 2025-01-01T00:00:00Z
    private const val DAY_MS = 86_400_000L
    private val PRIORITIES = listOf("none", "low", "medium", "high", "urgent")

    /**
     * The composition each named profile carries.
     *
     * A profile is a promise that the dataset fits [ArchiveBudget.MAX_TOTAL_BYTES]
     * and round-trips through the codec — not a promise about a task count. The
     * compositions below were measured against the budget, not derived from the
     * task count: the first version multiplied the task count by two and made both
     * 50k and 100k exceed the 64 MB ceiling, so the two names a caller reaches for
     * at scale produced no archive at all.
     */
    internal val PROFILE_COMPOSITIONS: Map<GenerateProfile, ProfileComposition> =
        mapOf(
            GenerateProfile.TASKS_1K to
                ProfileComposition(
                    projects = 20,
                    taskHierarchyDepth = 3,
                    subtaskShare = 0.25,
                    tags = 30,
                    dependencyDensity = 0.15,
                    notes = 100,
                    checklistItems = 2_000,
                ),
            GenerateProfile.TASKS_10K to
                ProfileComposition(
                    projects = 100,
                    taskHierarchyDepth = 4,
                    subtaskShare = 0.25,
                    tags = 100,
                    dependencyDensity = 0.15,
                    notes = 1_000,
                    checklistItems = 20_000,
                ),
            // 50k spends 71% of the budget. Density drops against 10k: the checklist
            // count is 0.5 per task rather than 2, and notes are 40 per 1k tasks rather
            // than 100. That is the budget, not a preference — a 50k profile at 10k's
            // density reached 69.5 MB and was refused by the archive limit.
            GenerateProfile.TASKS_50K to
                ProfileComposition(
                    projects = 250,
                    taskHierarchyDepth = 5,
                    subtaskShare = 0.25,
                    tags = 120,
                    dependencyDensity = 0.10,
                    notes = 2_000,
                    checklistItems = 25_000,
                ),
            // 100k is the largest provided profile and it spends 98% of the budget:
            // its task rows alone are ~61.7 MB of the 64 MB limit, so it carries no
            // tags, notes or checklist items and only a token dependency graph. The
            // bound is serialized size, not the task count — a custom dataset above
            // 100k is allowed and fails the budget check only if it is really too big.
            GenerateProfile.TASKS_100K to
                ProfileComposition(
                    projects = 300,
                    taskHierarchyDepth = 5,
                    subtaskShare = 0.25,
                    tags = 0,
                    dependencyDensity = 0.02,
                    notes = 0,
                    checklistItems = 0,
                ),
        )

    fun defaultParams(
        profile: GenerateProfile,
        seed: Long,
    ): GenerateParams {
        val composition = PROFILE_COMPOSITIONS.getValue(profile)
        return GenerateParams(
            seed = seed,
            profile = profile.cliName,
            tasks = profile.taskCount,
            projects = composition.projects,
            taskHierarchyDepth = composition.taskHierarchyDepth,
            subtaskShare = composition.subtaskShare,
            tags = composition.tags,
            dependencyDensity = composition.dependencyDensity,
            notes = composition.notes,
            checklistItems = composition.checklistItems,
        )
    }

    /**
     * The built-in custom defaults, for callers that pass no profile: only
     * `seed` and `tasks` are required, the rest keep their `GenerateParams`
     * defaults.
     */
    fun customDefaults(
        seed: Long,
        tasks: Int,
    ): GenerateParams =
        GenerateParams(
            seed = seed,
            tasks = tasks,
            projects = 0,
            taskHierarchyDepth = 1,
            subtaskShare = 0.0,
            tags = 0,
            dependencyDensity = 0.0,
            notes = 0,
            checklistItems = 0,
        )

    fun generate(params: GenerateParams): GeneratedDataset {
        validate(params)
        val random = Random(params.seed)
        // A separate, explicitly seeded random stream for decorative text. It never
        // feeds the kotlin.random.Random stream above, so provider call order cannot
        // perturb IDs, references, dates, status, priority or other domain fields.
        val textProvider = SyntheticBackupDataProvider(params.seed xor 0x5EED_F00D_1234_5678L)
        val projects = generateProjects(params, random, textProvider)
        val tagGroups = generateTagGroups(params, textProvider)
        val tags = generateTags(params, tagGroups, random, textProvider)
        val tasks = generateTasks(params, projects, random, textProvider)
        val taskTags = generateTaskTags(tasks, tags, random)
        val notes = generateNotes(params, tasks, projects, random, textProvider)
        val checklistItems = generateChecklistItems(params, tasks, random, textProvider)
        val agendaViews = generateAgendaViews(params, textProvider)
        val taskReminders = generateTaskReminders(params, tasks, agendaViews, random)
        val projectReminders = generateProjectReminders(params, projects)
        val projectTagGroups = generateProjectTagGroups(params, projects, tagGroups)
        val savedSearches = generateSavedSearches(params, textProvider)
        val timeEntries = generateTimeEntries(params, tasks)
        // Dependencies use an independent deterministic RNG (derived from seed), so dependency
        // generation does not consume the main Random stream. This keeps dependency selection
        // independent, but it also means v3 shifts the main-stream positions for generators that
        // previously ran after dependencies in v2 (notes/checklistItems/taskReminders). v3
        // therefore intentionally changes dependency edges and those post-dependency random fields
        // relative to v2; see GENERATOR_VERSION.
        val dependencies = generateDependencies(tasks, params)

        val payload =
            BackupPayload(
                schemaVersion = BackupFormat.json_schema_version,
                tasks = tasks,
                notes = notes,
                projects = projects,
                tags = tags,
                taskTags = taskTags,
                taskDependencies = dependencies,
                checklistItems = checklistItems,
                agendaViews = agendaViews,
                taskReminders = taskReminders,
                projectReminders = projectReminders,
                tagGroups = tagGroups,
                projectTagGroups = projectTagGroups,
                savedSearches = savedSearches,
                timeEntries = timeEntries,
            )

        val manifest =
            GenerateManifest(
                seed = params.seed,
                profile = params.profile,
                params = params,
                actualCounts = actualCountsOf(payload),
                schemaVersion = payload.schemaVersion,
                payloadChecksum = "",
            )
        return GeneratedDataset(payload, manifest)
    }

    /**
     * The counts of the payload that was generated.
     *
     * The sidecar carries these counts, and the sidecar is checked against
     * the payload it is published with — one function for both, so the two
     * cannot drift apart.
     */
    fun actualCountsOf(payload: BackupPayload): ActualCounts =
        ActualCounts(
            tasks = payload.tasks.size,
            projects = payload.projects.size,
            tags = payload.tags.size,
            notes = payload.notes.size,
            checklistItems = payload.checklistItems.size,
            taskDependencies = payload.taskDependencies.size,
            taskTags = payload.taskTags.size,
            agendaViews = payload.agendaViews.size,
            taskReminders = payload.taskReminders.size,
            projectReminders = payload.projectReminders.size,
            tagGroups = payload.tagGroups.size,
            projectTagGroups = payload.projectTagGroups.size,
            savedSearches = payload.savedSearches.size,
            timeEntries = payload.timeEntries.size,
        )

    fun validate(params: GenerateParams) {
        require(params.tasks > 0) { "tasks must be > 0" }
        require(params.projects >= 0) { "projects must be >= 0" }
        require(params.taskHierarchyDepth >= 1) { "taskHierarchyDepth must be >= 1" }
        require(params.subtaskShare in 0.0..1.0) { "subtaskShare must be in 0.0..1.0" }
        require(params.tags >= 0) { "tags must be >= 0" }
        require(params.dependencyDensity in 0.0..1.0) { "dependencyDensity must be in 0.0..1.0" }
        require(params.notes >= 0) { "notes must be >= 0" }
        require(params.checklistItems >= 0) { "checklistItems must be >= 0" }
        require(params.agendaViews >= 0) { "agendaViews must be >= 0" }
        require(params.taskReminders >= 0) { "taskReminders must be >= 0" }
        require(params.projectReminders >= 0) { "projectReminders must be >= 0" }
        require(params.tagGroups >= 0) { "tagGroups must be >= 0" }
        require(params.projectTagGroups >= 0) { "projectTagGroups must be >= 0" }
        require(params.savedSearches >= 0) { "savedSearches must be >= 0" }
        require(params.timeEntries >= 0) { "timeEntries must be >= 0" }
        if (params.projectTagGroups > 0) {
            require(params.projects > 0 && params.tagGroups > 0) {
                "projectTagGroups requires projects and tagGroups"
            }
            require(params.projectTagGroups.toLong() <= params.projects.toLong() * params.tagGroups.toLong()) {
                "projectTagGroups exceeds available project/tagGroup pairs"
            }
        }
        if (params.taskReminders > 0) require(params.tasks > 0) { "taskReminders requires tasks" }
        if (params.projectReminders > 0) require(params.projects > 0) { "projectReminders requires projects" }
        if (params.timeEntries > 0) require(params.tasks > 0) { "timeEntries requires tasks" }
        require(params.dueDateShare in 0.0..1.0) { "dueDateShare must be in 0.0..1.0" }
        require(params.dueDateWindowStartDays < params.dueDateWindowEndDays) {
            "dueDateWindowStartDays must be below dueDateWindowEndDays"
        }
        require(params.completedShare in 0.0..1.0) { "completedShare must be in 0.0..1.0" }
        require(params.nextUpShare in 0.0..1.0) { "nextUpShare must be in 0.0..1.0" }
        require(params.inProgressShare in 0.0..1.0) { "inProgressShare must be in 0.0..1.0" }
        require(params.nextUpShare + params.inProgressShare <= 1.0) {
            "nextUpShare + inProgressShare must not exceed 1.0 — they split the not-completed tasks"
        }
        require(params.priorityWeights.size == PRIORITIES.size) {
            "priorityWeights must hold ${PRIORITIES.size} values, in the order ${PRIORITIES.joinToString()}"
        }
        require(params.priorityWeights.all { it >= 0.0 }) { "priorityWeights must not be negative" }
        require(params.priorityWeights.all { it.isFinite() }) {
            "priorityWeights must be finite — an infinite or NaN weight has no ratio to the others"
        }
        require(params.priorityWeights.any { it > 0.0 }) { "priorityWeights needs at least one positive weight" }
        val maxSubtasks = if (params.taskHierarchyDepth <= 1) 0 else params.tasks - 1
        val requestedSubtasks = (params.tasks * params.subtaskShare).roundToInt()
        require(requestedSubtasks <= maxSubtasks) {
            "subtaskShare requires $requestedSubtasks subtasks but taskHierarchyDepth=${params.taskHierarchyDepth} allows at most $maxSubtasks"
        }
    }

    private fun generateProjects(
        params: GenerateParams,
        random: Random,
        textProvider: SyntheticBackupDataProvider,
    ): List<ProjectDto> =
        List(params.projects) { index ->
            val id = deterministicId("project", index, params.seed)
            val parentId =
                if (index > 0 && params.taskHierarchyDepth > 1 && random.nextDouble() < 0.3) {
                    // parent must be earlier index to keep hierarchy acyclic and bounded
                    val maxParent = index - 1
                    val candidate = random.nextInt(maxParent + 1)
                    deterministicId("project", candidate, params.seed)
                } else {
                    null
                }
            val createdAt = BASE_EPOCH_MS + index * 1_000L
            ProjectDto(
                id = id,
                name = textProvider.projectName(),
                color = deterministicColor(index, params.seed),
                description = textProvider.projectDescription(),
                createdAt = createdAt,
                updatedAt = createdAt + 500L,
                parentId = parentId,
                sortOrder = index,
            )
        }.let { projects -> sanitizeProjectHierarchy(projects, params.taskHierarchyDepth) }

    private fun sanitizeProjectHierarchy(
        projects: List<ProjectDto>,
        maxDepth: Int,
    ): List<ProjectDto> {
        if (projects.isEmpty()) return projects
        val byId = LinkedHashMap<String, ProjectDto>(projects.size * 2)
        projects.forEach { byId[it.id] = it }

        // Break any accidental cycles using the library cycle detector.
        // Project generation already produces parent-earlier-index edges (acyclic by construction),
        // but this keeps the sanitizer correct for defensive/future changes.
        while (true) {
            val graph = SyntheticBackupGraphs.hierarchyGraph(byId.keys) { id -> byId[id]?.parentId }
            val cycleVertex = SyntheticBackupGraphs.findCycleVertex(graph) ?: break
            val project = byId.getValue(cycleVertex)
            byId[cycleVertex] = project.copy(parentId = null)
        }

        // Enforce depth deterministically by walking from roots downward (BFS depths). Detach only
        // nodes exactly at maxDepth + 1, then recompute depths. This preserves the internal
        // hierarchy of detached subtrees (same repair policy as the previous implementation) while
        // using JGraphT's iterative traversal for depth computation.
        var changed = true
        while (changed) {
            changed = false
            val graph = SyntheticBackupGraphs.hierarchyGraph(byId.keys) { id -> byId[id]?.parentId }
            val depths = SyntheticBackupGraphs.depthsByParentChildBfs(graph)
            for (project in projects) {
                val current = byId.getValue(project.id)
                val depth = depths[current.id] ?: 1
                if (current.parentId != null && depth == maxDepth + 1) {
                    byId[current.id] = current.copy(parentId = null)
                    changed = true
                }
            }
        }

        return projects.map { byId.getValue(it.id) }
    }

    private fun generateTags(
        params: GenerateParams,
        tagGroups: List<TagGroupDto>,
        random: Random,
        textProvider: SyntheticBackupDataProvider,
    ): List<TagDto> =
        List(params.tags) { index ->
            val createdAt = BASE_EPOCH_MS + index * 500L
            val groupId =
                if (tagGroups.isNotEmpty() && random.nextDouble() < 0.6) {
                    tagGroups[random.nextInt(tagGroups.size)].id
                } else {
                    null
                }
            TagDto(
                id = deterministicId("tag", index, params.seed),
                name = textProvider.tagName(),
                color = deterministicColor(index + 10_000, params.seed),
                createdAt = createdAt,
                updatedAt = createdAt + 100L,
                groupId = groupId,
                sortOrder = index,
            )
        }

    private fun generateTasks(
        params: GenerateParams,
        projects: List<ProjectDto>,
        random: Random,
        textProvider: SyntheticBackupDataProvider,
    ): List<TaskDto> {
        val subtaskCount = min(params.tasks - 1, (params.tasks * params.subtaskShare).roundToInt()).coerceAtLeast(0)
        val topLevelCount = params.tasks - subtaskCount
        val tasks = ArrayList<TaskDto>(params.tasks)

        for (i in 0 until topLevelCount) {
            tasks.add(
                buildTask(
                    index = i,
                    parentTaskId = null,
                    params = params,
                    projects = projects,
                    random = random,
                    textProvider = textProvider,
                ),
            )
        }

        // Create subtasks by attaching to existing tasks, respecting max depth.
        //
        // The parent is drawn from the tasks that can still take a child, not from all
        // tasks: a uniform draw over the whole list spends its attempts on tasks that
        // are already at `taskHierarchyDepth`, and with a shallow hierarchy almost every
        // task becomes ineligible, so the loop exhausted its attempt budget and threw
        // for parameters `validate()` had accepted.
        val depthById = HashMap<String, Int>(params.tasks * 2)
        for (t in tasks) depthById[t.id] = 1
        val eligibleParents = tasks.filterTo(ArrayList(tasks.size)) { 1 < params.taskHierarchyDepth }
        var createdSubtasks = 0
        while (createdSubtasks < subtaskCount) {
            if (eligibleParents.isEmpty()) break
            val parent = eligibleParents[random.nextInt(eligibleParents.size)]
            val parentDepth = depthById.getValue(parent.id)
            val index = topLevelCount + createdSubtasks
            val child =
                buildTask(
                    index = index,
                    parentTaskId = parent.id,
                    params = params,
                    projects = projects,
                    random = random,
                    forceProjectId = parent.projectId,
                    forceProjectSpecified = true,
                    textProvider = textProvider,
                )
            tasks.add(child)
            val childDepth = parentDepth + 1
            depthById[child.id] = childDepth
            if (childDepth < params.taskHierarchyDepth) eligibleParents.add(child)
            createdSubtasks++
        }
        require(createdSubtasks == subtaskCount) {
            "Could not generate requested subtasks: wanted $subtaskCount, got $createdSubtasks " +
                "(taskHierarchyDepth=${params.taskHierarchyDepth}, tasks=${params.tasks})"
        }
        // stable order by index-encoded id already; keep as generated
        return tasks
    }

    private fun buildTask(
        index: Int,
        parentTaskId: String?,
        params: GenerateParams,
        projects: List<ProjectDto>,
        random: Random,
        forceProjectId: String? = null,
        forceProjectSpecified: Boolean = false,
        textProvider: SyntheticBackupDataProvider,
    ): TaskDto {
        val id = deterministicId("task", index, params.seed)
        val createdAt = BASE_EPOCH_MS + index * 60_000L
        val dueOffsetDays = random.nextInt(params.dueDateWindowStartDays, params.dueDateWindowEndDays)
        val hasDueDate = random.nextDouble() < params.dueDateShare
        val dueDate = if (hasDueDate) epochDayString(BASE_EPOCH_MS + dueOffsetDays * DAY_MS) else null
        val statusRoll = random.nextDouble()
        val completedAt =
            when {
                statusRoll < params.completedShare -> createdAt + 3_600_000L
                else -> null
            }
        // The remaining share is split between the open states, so completed and
        // next_up/in_progress can be dialled in independently of each other.
        val openRoll = (statusRoll - params.completedShare) / (1.0 - params.completedShare).coerceAtLeast(1e-9)
        val workflowState =
            when {
                completedAt != null -> "open"
                openRoll < params.nextUpShare -> "next_up"
                openRoll < params.nextUpShare + params.inProgressShare -> "in_progress"
                else -> "open"
            }
        val priority = pickPriority(params.priorityWeights, random)
        val projectId =
            if (forceProjectSpecified) {
                forceProjectId
            } else {
                projects.takeIf { it.isNotEmpty() }?.let {
                    if (random.nextDouble() < 0.8) it[random.nextInt(it.size)].id else null
                }
            }
        return TaskDto(
            id = id,
            title = textProvider.taskTitle(),
            description = textProvider.taskDescription(),
            priority = priority,
            kind = "task",
            projectId = projectId,
            parentTaskId = parentTaskId,
            sortOrder = index,
            dueDate = dueDate,
            dueTime =
                if (hasDueDate &&
                    random.nextDouble() < 0.4
                ) {
                    LocalTime(random.nextInt(0, 24), listOf(0, 15, 30, 45)[random.nextInt(4)])
                } else {
                    null
                },
            completedAt = completedAt,
            workflowState = workflowState,
            createdAt = createdAt,
            updatedAt = createdAt + 1_000L,
        )
    }

    /**
     * Draws a priority from [weights], which run in [PRIORITIES] order.
     *
     * One `nextDouble` sees a [0, total) interval cut into one band per priority, so
     * the draw consumes a single random value whatever the weights are — the payload
     * stays reproducible for a seed that way.
     *
     * The weights are scaled by their largest value first. Weights are relative, so
     * the ratios are all that matter, and scaling keeps the running total bounded:
     * summing raw values can overflow to infinity for weights `validate()` accepts,
     * which turned the roll into NaN and pinned every task to the last weighted
     * priority.
     */
    private fun pickPriority(
        weights: List<Double>,
        random: Random,
    ): String {
        val largest = weights.max()
        val scaled = weights.map { it / largest }
        val total = scaled.sum()
        var roll = random.nextDouble() * total
        for (index in PRIORITIES.indices) {
            roll -= scaled[index]
            if (roll < 0.0) return PRIORITIES[index]
        }
        // A roll landing exactly on the total (or a rounding residue) belongs to the
        // last priority that carries weight.
        val lastWeighted = PRIORITIES.indices.last { scaled[it] > 0.0 }
        return PRIORITIES[lastWeighted]
    }

    private fun generateTaskTags(
        tasks: List<TaskDto>,
        tags: List<TagDto>,
        random: Random,
    ): List<TaskTagDto> {
        if (tags.isEmpty() || tasks.isEmpty()) return emptyList()
        val out = ArrayList<TaskTagDto>(tasks.size)
        for (task in tasks) {
            val countWanted =
                when (random.nextInt(4)) {
                    0 -> 0
                    1 -> 1
                    2 -> 2
                    else -> 3
                }
            // Never ask for more distinct tags than exist: `chosen` is a set of
            // tag indexes, so a count above `tags.size` can never be reached and
            // the draw below would spin forever.
            val count = min(countWanted, tags.size)
            if (count == 0) continue
            val chosen = HashSet<Int>(count * 2)
            while (chosen.size < count) chosen.add(random.nextInt(tags.size))
            for (tagIndex in chosen.sorted()) {
                out.add(TaskTagDto(taskId = task.id, tagId = tags[tagIndex].id))
            }
        }
        return out
    }

    private fun generateDependencies(
        tasks: List<TaskDto>,
        params: GenerateParams,
    ): List<TaskDependencyDto> {
        if (params.dependencyDensity <= 0.0) return emptyList()

        val nodeCount = tasks.size
        val possibleEdges = nodeCount.toLong() * (nodeCount - 1L) / 2L
        val requestedEdges =
            (nodeCount.toDouble() * params.dependencyDensity).roundToInt().coerceAtLeast(0)

        require(requestedEdges.toLong() <= possibleEdges) {
            "dependencyDensity requests $requestedEdges edges but only $possibleEdges unique DAG edges are possible for $nodeCount tasks"
        }

        if (requestedEdges == 0) return emptyList()

        // DAG by construction: pick unique undirected pairs with JGraphT's GnmRandomGraphGenerator,
        // then orient each pair as (laterIndex -> earlierIndex). The vertex rank is the task list
        // index, which is stable and already deterministic.
        //
        // Determinism: use an independent RNG derived from the seed (not the main Random stream)
        // so changing the dependency algorithm does not shift unrelated random consumption for
        // notes/checklist items/reminders/etc. The dependency output itself is versioned (v3).
        val jgraphtRandom = java.util.Random(Random(params.seed xor DEPENDENCY_RANDOM_SALT).nextLong())
        val graph =
            SimpleGraph<Int, DefaultEdge>(
                SupplierUtil.createIntegerSupplier(),
                SupplierUtil.DEFAULT_EDGE_SUPPLIER,
                false,
            )
        GnmRandomGraphGenerator<Int, DefaultEdge>(nodeCount, requestedEdges, jgraphtRandom, false, false)
            .generateGraph(graph)

        val ids = tasks.map { it.id }
        val result = ArrayList<TaskDependencyDto>(requestedEdges)
        for (edge in graph.edgeSet()) {
            val source = graph.getEdgeSource(edge)
            val target = graph.getEdgeTarget(edge)
            val fromIndex = maxOf(source, target)
            val toIndex = minOf(source, target)
            result.add(TaskDependencyDto(taskId = ids[fromIndex], dependsOnTaskId = ids[toIndex], verb = "BLOCKS"))
        }
        // Stable output order: by (fromIndex, toIndex) derived from ids list positions.
        // JGraphT edge set iteration order is tied to the graph's edge store; sort explicitly.
        val indexById = ids.withIndex().associate { (i, id) -> id to i }
        result.sortWith(compareBy({ indexById.getValue(it.taskId) }, { indexById.getValue(it.dependsOnTaskId) }))

        require(result.size == requestedEdges) {
            "dependency generation produced ${result.size} edges but requested $requestedEdges"
        }
        return result
    }

    private fun generateNotes(
        params: GenerateParams,
        tasks: List<TaskDto>,
        projects: List<ProjectDto>,
        random: Random,
        textProvider: SyntheticBackupDataProvider,
    ): List<NoteDto> {
        if (params.notes <= 0) return emptyList()
        return List(params.notes) { index ->
            val createdAt = BASE_EPOCH_MS + index * 90_000L
            val attachToTask = tasks.isNotEmpty() && random.nextDouble() < 0.7
            val taskId = if (attachToTask) tasks[random.nextInt(tasks.size)].id else null
            val projectId =
                if (!attachToTask && projects.isNotEmpty() && random.nextDouble() < 0.6) {
                    projects[random.nextInt(projects.size)].id
                } else {
                    null
                }
            val body = textProvider.noteBody()
            NoteDto(
                id = deterministicId("note", index, params.seed),
                title = textProvider.noteTitle(),
                bodyMarkdown = body,
                bodyHtml = LegacyText.toHtml(body),
                taskId = taskId,
                projectId = projectId,
                wordCount = wordCount(body),
                charCount = body.length,
                createdAt = createdAt,
                updatedAt = createdAt + 500L,
            )
        }
    }

    private fun generateChecklistItems(
        params: GenerateParams,
        tasks: List<TaskDto>,
        random: Random,
        textProvider: SyntheticBackupDataProvider,
    ): List<ChecklistItemDto> {
        if (params.checklistItems <= 0 || tasks.isEmpty()) return emptyList()
        return List(params.checklistItems) { index ->
            val task = tasks[index % tasks.size]
            val createdAt = BASE_EPOCH_MS + index * 30_000L
            ChecklistItemDto(
                id = deterministicId("check", index, params.seed),
                taskId = task.id,
                title = textProvider.checklistTitle(),
                isCompleted = random.nextDouble() < 0.35,
                sortOrder = index / tasks.size,
                createdAt = createdAt,
                updatedAt = createdAt + 100L,
            )
        }
    }

    private fun generateAgendaViews(
        params: GenerateParams,
        textProvider: SyntheticBackupDataProvider,
    ): List<AgendaViewDto> {
        if (params.agendaViews <= 0) return emptyList()
        return List(params.agendaViews) { index ->
            val createdAt = BASE_EPOCH_MS + index * 100_000L
            val definition =
                when (index % 3) {
                    0 -> AgendaPresets.Today
                    1 -> AgendaPresets.Inbox
                    else -> AgendaPresets.Upcoming
                }
            AgendaViewDto(
                id = deterministicId("agendaview", index, params.seed),
                name = textProvider.agendaViewName(),
                sectionsJson = definition.toSectionsJson(),
                createdAt = createdAt,
                updatedAt = createdAt + 500L,
            )
        }
    }

    private fun generateTaskReminders(
        params: GenerateParams,
        tasks: List<TaskDto>,
        agendaViews: List<AgendaViewDto>,
        random: Random,
    ): List<TaskReminderDto> {
        if (params.taskReminders <= 0 || tasks.isEmpty()) return emptyList()
        return List(params.taskReminders) { index ->
            val task = tasks[index % tasks.size]
            val createdAt = BASE_EPOCH_MS + index * 40_000L
            val viewId =
                if (agendaViews.isNotEmpty() && random.nextDouble() < 0.4) {
                    agendaViews[random.nextInt(agendaViews.size)].id
                } else {
                    null
                }
            TaskReminderDto(
                id = deterministicId("taskreminder", index, params.seed),
                taskId = task.id,
                type = if (random.nextDouble() < 0.5) "gentle" else "annoying",
                offsetMinutes = listOf(0, 15, 30, 60)[random.nextInt(4)],
                fireAt = createdAt + 3_600_000L,
                recurringPattern = null,
                viewId = viewId,
                lastFiredAt = null,
                createdAt = createdAt,
                updatedAt = createdAt + 100L,
            )
        }
    }

    private fun generateProjectReminders(
        params: GenerateParams,
        projects: List<ProjectDto>,
    ): List<ProjectReminderDto> {
        if (params.projectReminders <= 0 || projects.isEmpty()) return emptyList()
        return List(params.projectReminders) { index ->
            val project = projects[index % projects.size]
            val createdAt = BASE_EPOCH_MS + index * 45_000L
            ProjectReminderDto(
                id = deterministicId("projectreminder", index, params.seed),
                projectId = project.id,
                fireAt = createdAt + 3_600_000L,
                lastFiredAt = null,
                createdAt = createdAt,
                updatedAt = createdAt + 100L,
            )
        }
    }

    private fun generateTagGroups(
        params: GenerateParams,
        textProvider: SyntheticBackupDataProvider,
    ): List<TagGroupDto> {
        if (params.tagGroups <= 0) return emptyList()
        return List(params.tagGroups) { index ->
            val createdAt = BASE_EPOCH_MS + index * 70_000L
            TagGroupDto(
                id = deterministicId("taggroup", index, params.seed),
                name = textProvider.tagGroupName(),
                color = deterministicColor(index + 20_000, params.seed),
                createdAt = createdAt,
                updatedAt = createdAt + 100L,
                deletedAt = null,
            )
        }
    }

    private fun generateProjectTagGroups(
        params: GenerateParams,
        projects: List<ProjectDto>,
        tagGroups: List<TagGroupDto>,
    ): List<ProjectTagGroupDto> {
        if (params.projectTagGroups <= 0 || projects.isEmpty() || tagGroups.isEmpty()) return emptyList()
        val out = ArrayList<ProjectTagGroupDto>(params.projectTagGroups)
        outer@ for (project in projects) {
            for (group in tagGroups) {
                if (out.size >= params.projectTagGroups) break@outer
                out.add(ProjectTagGroupDto(projectId = project.id, tagGroupId = group.id))
            }
        }
        return out
    }

    private fun generateSavedSearches(
        params: GenerateParams,
        textProvider: SyntheticBackupDataProvider,
    ): List<SavedSearchDto> {
        if (params.savedSearches <= 0) return emptyList()
        return List(params.savedSearches) { index ->
            val createdAt = BASE_EPOCH_MS + index * 80_000L
            SavedSearchDto(
                id = deterministicId("savedsearch", index, params.seed),
                name = textProvider.savedSearchName(),
                queryString = "state:active",
                createdAt = createdAt,
                updatedAt = createdAt + 100L,
            )
        }
    }

    private fun generateTimeEntries(
        params: GenerateParams,
        tasks: List<TaskDto>,
    ): List<TimeEntryDto> {
        if (params.timeEntries <= 0 || tasks.isEmpty()) return emptyList()
        return List(params.timeEntries) { index ->
            val task = tasks[index % tasks.size]
            val startedAt = BASE_EPOCH_MS + index * 50_000L
            TimeEntryDto(
                id = deterministicId("timeentry", index, params.seed),
                taskId = task.id,
                startedAt = startedAt,
                endedAt = startedAt + 3_600_000L,
                kind = "Work",
                source = "Manual",
                note = null,
                createdAt = startedAt,
                updatedAt = startedAt + 100L,
                deletedAt = null,
            )
        }
    }

    private fun deterministicId(
        kind: String,
        index: Int,
        seed: Long,
    ): String {
        val h1 = mix64(seed xor kind.hashCode().toLong() xor (index.toLong() * 0x9E3779B97F4A7C15uL.toLong()))
        val h2 = mix64(h1 xor 0xBF58476D1CE4E5B9uL.toLong() xor index.toLong())
        val bytes = ByteArray(16)
        for (i in 0 until 8) bytes[i] = ((h1 ushr (8 * i)) and 0xFF).toByte()
        for (i in 0 until 8) bytes[8 + i] = ((h2 ushr (8 * i)) and 0xFF).toByte()
        bytes[6] = (bytes[6].toInt() and 0x0F or 0x40).toByte() // version 4
        bytes[8] = (bytes[8].toInt() and 0x3F or 0x80).toByte() // variant
        return bytes
            .joinToString("") { b -> (b.toInt() and 0xFF).toString(16).padStart(2, '0') }
            .let { hex ->
                "${hex.substring(
                    0,
                    8,
                )}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20, 32)}"
            }
    }

    private fun mix64(value: Long): Long {
        var x = value
        x = (x xor (x ushr 33)) * -0xae502812aa7333L
        x = (x xor (x ushr 33)) * -0x3b314601e57a13adL
        return x xor (x ushr 33)
    }

    private fun deterministicColor(
        index: Int,
        seed: Long,
    ): Int {
        val r = Random(seed xor (index.toLong() * 31))
        val rgb = r.nextInt(0x1000000)
        return (0xFF000000.toInt()) or rgb
    }

    private fun epochDayString(epochMs: Long): String {
        // deterministic date formatting without java.time in common style; JVM is fine but keep simple
        val days = Math.floorDiv(epochMs, DAY_MS)
        return java.time.LocalDate
            .ofEpochDay(days)
            .toString()
    }

    private fun wordCount(s: String): Int = s.split(Regex("\\s+")).count { it.isNotBlank() }
}

// internal, not private: the benchmark command measures the dependency graph with the very
// same salt the generator uses, so the two cannot drift apart.
internal const val DEPENDENCY_RANDOM_SALT = 0x3D3D_5EED_1A2B_3C4DL

/**
 * Bumped to 3 when dependency generation switched from a hand-written retry loop to
 * JGraphT GnmRandomGraphGenerator + deterministic orientation.
 *
 * v3 contract (same fully resolved seed/params):
 * - Same generator version + same seed/params => deterministic payload, including stable
 *   ordered relation lists across repeated runs and fresh JVM processes.
 * - v2 and v3 with the same seed/params are NOT required to produce identical payloads.
 * - v3 intentionally changes RNG-dependent selections that were consumed after dependency
 *   generation in v2 (note task/project attachment picks, checklist isCompleted picks,
 *   task reminder type/offset/view picks) because dependency generation now uses an
 *   independent RNG and runs after those main-stream fields are no longer interleaved with
 *   the old dependency retry loop. Task dependency edge set/ordering also changes because
 *   the selection algorithm changed.
 * - Preserved in v3: backup schema/DTO shape, IDs, timestamps, task/project/tag structure,
 *   task-tag/agenda/project-reminder/project-tag-group/saved-search/time-entry generation,
 *   and dependency semantics (acyclic, unique, non-self, within density/edge-count contract).
 */
internal const val GENERATOR_VERSION = 3
