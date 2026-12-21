package com.singularity.todo.importer

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException

/**
 * Schema version of the scenario config files.
 *
 * The config version is independent of the generator version: the sidecar
 * records both, and a config file may only be read by a build that knows its
 * version.
 */
const val SCENARIO_CONFIG_VERSION = 1

/**
 * A scenario file: a versioned JSON document that names a seed and a profile,
 * and overrides individual [GenerateParams] fields.
 *
 * The field names mirror [GenerateParams] exactly, so a scenario never
 * re-states the params model in a second vocabulary.
 */
@Serializable
data class ScenarioConfig(
    val configVersion: Int,
    val seed: Long,
    val profile: String? = null,
    val overrides: ScenarioOverrides? = null,
)

/**
 * The per-field overrides of a [ScenarioConfig].
 *
 * Absent fields keep the value the profile (or the built-in custom defaults)
 * provides; the resolved [GenerateParams] comes from [ScenarioConfigLoader.resolve].
 */
@Serializable
data class ScenarioOverrides(
    val tasks: Int? = null,
    val projects: Int? = null,
    val taskHierarchyDepth: Int? = null,
    val subtaskShare: Double? = null,
    val tags: Int? = null,
    val dependencyDensity: Double? = null,
    val notes: Int? = null,
    val checklistItems: Int? = null,
    val dueDateShare: Double? = null,
    val dueDateWindowStartDays: Int? = null,
    val dueDateWindowEndDays: Int? = null,
    val completedShare: Double? = null,
    val nextUpShare: Double? = null,
    val inProgressShare: Double? = null,
    val priorityWeights: List<Double>? = null,
    val agendaViews: Int? = null,
    val taskReminders: Int? = null,
    val projectReminders: Int? = null,
    val tagGroups: Int? = null,
    val projectTagGroups: Int? = null,
    val savedSearches: Int? = null,
    val timeEntries: Int? = null,
)

/**
 * Loads and resolves scenario config files.
 *
 * Decoding is strict: unknown fields are rejected, so a config cannot drift
 * from the schema silently.
 */
object ScenarioConfigLoader {
    private val scenarioJson = Json { ignoreUnknownKeys = false }

    /**
     * Reads and decodes a scenario file, rejecting unknown versions.
     *
     * @throws IllegalArgumentException when the file is missing, unreadable,
     * not valid JSON, has unknown fields, or declares an unsupported version.
     */
    fun load(path: String): ScenarioConfig {
        val file = File(path)
        if (!file.isFile) {
            throw IllegalArgumentException("Scenario config '$path' does not exist")
        }
        val config = decode(readText(file, path), path)
        return requireSupportedVersion(config, path)
    }

    /**
     * Resolves a decoded [config] into the final [GenerateParams].
     *
     * A profile contributes its defaults; the overrides then replace the
     * fields they name. Without a profile the built-in custom defaults apply,
     * and `tasks` must be set in the overrides.
     *
     * @throws IllegalArgumentException when the profile is unknown or
     * `tasks` is missing without a profile.
     */
    fun resolve(config: ScenarioConfig): GenerateParams {
        val profile = resolveProfile(config)
        return resolve(config.seed, profile, config.overrides)
    }

    /**
     * Resolves flat (or any) overrides into final [GenerateParams] using the same
     * implementation as scenario configs: profile/custom defaults first, then the
     * explicit overrides.
     *
     * This is the single parameter-resolution boundary shared by JSON scenario
     * files and flat CLI flags:
     * `ScenarioConfig / parsed flat flags -> ScenarioOverrides -> ResolvedParams`.
     */
    fun resolve(
        seed: Long,
        profile: GenerateProfile?,
        overrides: ScenarioOverrides?,
    ): GenerateParams {
        val base =
            if (profile != null) {
                SyntheticBackupGenerator.defaultParams(profile, seed)
            } else {
                val o = overrides ?: ScenarioOverrides()
                val tasks =
                    o.tasks
                        ?: throw IllegalArgumentException(
                            "Scenario without a profile must set 'tasks' in overrides",
                        )
                SyntheticBackupGenerator.customDefaults(seed, tasks)
            }
        val params = applyOverrides(base, overrides)
        return params.copy(profile = profile?.cliName ?: base.profile, seed = seed)
    }

    private fun readText(
        file: File,
        path: String,
    ): String =
        try {
            file.readText()
        } catch (e: IOException) {
            throw IllegalArgumentException("Scenario config '$path' is not readable: ${e.message}", e)
        }

    private fun decode(
        text: String,
        path: String,
    ): ScenarioConfig =
        try {
            scenarioJson.decodeFromString(ScenarioConfig.serializer(), text)
        } catch (e: SerializationException) {
            throw IllegalArgumentException("Scenario config '$path' is not valid JSON: ${e.message}", e)
        }

    private fun requireSupportedVersion(
        config: ScenarioConfig,
        path: String,
    ): ScenarioConfig {
        if (config.configVersion != SCENARIO_CONFIG_VERSION) {
            throw IllegalArgumentException(
                "Scenario config '$path' declares configVersion ${config.configVersion}, " +
                    "but this build supports version $SCENARIO_CONFIG_VERSION",
            )
        }
        return config
    }

    private fun resolveProfile(config: ScenarioConfig): GenerateProfile? {
        val name = config.profile ?: return null
        return GenerateProfile.fromCliName(name)
            ?: throw IllegalArgumentException(
                "Unknown profile '$name' in scenario config (supported: ${GenerateProfile.entries.joinToString {
                    it.cliName
                }})",
            )
    }

    @Suppress("CyclomaticComplexMethod")
    private fun applyOverrides(
        base: GenerateParams,
        overrides: ScenarioOverrides?,
    ): GenerateParams {
        val o = overrides ?: emptyOverrides()
        return base.copy(
            tasks = o.tasks ?: base.tasks,
            projects = o.projects ?: base.projects,
            taskHierarchyDepth = o.taskHierarchyDepth ?: base.taskHierarchyDepth,
            subtaskShare = o.subtaskShare ?: base.subtaskShare,
            tags = o.tags ?: base.tags,
            dependencyDensity = o.dependencyDensity ?: base.dependencyDensity,
            notes = o.notes ?: base.notes,
            checklistItems = o.checklistItems ?: base.checklistItems,
            dueDateShare = o.dueDateShare ?: base.dueDateShare,
            dueDateWindowStartDays = o.dueDateWindowStartDays ?: base.dueDateWindowStartDays,
            dueDateWindowEndDays = o.dueDateWindowEndDays ?: base.dueDateWindowEndDays,
            completedShare = o.completedShare ?: base.completedShare,
            nextUpShare = o.nextUpShare ?: base.nextUpShare,
            inProgressShare = o.inProgressShare ?: base.inProgressShare,
            priorityWeights = o.priorityWeights ?: base.priorityWeights,
            agendaViews = o.agendaViews ?: base.agendaViews,
            taskReminders = o.taskReminders ?: base.taskReminders,
            projectReminders = o.projectReminders ?: base.projectReminders,
            tagGroups = o.tagGroups ?: base.tagGroups,
            projectTagGroups = o.projectTagGroups ?: base.projectTagGroups,
            savedSearches = o.savedSearches ?: base.savedSearches,
            timeEntries = o.timeEntries ?: base.timeEntries,
        )
    }

    private fun emptyOverrides(): ScenarioOverrides = ScenarioOverrides()
}
