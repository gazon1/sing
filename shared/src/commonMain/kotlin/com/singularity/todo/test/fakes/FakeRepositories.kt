// Test doubles for the whole repository, in one file so a test can import what it
// needs without knowing which module a fake was written in.
//
// 2026-10-05, first pass: the file-level suppression of the direct-system-clock
// rule that used to open this file was replaced by a `/test/fakes/` entry in the
// rule's `isAllowedPath`. A file-level suppression silenced every *future* call
// in a 1000-line file rather than the ones that exist, and it was invisible to
// review because the exemption lived in the source instead of in the rule.
//
// 2026-10-05, second pass: the ~20 clock reads that the exemption was covering
// now take a `Clock` and default to `FakeClock`, so a fake stamps entity
// timestamps with a fixed instant instead of the wall clock. With zero reads
// left under this directory, the `/test/fakes/` allow-list entry was deleted
// rather than left matching nothing — and `NoDirectClockSystemRuleTest` asserts
// that no file here reaches for `Clock.System`, so the door cannot reopen
// quietly.
//
// The default is `FakeClock`, not `Clock.System`, and that asymmetry is the
// point. A production default that reads the wall clock is a way to forget what
// "now" means; a fake default that does the same is a way to make every
// assertion about ordering, recency or staleness non-deterministic. The unsafe
// default is the one that was removed.

package com.singularity.todo.test.fakes

import com.singularity.todo.core.attachments.AttachmentId
import com.singularity.todo.core.attachments.annotation.AttachmentAnnotation
import com.singularity.todo.core.attachments.annotation.AttachmentAnnotationId
import com.singularity.todo.core.attachments.annotation.AttachmentAnnotationRepository
import com.singularity.todo.core.attachments.annotation.TextRange
import com.singularity.todo.core.auth.AuthRepository
import com.singularity.todo.core.auth.CurrentUser
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.backup.BackupCodec
import com.singularity.todo.core.backup.BackupId
import com.singularity.todo.core.backup.BackupMetadata
import com.singularity.todo.core.backup.BackupRepository
import com.singularity.todo.core.backup.BackupResult
import com.singularity.todo.core.backup.ExportOptions
import com.singularity.todo.core.backup.ImportOptions
import com.singularity.todo.core.backup.RemoteBackup
import com.singularity.todo.core.backup.RestoreResult
import com.singularity.todo.core.backup.ScheduledAuthorization
import com.singularity.todo.core.database.ProjectEntity
import com.singularity.todo.core.database.ProjectWithCountRow
import com.singularity.todo.core.database.SyncColumns
import com.singularity.todo.core.database.TaskDao
import com.singularity.todo.core.database.TaskDependencyCrossRef
import com.singularity.todo.core.database.TaskEntity
import com.singularity.todo.core.database.TaskTagCrossRef
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.files.FileOpener
import com.singularity.todo.core.files.FileRevealer
import com.singularity.todo.core.files.FileSharePort
import com.singularity.todo.core.files.FileSource
import com.singularity.todo.core.files.FileSystem
import com.singularity.todo.core.files.OpenOutcome
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.log.LogBundleExporter
import com.singularity.todo.core.notifications.NotificationsSettingsRepository
import com.singularity.todo.core.platform.TimeZoneProvider
import com.singularity.todo.core.reminders.ReminderOffset
import com.singularity.todo.core.repository.observeForCurrentUser
import com.singularity.todo.core.schedule.GreetingSettingsRepository
import com.singularity.todo.core.schedule.WorkScheduleSettingsRepository
import com.singularity.todo.core.schedule.WorkingDays
import com.singularity.todo.core.search.SearchMode
import com.singularity.todo.core.seed.SeedTaskWriter
import com.singularity.todo.core.settings.SettingsDefaults
import com.singularity.todo.core.settings.SettingsRepository
import com.singularity.todo.core.tasks.TasksSettingsRepository
import com.singularity.todo.core.ui.onboarding.OnboardingSettingsRepository
import com.singularity.todo.core.ui.onboarding.SpotlightContent
import com.singularity.todo.feature.agenda.SavedAgendaViewId
import com.singularity.todo.feature.agenda.domain.model.SavedAgendaView
import com.singularity.todo.feature.agenda.domain.model.SavedAgendaViewKey
import com.singularity.todo.feature.agenda.domain.port.DefaultAgendaViewSettingsRepository
import com.singularity.todo.feature.agenda.domain.port.SavedAgendaViewsRepository
import com.singularity.todo.feature.archive.domain.port.ArchiveRepository
import com.singularity.todo.feature.calendarSync.auth.GoogleAuthorizationException
import com.singularity.todo.feature.calendarSync.auth.GoogleAuthorizationRequest
import com.singularity.todo.feature.calendarSync.auth.GoogleAuthorizer
import com.singularity.todo.feature.calendarSync.auth.GoogleCredentials
import com.singularity.todo.feature.calendarSync.auth.GoogleGrant
import com.singularity.todo.feature.calendarSync.auth.PendingGoogleAuthorization
import com.singularity.todo.feature.calendarSync.domain.model.CalendarAppInfo
import com.singularity.todo.feature.calendarSync.domain.model.CalendarSyncEvent
import com.singularity.todo.feature.calendarSync.domain.port.CalendarAppQueries
import com.singularity.todo.feature.calendarSync.domain.port.CalendarProviderPort
import com.singularity.todo.feature.checklist.ChecklistItem
import com.singularity.todo.feature.checklist.ChecklistItemId
import com.singularity.todo.feature.checklist.domain.port.ChecklistRepository
import com.singularity.todo.feature.profile.Profile
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.feature.profile.domain.port.ProfileRepository
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.projects.domain.model.ProjectDocument
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.projects.domain.port.ProjectsTreeSettingsRepository
import com.singularity.todo.feature.reminders.ProjectReminder
import com.singularity.todo.feature.reminders.ProjectReminderId
import com.singularity.todo.feature.reminders.Reminder
import com.singularity.todo.feature.reminders.ReminderId
import com.singularity.todo.feature.reminders.domain.port.ProjectRemindersRepository
import com.singularity.todo.feature.reminders.domain.port.ReminderRepository
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tags.domain.model.CreateTagGroupInput
import com.singularity.todo.feature.tags.domain.model.TagEditActor
import com.singularity.todo.feature.tags.domain.model.TagGroup
import com.singularity.todo.feature.tags.domain.model.TagGroupId
import com.singularity.todo.feature.tags.domain.model.UpdateTagGroupInput
import com.singularity.todo.feature.tags.domain.port.TagGroupRepository
import com.singularity.todo.feature.tasks.domain.TaskDomain
import com.singularity.todo.feature.tasks.domain.logic.Blocking
import com.singularity.todo.feature.tasks.domain.logic.TaskSeriesShape
import com.singularity.todo.feature.tasks.domain.model.DependencyVerb
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskDocument
import com.singularity.todo.feature.tasks.domain.model.TaskFilter
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.feature.tasks.domain.usecase.TaskMutationsUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock

// ─── SettingsRepository ────────────────────────────────────────────────────────

class FakeSettingsRepository(initialUserId: String = TestUsers.DEFAULT.value) : SettingsRepository {
    // ── Per-section repositories ──────────────────────────────────────────────

    override val notifications: NotificationsSettingsRepository =
        object : NotificationsSettingsRepository {
            private val _enabled = MutableStateFlow(true)
            private val _sound = MutableStateFlow(true)
            private val _vibration = MutableStateFlow(true)
            private val _reminderDefault = MutableStateFlow(ReminderOffset.AT_DUE)
            override val enabled: Flow<Boolean> = _enabled
            override val sound: Flow<Boolean> = _sound
            override val vibration: Flow<Boolean> = _vibration
            override val reminderDefault: Flow<ReminderOffset> = _reminderDefault

            override suspend fun setEnabled(value: Boolean) {
                _enabled.value = value
            }

            override suspend fun setSound(value: Boolean) {
                _sound.value = value
            }

            override suspend fun setVibration(value: Boolean) {
                _vibration.value = value
            }

            override suspend fun setReminderDefault(value: ReminderOffset) {
                _reminderDefault.value = value
            }
        }

    override val workSchedule: WorkScheduleSettingsRepository =
        object : WorkScheduleSettingsRepository {
            private val _dayStart = MutableStateFlow(540)
            private val _dayEnd = MutableStateFlow(1080)
            private val _lunchStart = MutableStateFlow(720)
            private val _lunchEnd = MutableStateFlow(780)
            private val _workingDays = MutableStateFlow(WorkingDays.DEFAULT)
            override val dayStartMinutes: Flow<Int> = _dayStart
            override val dayEndMinutes: Flow<Int> = _dayEnd
            override val lunchStartMinutes: Flow<Int> = _lunchStart
            override val lunchEndMinutes: Flow<Int> = _lunchEnd
            override val workingDays: Flow<Set<DayOfWeek>> = _workingDays

            override suspend fun setDayStartMinutes(value: Int) {
                _dayStart.value = value
            }

            override suspend fun setDayEndMinutes(value: Int) {
                _dayEnd.value = value
            }

            override suspend fun setLunchStartMinutes(value: Int) {
                _lunchStart.value = value
            }

            override suspend fun setLunchEndMinutes(value: Int) {
                _lunchEnd.value = value
            }

            override suspend fun setWorkingDays(value: Set<DayOfWeek>) {
                _workingDays.value = value
            }
        }

    override val greeting: GreetingSettingsRepository =
        object : GreetingSettingsRepository {
            private val _morning = MutableStateFlow(12)
            private val _afternoon = MutableStateFlow(18)
            override val morningEndHour: Flow<Int> = _morning
            override val afternoonEndHour: Flow<Int> = _afternoon

            override suspend fun setMorningEndHour(hour: Int) {
                _morning.value = hour
            }

            override suspend fun setAfternoonEndHour(hour: Int) {
                _afternoon.value = hour
            }
        }

    /** See [FakeOnboardingSettingsRepository]. */
    override val onboarding: OnboardingSettingsRepository = FakeOnboardingSettingsRepository()

    override val defaultAgendaView: DefaultAgendaViewSettingsRepository =
        object : DefaultAgendaViewSettingsRepository {
            private val _id = MutableStateFlow<SavedAgendaViewId?>(null)
            override val defaultViewId: Flow<SavedAgendaViewId?> = _id

            override suspend fun setDefaultViewId(id: SavedAgendaViewId?) {
                _id.value = id
            }
        }

    // ── AI (flat — AiSettingsStore reads via SettingsReader) ────────────────

    private val _aiProvider = MutableStateFlow("openai")
    private val _aiModel = MutableStateFlow("gpt-4o-mini")
    private val _aiBaseUrl = MutableStateFlow("https://api.openai.com/v1")
    private val _aiSystemPrompt = MutableStateFlow(SettingsRepository.DEFAULT_SYSTEM_PROMPT)

    override val aiProvider: Flow<String> = _aiProvider
    override val aiModel: Flow<String> = _aiModel
    override val aiBaseUrl: Flow<String> = _aiBaseUrl
    override val aiSystemPrompt: Flow<String> = _aiSystemPrompt

    // ── Account ─────────────────────────────────────────────────────────────

    private val _userId = MutableStateFlow(initialUserId)
    override val userId: Flow<String> = _userId

    // ── Setters ───────────────────────────────────────────────────────────────

    override suspend fun setAiProvider(value: String) {
        _aiProvider.value = value
    }

    override suspend fun setAiModel(value: String) {
        _aiModel.value = value
    }

    override suspend fun setAiBaseUrl(value: String) {
        _aiBaseUrl.value = value
    }

    override suspend fun setAiSystemPrompt(value: String) {
        _aiSystemPrompt.value = value
    }

    override suspend fun setUserId(value: String) {
        _userId.value = value
    }

    // ── Backup ────────────────────────────────────────────────────────────────

    private val _autoBackupEnabled = MutableStateFlow(false)
    override val autoBackupEnabled: Flow<Boolean> = _autoBackupEnabled

    /** Whether the daily backup runs at all. */
    suspend fun setAutoBackupEnabled(value: Boolean) {
        _autoBackupEnabled.value = value
    }

    // ── Tasks ────────────────────────────────────────────────────────────────

    private val _autoArchiveRetentionDays = MutableStateFlow(0)
    override val autoArchiveRetentionDays: Flow<Int> = _autoArchiveRetentionDays

    private val _stalenessThresholdDays = MutableStateFlow<Int>(SettingsDefaults.Tasks.STALENESS_THRESHOLD_DAYS)
    override val stalenessThresholdDays: Flow<Int> = _stalenessThresholdDays

    private val _linkPreviewsEnabled = MutableStateFlow(SettingsDefaults.Tasks.LINK_PREVIEWS_ENABLED)
    override val linkPreviewsEnabled: Flow<Boolean> = _linkPreviewsEnabled

    override suspend fun setStalenessThresholdDays(value: Int) {
        _stalenessThresholdDays.value = value
    }

    override suspend fun setLinkPreviewsEnabled(value: Boolean) {
        _linkPreviewsEnabled.value = value
    }

    private val _repairVersions = MutableStateFlow<Map<String, Int>>(emptyMap())

    override fun recurringSeriesRepairVersion(profileScope: String): Flow<Int> =
        _repairVersions.map { it[profileScope] ?: 0 }

    override suspend fun setRecurringSeriesRepairVersion(
        profileScope: String,
        version: Int,
    ) {
        _repairVersions.value = _repairVersions.value + (profileScope to version)
    }
}

/**
 * Standalone in-memory [OnboardingSettingsRepository].
 *
 * Kept as a plain flow rather than a fake of the DataStore-backed class, because the
 * behaviour worth testing is the state machine's, not DataStore's — and the real
 * class cannot be built without a store.
 *
 * @param initialSeenVersion the tour version the record starts at. `0` means the
 *   user has not finished any tour; a harness that mounts the whole app and does
 *   not test the tour passes [SpotlightContent.VERSION] so the first-run overlay
 *   does not cover the screen the test is about.
 */
class FakeOnboardingSettingsRepository(initialSeenVersion: Int = 0) : OnboardingSettingsRepository {
    private val seen = MutableStateFlow(initialSeenVersion)
    private val replayRequests =
        MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    override val seenSpotlightVersion: Flow<Int> = seen
    override val spotlightReplayRequests: Flow<Unit> = replayRequests.asSharedFlow()

    override suspend fun markSpotlightSeen(version: Int) {
        if (version > seen.value) seen.value = version
    }

    override suspend fun resetSpotlight() {
        seen.value = 0
        replayRequests.tryEmit(Unit)
    }
}

/**
 * Standalone in-memory [TasksSettingsRepository] for isolated testing of the Tasks
 * settings section without bringing up the full [FakeSettingsRepository].
 */
class FakeTasksSettingsRepository(initialStalenessThresholdDays: Int = 21) : TasksSettingsRepository {
    private val _stalenessThresholdDays = MutableStateFlow(initialStalenessThresholdDays)
    override val stalenessThresholdDays: Flow<Int> = _stalenessThresholdDays.asStateFlow()

    private val repairVersions = MutableStateFlow<Map<String, Int>>(emptyMap())

    private val _linkPreviewsEnabled =
        MutableStateFlow(SettingsDefaults.Tasks.LINK_PREVIEWS_ENABLED)
    override val linkPreviewsEnabled: Flow<Boolean> = _linkPreviewsEnabled.asStateFlow()

    override suspend fun setStalenessThresholdDays(value: Int) {
        _stalenessThresholdDays.value = value
    }

    override suspend fun setLinkPreviewsEnabled(value: Boolean) {
        _linkPreviewsEnabled.value = value
    }

    override fun recurringSeriesRepairVersion(profileScope: String): Flow<Int> =
        repairVersions.map { it[profileScope] ?: 0 }

    override suspend fun setRecurringSeriesRepairVersion(
        profileScope: String,
        version: Int,
    ) {
        repairVersions.value = repairVersions.value + (profileScope to version)
    }
}

// ─── NotificationsSettingsRepository ──────────────────────────────────────────

/**
 * Standalone in-memory [NotificationsSettingsRepository], for the consumers that read
 * exactly one notification setting rather than the whole [FakeSettingsRepository].
 *
 * [ProjectDetailViewModel] reads only `reminderDefault`; bringing up the full settings
 * fake for that would couple its tests to unrelated sections.
 */
class FakeNotificationsSettingsRepository(initialReminderDefault: ReminderOffset = ReminderOffset.AT_DUE) :
    NotificationsSettingsRepository {
    private val _enabled = MutableStateFlow(true)
    private val _sound = MutableStateFlow(true)
    private val _vibration = MutableStateFlow(true)
    private val _reminderDefault = MutableStateFlow(initialReminderDefault)

    override val enabled: Flow<Boolean> = _enabled.asStateFlow()
    override val sound: Flow<Boolean> = _sound.asStateFlow()
    override val vibration: Flow<Boolean> = _vibration.asStateFlow()
    override val reminderDefault: Flow<ReminderOffset> = _reminderDefault.asStateFlow()

    override suspend fun setEnabled(value: Boolean) {
        _enabled.value = value
    }

    override suspend fun setSound(value: Boolean) {
        _sound.value = value
    }

    override suspend fun setVibration(value: Boolean) {
        _vibration.value = value
    }

    override suspend fun setReminderDefault(value: ReminderOffset) {
        _reminderDefault.value = value
    }
}

// ─── BackupRepository ─────────────────────────────────────────────────────────

class FakeBackupRepository : BackupRepository {
    private val backupsStore = MutableStateFlow<List<BackupMetadata>>(emptyList())

    override fun observeAll(): Flow<List<BackupMetadata>> = backupsStore

    // ─── Recording fields (for assertions) ───────────────────────────────────
    var lastExportOptions: ExportOptions? = null
        private set
    var lastImportOptions: ImportOptions? = null
        private set
    var lastImportSourcePath: String? = null
        private set
    var lastDeletedId: BackupId? = null
        private set
    var lastPushedId: BackupId? = null
        private set

    /** The archive the last cloud restore was asked for, or null when it never ran. */
    var lastRestoredRemoteRef: String? = null
        private set

    /**
     * The password the last push was given, as text.
     *
     * The fake is a test double, so it may look at the secret; the production code
     * never does. It is a record of what the ViewModel passed, which is what the
     * tests ask about.
     */
    var lastPushedPassword: String? = null
        private set

    /** The password the last cloud restore was given, as text. */
    var lastRestoredPassword: String? = null
        private set

    /** The password the last device authorization was given, as text. */
    var lastAuthorizedPassword: String? = null
        private set

    /** How many times the scheduled push was asked for. */
    var scheduledPushCount: Int = 0
        private set

    /** How many times an export was asked for. */
    var exportCount: Int = 0
        private set

    // ─── Configurable results (set in tests) ─────────────────────────────────
    var exportResult: Result<BackupResult> = Result.failure(NotImplementedError("export not configured"))
    var importResult: Result<RestoreResult> = Result.failure(NotImplementedError("import not configured"))
    var deleteResult: Result<Unit> = Result.success(Unit)
    var pushResult: Result<String> = Result.success("https://remote/backup.zip")

    /** The archives the cloud holds, as the fake reports them. */
    var remoteBackups: List<RemoteBackup> = emptyList()
    var listRemoteResult: Result<List<RemoteBackup>> = Result.success(emptyList())
    var restoreFromCloudResult: Result<RestoreResult> =
        Result.failure(NotImplementedError("restoreFromCloud not configured"))
    var authorizeScheduledBackupResult: Result<ScheduledAuthorization> =
        Result.success(ScheduledAuthorization.Authorized())
    var pushScheduledResult: Result<String> = Result.success("https://remote/scheduled.zip")

    /** Whether the fake pretends this device may seal archives on its own. */
    var scheduledBackupAuthorized: Boolean = false

    fun addBackup(backup: BackupMetadata) {
        backupsStore.value += backup
    }

    fun clearRecordings() {
        lastExportOptions = null
        lastImportOptions = null
        lastImportSourcePath = null
        lastDeletedId = null
        lastPushedId = null
        lastPushedPassword = null
        lastRestoredPassword = null
        lastAuthorizedPassword = null
        scheduledPushCount = 0
        exportCount = 0
    }

    override suspend fun export(options: ExportOptions): Result<BackupResult> {
        exportCount++
        lastExportOptions = options
        return exportResult
    }

    override suspend fun import(
        sourcePath: String,
        keepExistingRows: Boolean,
    ): Result<RestoreResult> {
        lastImportSourcePath = sourcePath
        lastImportOptions = ImportOptions(sourcePath, UserId("test"), keepExistingRows = keepExistingRows)
        return importResult
    }

    override suspend fun delete(backupId: BackupId): Result<Unit> {
        lastDeletedId = backupId
        backupsStore.value = backupsStore.value.filter { it.id != backupId }
        return deleteResult
    }

    override suspend fun push(
        backupId: BackupId,
        password: CharArray,
    ): Result<String> {
        lastPushedId = backupId
        lastPushedPassword = password.concatToString()
        return pushResult
    }

    override suspend fun listRemote(): Result<List<RemoteBackup>> = listRemoteResult

    override suspend fun restoreFromCloud(
        remoteRef: String,
        password: CharArray,
    ): Result<RestoreResult> {
        lastRestoredRemoteRef = remoteRef
        lastRestoredPassword = password.concatToString()
        return restoreFromCloudResult
    }

    override suspend fun createBackup(): Result<BackupResult> {
        exportCount++
        return exportResult
    }

    override suspend fun authorizeScheduledBackup(password: CharArray): Result<ScheduledAuthorization> {
        lastAuthorizedPassword = password.concatToString()
        return authorizeScheduledBackupResult
    }

    override suspend fun isScheduledBackupAuthorized(): Boolean = scheduledBackupAuthorized

    override suspend fun pushScheduled(): Result<String> {
        scheduledPushCount++
        return pushScheduledResult
    }
}

// ─── FileSystem (in-memory) — already exists as MapFileSystem ─────────────────
// Use: MapFileSystem() from com.singularity.todo.test.fakes.MapFileSystem

// ─── TaskRepository ───────────────────────────────────────────────────────────

/**
 * In-memory [TaskDao] implementation for tests.
 * Stores only dependency and tag cross-references; all other methods error.
 */
internal class InMemoryTaskDao(private val clock: Clock = FakeClock()) : TaskDao {
    /** Dependencies partitioned by userId — mirrors production where SQL queries filter by user_id. */
    private val depsByUser =
        MutableStateFlow<Map<String, List<TaskDependencyCrossRef>>>(
            emptyMap<String, List<TaskDependencyCrossRef>>(),
        )
    private val _tags = MutableStateFlow<List<TaskTagCrossRef>>(emptyList())

    // ── Dependency methods (the only ones used by FakeTaskRepository) ─────────

    override fun getOrderingEdgeIdsForUser(
        taskId: String,
        userId: String,
    ): Flow<List<String>> =
        depsByUser.map { byUser ->
            byUser[userId]?.filter { it.taskId == taskId }?.map { it.dependsOnTaskId }
                ?: emptyList()
        }

    override fun getBlockingEdgeIdsForUser(
        taskId: String,
        userId: String,
        verb: String,
    ): Flow<List<String>> =
        depsByUser.map { byUser ->
            byUser[userId]?.filter { it.taskId == taskId && it.verb == verb }?.map { it.dependsOnTaskId }
                ?: emptyList()
        }

    override suspend fun upsertDependency(ref: TaskDependencyCrossRef) {
        // Ambiguous without userId — do not use in tests that need isolation
        depsByUser.update { byUser ->
            val all =
                byUser.values.flatten().filter {
                    !(it.taskId == ref.taskId && it.dependsOnTaskId == ref.dependsOnTaskId)
                } + ref
            mapOf("" to all) // partition by single "" key — no isolation
        }
    }

    override suspend fun removeDependencyForUser(
        taskId: String,
        depId: String,
        userId: String,
    ): Int {
        val before = depsByUser.value[userId]?.count { it.taskId == taskId && it.dependsOnTaskId == depId } ?: 0
        depsByUser.update { byUser ->
            val remaining =
                byUser[userId]?.filter {
                    !(it.taskId == taskId && it.dependsOnTaskId == depId)
                } ?: emptyList()
            byUser + (userId to remaining)
        }
        return before
    }

    override suspend fun clearDependenciesForUser(
        taskId: String,
        userId: String,
    ): Int {
        val before = depsByUser.value[userId]?.count { it.taskId == taskId } ?: 0
        depsByUser.update { byUser ->
            byUser + (userId to (byUser[userId]?.filter { it.taskId != taskId } ?: emptyList()))
        }
        return before
    }

    override suspend fun upsertDependencyForUser(
        taskId: String,
        depId: String,
        verb: String,
        userId: String,
    ) {
        val ref = TaskDependencyCrossRef(taskId = taskId, dependsOnTaskId = depId, verb = verb)
        depsByUser.update { byUser ->
            val userDeps =
                byUser[userId]?.filter {
                    !(it.taskId == taskId && it.dependsOnTaskId == depId)
                } ?: emptyList()
            byUser + (userId to (userDeps + ref))
        }
    }

    override suspend fun removeDependencyForVerb(
        taskId: String,
        depId: String,
        verb: String,
        userId: String,
    ): Int {
        val before =
            depsByUser.value[userId]?.count { it.taskId == taskId && it.dependsOnTaskId == depId && it.verb == verb }
                ?: 0
        depsByUser.update { byUser ->
            byUser + (
                userId to (
                    byUser[userId]?.filter {
                        !(it.taskId == taskId && it.dependsOnTaskId == depId && it.verb == verb)
                    } ?: emptyList()
                )
            )
        }
        return before
    }

    override fun observeTypedDependenciesForUser(
        taskId: String,
        userId: String,
    ): Flow<List<TaskDependencyCrossRef>> =
        depsByUser.map { byUser -> byUser[userId]?.filter { it.taskId == taskId } ?: emptyList() }

    override suspend fun getBlockingEdgeIdsForUserOnce(
        taskId: String,
        userId: String,
        verb: String,
    ): List<String> =
        depsByUser.value[userId]
            ?.filter { it.taskId == taskId && it.verb == verb }
            ?.map { it.dependsOnTaskId }
            ?: emptyList()

    override suspend fun getTypedDependenciesForUserOnce(
        taskId: String,
        userId: String,
    ): List<TaskDependencyCrossRef> =
        depsByUser.value[userId]
            ?.filter { it.taskId == taskId }
            ?: emptyList()

    // ── Tag methods (stubs so the interface is satisfied) ─────────────────────

    override fun getTagIdsForTask(taskId: String): Flow<List<String>> =
        _tags.map { refs ->
            refs
                .filter { it.taskId == taskId }
                .map { it.tagId }
        }

    override fun getTagIdsForUser(
        taskId: String,
        userId: String,
    ): Flow<List<String>> = error("not implemented")

    override suspend fun getTagIdsForUserOnce(
        taskId: String,
        userId: String,
    ): List<String> = _tags.value.filter { it.taskId == taskId }.map { it.tagId }

    override suspend fun upsertTagCrossRef(ref: TaskTagCrossRef) {
        _tags.update { current -> current.filter { !(it.taskId == ref.taskId && it.tagId == ref.tagId) } + ref }
    }

    override suspend fun upsertTagCrossRefForUser(
        taskId: String,
        tagId: String,
        userId: String,
    ) {
        upsertTagCrossRef(TaskTagCrossRef(taskId = taskId, tagId = tagId))
    }

    override suspend fun removeTagRefForUser(
        taskId: String,
        tagId: String,
        userId: String,
    ): Int {
        val before = _tags.value.count { it.taskId == taskId && it.tagId == tagId }
        _tags.update { current -> current.filter { !(it.taskId == taskId && it.tagId == tagId) } }
        return before
    }

    // ── Batch extras (for TaskRepositoryImpl userTasksWithExtras) ─────────────

    override fun observeTagCrossRefs(userId: String): Flow<List<TaskTagCrossRef>> = _tags

    override fun observeDependencyCrossRefs(userId: String): Flow<List<TaskDependencyCrossRef>> =
        depsByUser.map { it[userId] ?: emptyList() }

    // Stubbed like the selector read they pair with: this dao's `watchSubtasksForUser`
    // and `observeSeriesForUser` are `not implemented`, so nothing here reaches them.
    override fun observeTagCrossRefsOfSubtasks(
        parentId: String,
        userId: String,
    ): Flow<List<TaskTagCrossRef>> = error("not implemented")

    override fun observeDependencyCrossRefsOfSubtasks(
        parentId: String,
        userId: String,
    ): Flow<List<TaskDependencyCrossRef>> = error("not implemented")

    override fun observeTagCrossRefsOfSeries(
        seriesId: String,
        userId: String,
    ): Flow<List<TaskTagCrossRef>> = error("not implemented")

    override fun observeDependencyCrossRefsOfSeries(
        seriesId: String,
        userId: String,
    ): Flow<List<TaskDependencyCrossRef>> = error("not implemented")

    override suspend fun blockingTasksForUser(
        taskId: String,
        userId: String,
        verb: String,
    ): List<com.singularity.todo.core.database.TaskEntity> = error("not implemented")

    // ── Outgoing links (stub — not used by FakeTaskRepository) ───────────────

    override suspend fun setOutgoingLinksForUser(
        id: String,
        linksJson: String,
        updatedAt: Long,
        userId: String,
    ): Int {
        // no-op: FakeTaskRepository does not use this path
        return 0
    }

    override suspend fun getBacklinkTasks(
        url: String,
        userId: String,
    ): List<com.singularity.todo.core.database.TaskEntity> = error("not implemented")

    // ── Remaining DAO methods (unused by FakeTaskRepository) ──────────────────

    override fun watchActive(userId: String): Flow<List<com.singularity.todo.core.database.TaskEntity>> =
        error("not implemented")

    override fun watchById(id: String): Flow<com.singularity.todo.core.database.TaskEntity?> = error("not implemented")

    override fun watchByIdForUser(
        id: String,
        userId: String,
    ): Flow<com.singularity.todo.core.database.TaskEntity?> = error("not implemented")

    override fun watchTrash(userId: String): Flow<List<com.singularity.todo.core.database.TaskEntity>> =
        error("not implemented")

    override fun watchArchivableCountForUser(userId: String): Flow<Int> = error("not implemented")

    override fun watchSubtasksForUser(
        parentId: String,
        userId: String,
    ): Flow<List<com.singularity.todo.core.database.TaskEntity>> = error("not implemented")

    override suspend fun maxSubtaskSortOrderForUser(
        parentId: String,
        userId: String,
    ): Int? = error("not implemented")

    override suspend fun listSubtaskIdsForUser(
        parentId: String,
        userId: String,
    ): List<String> = error("not implemented")

    override suspend fun updateSubtaskSortOrderForUser(
        taskId: String,
        parentId: String,
        sortOrder: Int,
        updatedAt: Long,
        userId: String,
    ): Int = error("not implemented")

    override suspend fun getTrashForUser(userId: String): List<com.singularity.todo.core.database.TaskEntity> =
        error("not implemented")

    override fun watchSomeday(userId: String): Flow<List<com.singularity.todo.core.database.TaskEntity>> =
        error("not implemented")

    override fun watchNotDeferred(userId: String): Flow<List<com.singularity.todo.core.database.TaskEntity>> =
        error("not implemented")

    override fun watchByDate(
        userId: String,
        date: String,
    ): Flow<List<com.singularity.todo.core.database.TaskEntity>> = error("not implemented")

    override fun watchUpcoming(
        userId: String,
        today: String,
        endDate: String,
    ): Flow<List<com.singularity.todo.core.database.TaskEntity>> = error("not implemented")

    override fun watchByProject(
        userId: String,
        projectId: String,
    ): Flow<List<com.singularity.todo.core.database.TaskEntity>> = error("not implemented")

    override fun watchByDateRange(
        userId: String,
        from: String,
        to: String,
    ): Flow<List<com.singularity.todo.core.database.TaskEntity>> = error("not implemented")

    override fun observeSeriesForUser(
        seriesId: String,
        userId: String,
    ): Flow<List<com.singularity.todo.core.database.TaskEntity>> = error("not implemented")

    override suspend fun getSeriesForUser(
        seriesId: String,
        userId: String,
    ): List<com.singularity.todo.core.database.TaskEntity> = error("not implemented")

    override suspend fun legacyRecurringForUser(userId: String): List<com.singularity.todo.core.database.TaskEntity> =
        error("not implemented")

    override fun watchByTag(
        userId: String,
        tagId: String,
    ): Flow<List<com.singularity.todo.core.database.TaskEntity>> = error("not implemented")

    override fun watchByAnyTag(
        userId: String,
        tagIds: List<String>,
    ): Flow<List<com.singularity.todo.core.database.TaskEntity>> = error("not implemented")

    override fun watchByAllTags(
        userId: String,
        tagIds: List<String>,
        size: Int,
    ): Flow<List<com.singularity.todo.core.database.TaskEntity>> = error("not implemented")

    override fun watchByPriorities(
        userId: String,
        priorities: List<String>,
    ): Flow<List<com.singularity.todo.core.database.TaskEntity>> = error("not implemented")

    override fun watchByRegexp(
        userId: String,
        pattern: String,
    ): Flow<List<com.singularity.todo.core.database.TaskEntity>> = error("not implemented")

    override fun watchPinned(userId: String): Flow<List<com.singularity.todo.core.database.TaskEntity>> =
        error("not implemented")

    override suspend fun setPinnedForUser(
        id: String,
        pinned: Boolean,
        ts: Long,
        userId: String,
    ): Int = error("not implemented")

    override suspend fun getById(id: String): com.singularity.todo.core.database.TaskEntity = error("not implemented")

    override suspend fun getByIdForUser(
        id: String,
        userId: String,
    ): com.singularity.todo.core.database.TaskEntity = error("not implemented")

    override suspend fun upsert(task: com.singularity.todo.core.database.TaskEntity) = error("not implemented")

    override suspend fun softDeleteForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int = error("not implemented")

    override suspend fun restoreForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int = error("not implemented")

    override suspend fun markCompleteForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int = error("not implemented")

    override suspend fun markIncompleteForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int = error("not implemented")

    override suspend fun markCompleteIfNotBlockedForUser(
        id: String,
        ts: Long,
        userId: String,
        verb: String,
    ): Int = error("not implemented")

    override suspend fun setDueDateForUser(
        id: String,
        dueDate: String?,
        updatedAt: Long,
        userId: String,
    ): Int = error("not implemented")

    override suspend fun blockedTaskIdsForUser(
        taskIds: List<String>,
        userId: String,
        verb: String,
    ): List<String> = error("not implemented")

    override suspend fun listAllForUser(userId: String): List<com.singularity.todo.core.database.TaskEntity> =
        error(
            "not implemented",
        )

    override suspend fun listAllDependenciesForUser(userId: String): List<TaskDependencyCrossRef> =
        depsByUser.value[userId] ?: emptyList()

    override suspend fun listAllTagsForUser(userId: String): List<TaskTagCrossRef> = error("not implemented")

    override suspend fun archiveCompletedForUser(
        ts: Long,
        userId: String,
    ): Int = error("not implemented")

    // The profile wipe is driven by the fake repository's own store, so the DAO
    // side of it is not exercised here — the same reason the other unused
    // statements above answer "not implemented".
    override suspend fun deleteAllForUser(userId: String): Int = error("not implemented")

    override suspend fun deleteForUser(
        id: String,
        userId: String,
    ): Int = error("not implemented")

    override suspend fun deleteTagRefsForUser(userId: String): Int = error("not implemented")

    override suspend fun deleteDependenciesForUser(userId: String): Int = error("not implemented")

    override suspend fun deleteChecklistItemsForUser(userId: String): Int = error("not implemented")
}

/**
 * The rule every write of a row the caller hands over holds to.
 *
 * Production says it with `assertCanWrite`, and it looks at the row being
 * written — not at the row that is stored. A fake that only checked the stored
 * row would accept a cross-user write that production refuses, and a test
 * asserting the refusal could never fail here.
 *
 * An anonymous row is allowed, because production allows it: the row is
 * stamped with the current user on the way in.
 */
internal fun requireOwnedByCurrentUser(
    item: Task,
    uid: UserId,
) {
    require(item.userId == uid || item.userId == UserId.anonymous) {
        "Cross-user write attempted for ${item.id.value}: " +
            "row.userId=${item.userId}, current=$uid"
    }
}

open class FakeTaskRepository(
    private val dao: TaskDao = InMemoryTaskDao(),
    private val explicitCurrentUser: ProfileAwareCurrentUser? = null,
    private val clock: Clock = FakeClock(),
    private val timeZone: TimeZoneProvider = TEST_TZ,
) : TaskRepository,
    SeedTaskWriter {
    private val store = InMemoryStore<Task>(keyOf = { it.id.value })

    /** The series decisions this repository makes inside its write. */
    private val seriesWrites = FakeTaskSeriesWrites(store) { currentUserId() }

    /** The multi-row mutations this repository makes inside its write. */
    private val seriesMutations = FakeTaskSeriesMutations(store, seriesWrites) { currentUserId() }

    private val tagWrites = FakeTaskTagWrites(store, seriesWrites) { currentUserId() }

    /** The write boundary: one writer at a time, and a rollback that leaves nothing behind. */
    private val writeBoundary = FakeWriteBoundary(store) { writeHook() }

    /**
     * A hook that runs inside every write, while the write lock is held.
     *
     * It is how a test holds a write open at the point where the row is read and
     * the row is written: the hook runs inside the same critical section the
     * production transaction is, so a second writer waits for it — the way a second
     * writer waits for a database's one write connection.
     */
    var writeHook: suspend () -> Unit = {}

    /**
     * The effective current user — injected for tests, or a lazily-created default fake.
     *
     * Lazy, not a `get()`: each [FakeProfileAwareCurrentUser] owns a
     * `CoroutineScope(SupervisorJob())` that nothing ever cancels, so a getter that
     * constructs one per access leaks a supervisor job on every read. This repository
     * reads `currentUser` from 17 call sites.
     */
    private val currentUser: ProfileAwareCurrentUser by lazy {
        explicitCurrentUser
            ?: FakeProfileAwareCurrentUser()
    }

    /** Expose store state as [StateFlow] for [watchTasks] and other flows. */
    internal val tasks: StateFlow<Map<String, Task>> = store.state

    // ─── Configurable results (for failure-path tests) ────────────────────
    var createOverride: Result<Task>? = null

    /**
     * Breaks one create and not the others — a test can fail the second subtask and
     * not the first, which is what a write that breaks halfway needs. Null by
     * default, so an existing test changes nothing.
     */
    var createCallOverride: ((String) -> Result<Task>?)? = null
    var updateOverride: Result<Task>? = null
    var deleteOverride: Result<Unit>? = null

    /** Lets a test force a reorder failure without changing the stored order. */
    var reorderSubtasksOverride: Result<Unit>? = null
    var softDeleteOverride: Result<Unit>? = null
    var restoreOverride: Result<Unit>? = null
    var completeOverride: Result<Boolean>? = null
    var reopenOverride: Result<Unit>? = null
    var blockedTaskIdsOverride: Set<TaskId>? = null

    /** Answers [openBlockersOf] instead of computing it, when a test needs to. */
    var openBlockersOverride: ((TaskId) -> List<Task>)? = null
    var togglePinnedOverride: Result<Unit>? = null
    var setTagsOverride: Result<Unit>? = null

    /**
     * Refuses the tag additions, the way [setTagsOverride] refuses a replacement.
     *
     * The AI proposals and the task detail write their tag changes through
     * different operations, and a test that refuses one of them has to be able to
     * say which.
     */
    var addTagsOverride: Result<Unit>? = null
    var setDependenciesOverride: Result<Unit>? = null

    /**
     * The failure the next subscription to [observeByFilter] fails with.
     *
     * Consumed by the subscription it breaks, so the retry after it can succeed:
     * a failure that broke every subscription would prove nothing about the retry,
     * only about the failure.
     *
     * Null by default, so an existing test changes nothing.
     */
    var nextObserveFilterFailure: Throwable? = null

    /**
     * How many times [observeByFilter] was asked for a list.
     *
     * A retry that re-observes shows up here as a second call; a retry that only
     * re-reads what the repository already holds does not.
     */
    var observeByFilterCalls: Int = 0
        private set

    /**
     * Observers for `softDelete` / `restore`, for tests that must distinguish
     * "the write was never attempted" from "the write ran and was a no-op".
     *
     * `restore` on a task that is not archived leaves `archivedAt` null either way,
     * so the stored row cannot tell those two apart — only a call site can. Additive
     * and null by default, so no existing test changes behaviour.
     */
    var softDeleteObserver: ((TaskId) -> Unit)? = null
    var restoreObserver: ((TaskId) -> Unit)? = null

    fun onSoftDelete(observer: (TaskId) -> Unit) {
        softDeleteObserver = observer
    }

    fun onRestore(observer: (TaskId) -> Unit) {
        restoreObserver = observer
    }

    /**
     * Seeds tasks by merging into existing state (adds or overwrites by id).
     *
     * ## The trap this does not warn you about
     *
     * Reads are scoped to the current user, so a task seeded with a `userId`
     * other than this fake's current user is **invisible** — `get` returns null,
     * `observeByFilter` returns an empty list, and the test fails on an assertion
     * about behaviour rather than about the seed.
     *
     * The default is [TestUsers.DEFAULT]. When you need a different one, pass
     * `FakeTaskRepository(explicitCurrentUser = ...)` so the seed and the reader
     * agree. Seeding another user's data on purpose (a read-isolation test) is
     * legitimate — it just has to be deliberate.
     */
    fun seed(vararg tasks: Task) = store.seed(tasks.toList())

    fun add(task: Task) = store.upsert(task)

    fun clear() = store.clear()

    // ── GenericUserScopedRepository implementation ────────────────────────────────

    override suspend fun currentUserId(): UserId = currentUser.scopedUserId.value

    // The production read is `watchActive`, which excludes archived rows. The fake
    // used to return them, so a test that counted or listed from `observeAll()`
    // passed against a wider set than production returns. The trash is observed
    // through `observeByFilter(Trash)`, not through this read.
    override fun observeAll(): Flow<List<Task>> =
        currentUser.observeForCurrentUser { uid ->
            store.state
                .onStart { emit(store.state.value) }
                .map { map ->
                    map.values
                        .filter { it.userId == uid && !it.isTrashed }
                        .toList()
                }
        }

    override fun observeArchivableCount(): Flow<Int> =
        currentUser.observeForCurrentUser { uid ->
            store.state
                .onStart { emit(store.state.value) }
                .map { map ->
                    map.values.count { it.userId == uid && it.isCompleted && !it.isTrashed }
                }
        }

    override fun observe(id: TaskId): Flow<Task?> =
        currentUser.observeForCurrentUser { uid ->
            store.state
                .onStart { emit(store.state.value) }
                .map { it[id.value]?.takeIf { t -> t.userId == uid } }
        }

    /**
     * Creates the row, stamped with the current user, the way production does.
     *
     * `TaskRepositoryImpl.create` refuses a row owned by another user
     * (`assertCanWrite`) and re-stamps an accepted one with the current user id.
     * The fake used to keep the caller's id, so a row written as
     * `UserId.anonymous` — which production accepts and stamps — became a row no
     * scoped read could find: the write reported success and the task was gone.
     *
     * This was the last write path of the fake that stored a caller-supplied row
     * without stamping it, so the ownership rule is now the same everywhere in
     * the fake: validated in, stamped, answered with the stamped row.
     */
    override suspend fun create(item: Task): Result<Task> {
        createOverride?.let { return it }
        createCallOverride?.invoke(item.title)?.let { return it }
        return runCatchingCancellable {
            // Inside the write boundary, as `TaskRepositoryImpl.create` is inside its
            // unit of work: the boundary serialises writers and restores the store
            // when a write fails. A create that wrote around it would be a write the
            // other boundaries cannot see — and a rollback would then take it away
            // with the rows it was never part of.
            val written =
                writeBoundary.write {
                    TaskSeriesShape.requireRuleLivesInSeries(item)
                    val uid = currentUserId()
                    requireOwnedByCurrentUser(item, uid)
                    val stamped = item.copy(userId = uid)
                    store.upsert(stamped)
                    stamped
                }
            // Outside the write, because the hook stands for what happens after the
            // write committed: the row is there, and the call never came back. A
            // hook inside the write would be a write that failed, and the row would
            // be rolled back with it.
            afterCreate?.invoke(written)
            written
        }
    }

    /**
     * The seed's batch write. The fake has no transaction and no outbox, so the only
     * thing left to be honest about is the rows: every one of them lands — and it
     * lands owned by the current user, the way `SeedTaskDaoWriter` writes it.
     *
     * This path once stored the rows exactly as handed over, and the ADR called it a
     * fixture path with no production counterpart. That was wrong twice over:
     * `SeedTaskDaoWriter.writeFixtures` is the counterpart, and it refuses a row
     * owned by somebody else and stamps an accepted one. A fake that kept the
     * caller's id made a fixture of another profile look seeded while nothing in
     * the current profile could read it.
     *
     * [fixtureBatches] counts the calls, because a caller that is supposed to route
     * through this path has no other observable difference from one that routes through
     * `create`: both store the row, and only production knows that one of them also
     * sends a patch. The count is what lets a test tell the two apart.
     */
    override suspend fun writeFixtures(tasks: List<Task>): List<Task> =
        runCatchingCancellable {
            // The batch is one write, because `SeedTaskDaoWriter` runs it inside one
            // `UnitOfWork.write`: a row owned by somebody else refuses the *batch*,
            // and the rows before it in the list are not left behind. A fake that
            // wrote them one by one would seed half a fixture and fail, which is a
            // state production cannot produce.
            writeBoundary.write {
                fixtureBatches++
                val uid = currentUserId()
                tasks.map { task ->
                    requireOwnedByCurrentUser(task, uid)
                    val written = task.copy(userId = uid)
                    store.upsert(written)
                    written
                }
            }
        }.getOrThrow()

    /** How many times [writeFixtures] was called — the marker of the fixture path. */
    var fixtureBatches: Int = 0
        private set

    /**
     * Runs after the task was created and before the call returns.
     *
     * The hook is where a test stands for the screen that went away in the middle
     * of a write: the row is there, and the write never came back. Null by
     * default, so an existing test changes nothing.
     *
     * It runs **after** the write committed, not inside it: it stands for the
     * screen that went away after the row was written — the row is there, and
     * the answer never came back. A hook that ran inside the write would be
     * rolled back with it, and the take-back that follows a lost write would
     * have nothing to take back.
     */
    var afterCreate: (suspend (Task) -> Unit)? = null

    /**
     * Runs before a whole-row [update] takes effect.
     *
     * A test that wants to land another write between this writer's read and its
     * write arms the hook: the hook runs inside the write boundary, so the write
     * it makes is a savepoint of the same transaction in production-shaped terms
     * and a nested write in the fake. The hook is cleared by the caller; it is
     * not a permanent listener.
     */
    var beforeUpdate: (suspend (Task) -> Unit)? = null

    override suspend fun update(item: Task): Result<Task> {
        updateOverride?.let { return it }
        return runCatchingCancellable {
            writeBoundary.write {
                // Production reads before writing and rejects updates to entities
                // that do not exist. The fake accepted them, so a test asserting
                // that behaviour could never fail here.
                val uid = currentUserId()
                store[item.id.value]?.takeIf { it.userId == uid }
                    ?: throw IllegalArgumentException("Task not found or not owned: ${item.id.value}")
                requireOwnedByCurrentUser(item, uid)
                TaskSeriesShape.requireRuleLivesInSeries(item)
                beforeUpdate?.invoke(item)
                // Production re-stamps the row it writes with the current user
                // (`TaskWriterRepositoryImpl.writeTask`), and an anonymous row that
                // is written becomes the current user's row there. An upsert of the
                // caller's anonymous id verbatim would orphan the row instead: the
                // write reports success and the scoped reads cannot find it.
                val written = item.copy(userId = uid)
                store.upsert(written)
                seriesWrites.realign(written)
                written
            }
        }
    }

    /**
     * The read-modify-write, the way the production repository does it: the task
     * is read and written in one critical section, so a second writer reads what
     * the first one wrote.
     */
    override suspend fun updateWith(
        id: TaskId,
        transform: (Task) -> Task,
    ): Result<Task> =
        runCatchingCancellable {
            // A refused write is refused whichever way it is asked for: the
            // read-modify-write is the same write as the whole-row one.
            updateOverride?.exceptionOrNull()?.let { throw it }
            writeBoundary.write {
                val uid = currentUserId()
                var current =
                    store[id.value]?.takeIf { it.userId == uid }
                        ?: throw AppError.NotFound("Task $id not found", code = "task.not_found")
                // The hook stands for a concurrent writer that lands between the
                // read and the transform. It runs inside the write boundary so a
                // nested fake write is allowed; re-reading after it gives the
                // transform the row as a later writer left it.
                val hook = beforeUpdate
                if (hook != null) {
                    beforeUpdate = null
                    hook(current)
                    current =
                        store[id.value]?.takeIf { it.userId == uid }
                            ?: throw AppError.NotFound("Task $id not found", code = "task.not_found")
                }
                val updated = transform(current)
                require(updated.id == id) {
                    "A task update cannot change the addressed task ID: $id -> ${updated.id}"
                }
                requireOwnedByCurrentUser(updated, uid)
                TaskSeriesShape.requireRuleLivesInSeries(updated)
                if (updated == current) return@write current
                // The same stamp `update` does, and for the same reason: production
                // normalises an anonymous row to the current user before it stores
                // it, so a row the caller handed over as anonymous stays visible to
                // the current user's scoped reads.
                val written = updated.copy(userId = uid)
                store.upsert(written)
                seriesWrites.realign(written)
                written
            }
        }

    override suspend fun createSeries(tasks: List<Task>): Result<List<Task>> =
        runCatchingCancellable {
            writeBoundary.write {
                // The same refusals the production repository makes: a batch that
                // claims to be one series and carries two ids is two stories in one
                // write, and the members are aligned to the first id before they
                // are written.
                require(TaskSeriesShape.isOneSeriesOrStandalone(tasks)) {
                    "A series is written with one series id, not several: ${tasks.map { it.seriesId }}"
                }
                val uid = currentUserId()
                val aligned = TaskSeriesShape.alignedIfOneSeries(tasks)
                aligned.map { item ->
                    TaskSeriesShape.requireRuleLivesInSeries(item)
                    requireOwnedByCurrentUser(item, uid)
                    // `TaskRepositoryImpl.createSeries` stamps every member with the
                    // current user and answers with the stamped rows; the fake kept
                    // the caller's id, which turns an anonymous member into a row no
                    // scoped read can find.
                    val written = item.copy(userId = uid)
                    store.upsert(written)
                    written
                }
            }
        }

    override suspend fun updateAll(tasks: List<Task>): Result<List<Task>> =
        runCatchingCancellable {
            writeBoundary.write { seriesWrites.writeBatch(tasks) }
        }

    /**
     * The task-and-series read-modify-write: the row and the members of its series
     * are read and written in one critical section, so the membership is decided
     * on the row as the store holds it *now*.
     *
     * The caller's own work — the recurrence re-plan — happens in that section
     * too, the way the production repository runs it in the same transaction.
     */
    override suspend fun updateTaskOrSeries(
        taskId: TaskId,
        then: suspend (List<Task>) -> Unit,
        decide: (task: Task, members: List<Task>) -> List<Task>,
    ): Result<List<Task>> =
        runCatchingCancellable {
            writeBoundary.write {
                val uid = currentUserId()
                val task =
                    store[taskId.value]?.takeIf { it.userId == uid }
                        ?: throw AppError.NotFound("Task $taskId not found", code = "task.not_found")
                val members = task.seriesId?.let { seriesWrites.members(it) }.orEmpty()
                val rows = decide(task, members)
                // The same bound production puts on the decision: the answer has to
                // include the addressed task and to stay inside its series. A fake
                // that accepts what production refuses cannot fail the test that
                // production would fail.
                require(rows.any { it.id == task.id }) {
                    "The decision does not include the task it is about: ${task.id}"
                }
                val ids = rows.map { it.id }
                require(ids.distinct().size == ids.size) {
                    "The decision writes a row twice: $ids"
                }
                val reachable = members.mapTo(mutableSetOf()) { it.id }.apply { add(task.id) }
                require(rows.all { it.id in reachable }) {
                    "The decision reaches rows outside the series of ${task.id}: ${rows.map { it.id }}"
                }
                // The membership of the addressed row is the repository's to decide:
                // a decision that changes it is refused, the way production refuses
                // it. A fake that accepts what production refuses cannot fail the
                // test that production would fail.
                val addressed = rows.first { it.id == task.id }
                require(addressed.seriesId == task.seriesId) {
                    "The decision changes the series of ${task.id}: " +
                        "${task.seriesId} -> ${addressed.seriesId}"
                }
                // The canonical source is chosen from the *whole* series as it stands
                // after this write, not from the decision's subset — an occurrence-only
                // edit answers with one row, and taking that row as the source would
                // realign the rest of the series to an occurrence whose shared fields
                // lost the race. Production computes the same thing and passes it.
                //
                // The rule itself lives in [TaskSeriesShape.workSourceOf], the same
                // function the production writer calls: a fake that decided the
                // source on its own would answer differently from the real thing.
                val postWriteSeries = members.map { member -> rows.find { it.id == member.id } ?: member }
                val workSource = TaskSeriesShape.workSourceOf(before = members, after = postWriteSeries)
                val written =
                    if (rows.isEmpty()) {
                        emptyList()
                    } else {
                        seriesWrites.writeBatch(rows, workSource = workSource)
                    }
                // The callback runs inside the write, the way production runs it in
                // the same transaction: a write it makes is a savepoint of this one.
                insideTheWrite { then(written) }
                written
            }
        }

    /**
     * The adoption of a legacy repeating row into a series.
     *
     * The same critical section the production repository runs it in: the row is
     * read and written in one, and the work that follows the adoption — the
     * materialisation of the window — runs in it too. A failure in that work
     * leaves the row without a series id, the way the failed transaction leaves
     * it in production.
     */
    override suspend fun adoptIntoSeries(
        taskId: TaskId,
        seriesId: TaskSeriesId,
        then: suspend (Task) -> Unit,
    ): Result<Task> =
        runCatchingCancellable {
            writeBoundary.write { seriesMutations.adoptIntoSeries(taskId, seriesId, then) }
        }

    /**
     * The detach: the row and the members of its series are read and written in one
     * critical section, so the rule is made on the series as it stands now.
     */
    override suspend fun detachFromSeries(
        taskId: TaskId,
        decide: (task: Task, members: List<Task>) -> List<Task>,
    ): Result<Task> =
        runCatchingCancellable {
            writeBoundary.write { seriesMutations.detachFromSeries(taskId, decide) }
        }

    /**
     * Archives the whole series inside one write boundary, as production archives it
     * inside one transaction: the members are read *inside* the boundary, so a member
     * another writer adds is archived with the rest, and a refused member fails the
     * whole archive rather than leaving half of it written.
     */
    override suspend fun archiveSeries(seriesId: TaskSeriesId): Result<List<TaskId>> =
        runCatchingCancellable {
            writeBoundary.write {
                val uid = currentUserId()
                val members = seriesWrites.members(seriesId)
                if (members.isEmpty()) {
                    throw IllegalStateException("Series $seriesId has no members")
                }
                // One timestamp for the whole batch, as `TaskRepository.archiveSeries`
                // reads it once: the members went away together, and an undo restores
                // them as one action.
                val now = clock.now()
                members.map { member ->
                    store[member.id.value]?.takeIf { it.userId == uid }
                        ?: throw IllegalArgumentException("Task not found or not owned: ${member.id.value}")
                    // Both stamps, as `softDeleteForUser` writes both:
                    // `UPDATE tasks SET archived_at = :ts, updated_at = :ts`.
                    store.upsert(member.copy(userId = uid, archivedAt = now, updatedAt = now))
                    member.id
                }
            }
        }

    /**
     * The merge: both series are read and written in one critical section, so the
     * join is made on the series as they stand now.
     */
    override suspend fun mergeSeries(
        seriesId: TaskSeriesId,
        otherSeriesId: TaskSeriesId,
        decide: (members: List<Task>, others: List<Task>) -> List<Task>,
    ): Result<List<Task>> =
        runCatchingCancellable {
            writeBoundary.write { seriesMutations.mergeSeries(seriesId, otherSeriesId, decide) }
        }

    /**
     * The members of a series as the store holds them.
     *
     * A plain read, not a flow: this one can be made inside a write, and the
     * production repository reads the members of a series the same way.
     */
    override suspend fun seriesMembers(seriesId: TaskSeriesId): List<Task> = seriesWrites.members(seriesId)

    override fun observeSeries(seriesId: TaskSeriesId): Flow<List<Task>> =
        currentUser.observeForCurrentUser { uid ->
            store.state
                .onStart { emit(store.state.value) }
                .map { map ->
                    map.values
                        .filter { it.userId == uid && it.seriesId == seriesId }
                        .sortedBy { it.dueDate }
                }
        }

    /**
     * How many times [legacyRecurringTasks] was read.
     *
     * The launch repair is gated by a per-profile marker, and the point of the
     * gate is that a repaired profile runs no query at all. Counting the reads is
     * the only way a test can tell "the gate worked" from "the query ran and found
     * nothing".
     */
    var legacyRecurringQueries: Int = 0
        private set

    override suspend fun legacyRecurringTasks(): List<Task> {
        legacyRecurringQueries++
        val uid = currentUserId()
        return store
            .values()
            .filter { it.userId == uid && !it.isTrashed && it.recurrence != null && it.seriesId == null }
            .sortedBy { it.dueDate }
    }

    override suspend fun delete(id: TaskId): Result<Unit> {
        deleteOverride?.let { return it }
        return runCatchingCancellable {
            // Production `delete` soft-deletes (sets archivedAt) and keeps the row.
            // The fake hard-deleted it, so a test asserting "the task is in the
            // trash" or "deleting twice fails" could not pass against the fake.
            val uid = currentUserId()
            val existing =
                store[id.value]?.takeIf { it.userId == uid }
                    ?: throw IllegalArgumentException("Task not found or not owned: ${id.value}")
            store.upsert(existing.copy(archivedAt = clock.now()))
        }
    }

    /**
     * Applies a document the way the production repository applies it.
     *
     * A document says what it carries: the parts it does not speak about are
     * left alone. The fake used to store the whole task, which turned an
     * absent claim into a deletion — the very defect the document type was
     * introduced to remove — and a test written against the fake would have
     * failed against the fake and passed against production.
     */
    override suspend fun upsert(document: TaskDocument): Task {
        val stored = store[document.task.id.value]
        val task =
            document.task.copy(
                tags = document.tags ?: stored?.tags.orEmpty(),
                blockedBy = document.blockedBy ?: stored?.blockedBy.orEmpty(),
            )
        TaskSeriesShape.requireRuleLivesInSeries(task)
        store.upsert(task)
        return task
    }

    /**
     * Removes every task of the current profile, archived ones included.
     *
     * The fake mirrors production: a hard delete of every row the profile owns,
     * not a sweep of the live ones. The archived tasks are exactly the rows a
     * live sweep leaves behind, so a fake that swept them would hide the defect
     * this operation exists to fix.
     */
    override suspend fun deleteAllForCurrentProfile(): Result<Int> =
        runCatchingCancellable {
            val uid = currentUserId()
            val doomed = store.values().filter { it.userId == uid }
            doomed.forEach { store.remove(it.id.value) }
            doomed.size
        }

    // ── Domain-specific user-scoped observers ────────────────────────────────────

    override fun observeByFilter(filter: TaskFilter): Flow<List<Task>> {
        observeByFilterCalls++
        // The failure is taken when the list is asked for, not when it is collected:
        // the caller asks for a list per attempt, so the failure belongs to the ask.
        val failure = nextObserveFilterFailure
        nextObserveFilterFailure = null
        return currentUser.observeForCurrentUser { uid ->
            if (failure != null) {
                flow<List<Task>> { throw failure }
            } else {
                store.state
                    .onStart { emit(store.state.value) }
                    .map { map ->
                        map.values
                            .filter { it.userId == uid }
                            .filter {
                                TaskDomain.matchesFilter(
                                    it,
                                    filter,
                                    kotlin.time.Instant
                                        .fromEpochMilliseconds(
                                            clock
                                                .now()
                                                .toEpochMilliseconds(),
                                        ).toLocalDateTime(timeZone.current())
                                        .date,
                                )
                            }.sortedWith(
                                compareBy({
                                    it.dueDate?.toString()
                                        ?: "\uFFFF"
                                }, { !it.isPinned }),
                            )
                    }
            }
        }
    }

    override fun observeByDate(date: kotlinx.datetime.LocalDate): Flow<List<Task>> =
        currentUser.observeForCurrentUser { uid ->
            store.state
                .onStart { emit(store.state.value) }
                .map { map ->
                    map.values
                        .filter { it.userId == uid }
                        .filter { !it.isTrashed && !it.someday && it.dueDate == date }
                        .sortedWith(compareBy({ !it.isPinned }))
                }
        }

    override fun observeSubtasks(parentId: TaskId): Flow<List<Task>> =
        currentUser.observeForCurrentUser { uid ->
            store.state
                .onStart { emit(store.state.value) }
                .map { map ->
                    map.values
                        .filter { it.parentTaskId == parentId && it.userId == uid && it.archivedAt == null }
                        .sortedWith(compareBy<Task> { it.sortOrder }.thenBy { it.createdAt })
                }
        }

    override suspend fun reorderSubtasks(
        parentId: TaskId,
        orderedIds: List<TaskId>,
    ): Result<Unit> {
        reorderSubtasksOverride?.let { return it }
        return runCatchingCancellable {
            val now = clock.now()
            val uid = currentUser.scopedUserId.value
            store.update { map ->
                val currentIds =
                    map.values
                        .filter { it.parentTaskId == parentId && it.userId == uid && it.archivedAt == null }
                        .map { it.id.value }
                        .toSet()
                val requestedIds = orderedIds.map { it.value }
                require(requestedIds.size == currentIds.size && requestedIds.toSet() == currentIds) {
                    "Reorder must include the full current subtask set for parent ${parentId.value}"
                }
                val next = map.toMutableMap()
                requestedIds.forEachIndexed { index, id ->
                    val task = next[id] ?: return@forEachIndexed
                    if (task.parentTaskId != parentId || task.userId != uid) return@forEachIndexed
                    next[id] = task.copy(sortOrder = index, updatedAt = now)
                }
                next
            }
        }
    }

    // ── Legacy / DAO-backed methods ─────────────────────────────────────────────

    override suspend fun softDelete(id: TaskId): Result<Unit> {
        softDeleteOverride?.let { return it }
        softDeleteObserver?.invoke(id)
        return runCatchingCancellable {
            store[id.value]?.let { task ->
                val deleted = task.copy(archivedAt = clock.now())
                store.upsert(deleted)
            }
        }
    }

    override suspend fun get(id: TaskId): Task? {
        val uid = currentUserId()
        return store[id.value]?.takeIf { it.userId == uid }
    }

    override suspend fun restore(id: TaskId): Result<Unit> {
        restoreOverride?.let { return it }
        restoreObserver?.invoke(id)
        return runCatchingCancellable {
            // The same refusal the real repository makes: only a task that is in
            // the trash can be put back out of it.
            val task = store[id.value] ?: throw IllegalArgumentException("Task $id not found")
            require(task.archivedAt != null) { "Task $id is not archived" }
            store.upsert(task.copy(archivedAt = null))
        }
    }

    override suspend fun complete(
        id: TaskId,
        force: Boolean,
    ): Result<Boolean> {
        completeOverride?.let { return it }
        return runCatchingCancellable {
            val task = store[id.value] ?: return@runCatchingCancellable false
            if (!force && Blocking.isBlocked(task, store.values())) {
                // The same refusal the real repository makes in its statement.
                false
            } else {
                store.upsert(task.copy(completedAt = clock.now()))
                true
            }
        }
    }

    override suspend fun reopen(id: TaskId): Result<Unit> {
        reopenOverride?.let { return it }
        return runCatchingCancellable {
            store[id.value]?.let { task ->
                store.upsert(task.copy(completedAt = null))
            }
        }
    }

    override suspend fun completeOccurrence(
        id: TaskId,
        completedAt: Long,
        updatedAt: Long,
        force: Boolean,
    ): Result<Boolean> {
        completeOverride?.let { return it }
        return runCatchingCancellable {
            val task = store[id.value] ?: return@runCatchingCancellable false
            if (!force && Blocking.isBlocked(task, store.values())) {
                // The same refusal the real repository makes in its statement.
                false
            } else {
                store.upsert(
                    task.copy(
                        completedAt = kotlin.time.Instant.fromEpochMilliseconds(completedAt),
                        updatedAt = kotlin.time.Instant.fromEpochMilliseconds(updatedAt),
                    ),
                )
                true
            }
        }
    }

    override suspend fun moveDueDate(
        id: TaskId,
        nextDue: LocalDate,
        updatedAt: Long,
    ): Result<Unit> =
        runCatchingCancellable {
            store[id.value]?.let { task ->
                store.upsert(
                    task.copy(
                        dueDate = nextDue,
                        updatedAt = kotlin.time.Instant.fromEpochMilliseconds(updatedAt),
                    ),
                )
            }
        }

    override suspend fun blockedTaskIds(taskIds: Collection<TaskId>): Set<TaskId> {
        blockedTaskIdsOverride?.let { return it }
        if (taskIds.isEmpty()) return emptySet()
        val blockers = Blocking.activeBlockersByTask(store.values())
        return taskIds.filter { blockers.containsKey(it) }.toSet()
    }

    override suspend fun openBlockersOf(taskId: TaskId): List<Task> {
        openBlockersOverride?.let { return it(taskId) }
        val uid = currentUserId()
        val task = store[taskId.value]?.takeIf { it.userId == uid } ?: return emptyList()
        return Blocking.activeBlockers(task, store.values().filter { it.userId == uid })
    }

    override suspend fun togglePinned(id: TaskId): Result<Unit> {
        togglePinnedOverride?.let { return it }
        return runCatchingCancellable {
            store[id.value]?.let { task ->
                val toggled = task.copy(isPinned = !task.isPinned)
                store.upsert(toggled)
            }
        }
    }

    override suspend fun exists(id: TaskId): Boolean {
        val uid = currentUserId()
        return store[id.value]?.userId == uid
    }

    override suspend fun setTags(
        taskId: TaskId,
        tagIds: List<TagId>,
        actor: TagEditActor,
    ): Result<Unit> {
        setTagsOverride?.let { return it }
        return runCatchingCancellable {
            writeBoundary.write {
                tagWrites.applyTagSet(taskId, actor) { tagIds.toSet() }
            }
        }
    }

    override suspend fun addTags(
        taskId: TaskId,
        tagIds: Collection<TagId>,
        actor: TagEditActor,
    ): Result<Unit> {
        addTagsOverride?.let { return it }
        return runCatchingCancellable {
            writeBoundary.write {
                tagWrites.applyTagSet(taskId, actor) { current -> current + tagIds }
            }
        }
    }

    override suspend fun removeTags(
        taskId: TaskId,
        tagIds: Collection<TagId>,
        actor: TagEditActor,
    ): Result<Boolean> =
        runCatchingCancellable {
            writeBoundary.write { tagWrites.applyTagSet(taskId, actor) { current -> current - tagIds.toSet() } }
        }

    override fun getTagIds(taskId: TaskId): Flow<List<TagId>> =
        currentUser.observeForCurrentUser { uid ->
            store.state.map { list ->
                list[taskId.value]?.takeIf { it.userId == uid }?.tags
                    ?: emptyList()
            }
        }

    override suspend fun setDependencies(
        taskId: TaskId,
        deps: Set<TaskId>,
    ): Result<Unit> {
        setDependenciesOverride?.let { return it }
        return runCatchingCancellable {
            val uid = currentUserId().value
            dao.clearDependenciesForUser(taskId.value, uid)
            deps.forEach { dep ->
                dao.upsertDependencyForUser(taskId.value, dep.value, DependencyVerb.BLOCKS.name, uid)
            }
            // The task carries its blocking edges, the way production resolves them
            // on read. A fake that kept the edges only in the join table would
            // answer "is this task blocked?" differently from the real thing.
            store.upsert(store[taskId.value]?.copy(blockedBy = deps) ?: return@runCatchingCancellable)
        }
    }

    override suspend fun setDependency(
        from: TaskId,
        to: TaskId,
        verb: DependencyVerb,
        enabled: Boolean,
    ): Result<Unit> =
        runCatchingCancellable {
            val uid = currentUserId().value
            if (enabled) {
                dao.upsertDependencyForUser(from.value, to.value, verb.name, uid)
            } else {
                dao.removeDependencyForVerb(from.value, to.value, verb.name, uid)
            }
            // Only the blocking edges travel on the task, and only while they are
            // there: the same narrowing production applies when it reads a task.
            val task = store[from.value] ?: return@runCatchingCancellable
            val blockedBy =
                if (verb == DependencyVerb.BLOCKS) {
                    if (enabled) task.blockedBy + to else task.blockedBy - to
                } else {
                    task.blockedBy
                }
            store.upsert(task.copy(blockedBy = blockedBy))
        }

    override suspend fun setDependencyRelations(
        taskId: TaskId,
        relations: Map<TaskId, DependencyVerb>,
    ): Result<Unit> =
        runCatchingCancellable {
            val uid = currentUserId().value
            dao.clearDependenciesForUser(taskId.value, uid)
            relations.forEach { (dep, verb) ->
                dao.upsertDependencyForUser(taskId.value, dep.value, verb.name, uid)
            }
            val blockedBy = relations.filterValues { it == DependencyVerb.BLOCKS }.keys
            val task = store[taskId.value] ?: return@runCatchingCancellable
            store.upsert(task.copy(blockedBy = blockedBy))
        }
}

// ─── TaskMutationsUseCase ────────────────────────────────────────────────────

/**
 * In-memory fake of [com.singularity.todo.feature.tasks.domain.usecase.TaskMutationsUseCase].
 * Delegates directly to the provided [TaskRepository], mirroring the production logic
 * but with an in-memory store.
 *
 * @param repo The repository to delegate to. Pass a [FakeTaskRepository] for fully
 *        in-memory testing of the bulk operations.
 */
open class FakeTaskMutationsUseCase(repo: TaskRepository) : TaskMutationsUseCase(repo)

// ─── ChecklistRepository ─────────────────────────────────────────────────────

class FakeChecklistRepository : ChecklistRepository {
    internal val items = MutableStateFlow<Map<String, ChecklistItem>>(emptyMap())

    /**
     * Makes [addItem] fail, for a test that needs a write to break halfway.
     *
     * The hook is asked for every title and returns null to let the write through, so
     * a test can break the second row and not the first. Null by default, so an
     * existing test changes nothing.
     */
    var addItemOverride: ((String) -> Result<ChecklistItemId>?)? = null

    /**
     * Runs after the row was written and before the write returns.
     *
     * The hook is where a test stands for the write that committed and then lost
     * its result: the row is there, and the id the caller would have got never
     * arrived. That is the moment a write is cut short *after* the database has
     * committed — the moment the id has to be known already. Null by default, so
     * an existing test changes nothing.
     */
    var afterWrite: (suspend (ChecklistItemId) -> Unit)? = null

    /**
     * The ids [delete] was called for, in order — the calls that were cut short included.
     *
     * A take-back that runs twice shows here, and a row that is taken back twice is a
     * row the repository refuses the second time.
     */
    val deleteCalls = mutableListOf<ChecklistItemId>()

    /** The ids [delete] took back — the calls that got that far. */
    val deletedIds = mutableListOf<ChecklistItemId>()

    /**
     * Interrupts [delete], for a test that needs a take-back to be cut short.
     *
     * The hook is asked for every delete and may throw; the throw stands for the
     * driver noticing that the scope is gone. Null by default, so an existing test
     * changes nothing.
     */
    var deleteOverride: (suspend (ChecklistItemId) -> Unit)? = null

    /** Seeds items by merging into existing state (adds or overwrites by id). */
    fun seed(vararg items: ChecklistItem) {
        this.items.value += items.associateBy { it.id.value }
    }

    fun add(item: ChecklistItem) {
        items.value += (item.id.value to item)
    }

    fun clear() {
        items.value = emptyMap()
    }

    override fun watchByTask(taskId: String): Flow<List<ChecklistItem>> =
        items.map { map ->
            map.values
                .filter { it.taskId == taskId }
                .sortedBy { it.sortOrder }
        }

    override suspend fun addItem(
        taskId: String,
        title: String,
        id: ChecklistItemId,
    ): Result<ChecklistItemId> {
        addItemOverride?.invoke(title)?.let { return it }
        return runCatchingCancellable {
            val item =
                ChecklistItem(
                    id = id,
                    taskId = taskId,
                    title = title,
                    isCompleted = false,
                    sortOrder = 0,
                )
            items.value += (item.id.value to item)
            afterWrite?.invoke(item.id)
            item.id
        }
    }

    override suspend fun toggleItem(
        taskId: String,
        itemId: ChecklistItemId,
        actor: String,
    ): Result<Unit> =
        runCatchingCancellable {
            val current =
                items.value.values.firstOrNull { it.id == itemId && it.taskId == taskId }
                    ?: throw IllegalArgumentException("Checklist item not found: $itemId")
            items.value += itemId.value to
                current.copy(
                    isCompleted = !current.isCompleted,
                    checkedBy = actor,
                )
        }

    override suspend fun upsert(item: ChecklistItem): Result<Unit> =
        runCatchingCancellable {
            items.value += (item.id.value to item)
        }

    override suspend fun delete(id: ChecklistItemId): Result<Unit> =
        runCatchingCancellable {
            deleteCalls += id
            deleteOverride?.invoke(id)
            deletedIds += id
            items.value = items.value.filterKeys { it != id.value }
        }

    override suspend fun reorder(
        taskId: String,
        orderedIds: List<ChecklistItemId>,
    ): Result<Unit> {
        reorderOverride?.let { return it }
        return runCatchingCancellable {
            val updated = items.value.toMutableMap()
            orderedIds.forEachIndexed { index, id ->
                val item = updated[id.value] ?: return@forEachIndexed
                if (item.taskId != taskId) return@forEachIndexed
                updated[id.value] = item.copy(sortOrder = index)
            }
            items.value = updated
        }
    }

    /** Makes the next [reorder] fail, for the error path. */
    var reorderOverride: Result<Unit>? = null

    override suspend fun createBatch(
        taskId: String,
        items: List<ChecklistItem>,
    ): Result<Unit> =
        runCatchingCancellable {
            this.items.value += items.associateBy { it.id.value }
        }
}

// ─── ReminderRepository ──────────────────────────────────────────────────────

open class FakeProjectRemindersRepository(
    private val currentUser: ProfileAwareCurrentUser = FakeProfileAwareCurrentUser(),
) : ProjectRemindersRepository {
    internal val reminders = MutableStateFlow<Map<String, ProjectReminder>>(emptyMap())

    fun seed(vararg items: ProjectReminder) {
        reminders.value = items.associateBy { it.id.value }
    }

    /** Every reminder currently stored — convenience for assertions. */
    fun all(): List<ProjectReminder> = reminders.value.values.toList()

    var upsertOverride: Result<Unit>? = null
    var deleteByProjectOverride: Result<Unit>? = null
    var markFiredOverride: Result<Unit>? = null

    override fun observeAll(): Flow<List<ProjectReminder>> =
        currentUser.observeForCurrentUser { uid ->
            reminders.map { m ->
                m.values
                    .filter { it.userId == uid }
                    .sortedBy { it.fireAt }
            }
        }

    override fun watchByProject(projectId: ProjectId): Flow<List<ProjectReminder>> =
        currentUser.observeForCurrentUser { uid ->
            reminders.map { m ->
                m.values
                    .filter { it.projectId == projectId && it.userId == uid }
                    .sortedBy { it.fireAt }
            }
        }

    override fun observe(id: ProjectReminderId): Flow<ProjectReminder?> =
        currentUser.observeForCurrentUser { uid ->
            reminders.map { m -> m.values.firstOrNull { it.id == id && it.userId == uid } }
        }

    override suspend fun get(id: ProjectReminderId): ProjectReminder? {
        val uid = currentUser.scopedUserId.value
        return reminders.value.values.firstOrNull { it.id == id && it.userId == uid }
    }

    override suspend fun upsert(reminder: ProjectReminder): Result<Unit> {
        upsertOverride?.let { return it }
        return runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            // Mirrors the real impl: the owner is re-stamped, never taken from the caller.
            reminders.value += (reminder.id.value to reminder.copy(userId = uid))
        }
    }

    override suspend fun delete(id: ProjectReminderId): Result<Unit> =
        runCatchingCancellable {
            reminders.value -= (id.value)
        }

    override suspend fun delete(
        id: ProjectReminderId,
        userId: UserId,
    ): Result<Unit> =
        runCatchingCancellable {
            reminders.value -= (id.value)
        }

    override suspend fun deleteByProject(projectId: ProjectId): Result<Unit> {
        deleteByProjectOverride?.let { return it }
        return runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            reminders.value = reminders.value.filterValues { it.projectId != projectId || it.userId != uid }
        }
    }

    override fun watchDueBefore(nowEpochMs: Long): Flow<List<ProjectReminder>> =
        currentUser.observeForCurrentUser { uid ->
            reminders.map { m -> m.values.filter { it.userId == uid && it.fireAt <= nowEpochMs } }
        }

    override fun watchRecentDueBefore(
        nowEpochMs: Long,
        limit: Int,
    ): Flow<List<ProjectReminder>> =
        currentUser.observeForCurrentUser { uid ->
            reminders.map { m ->
                m.values
                    .filter { it.userId == uid && it.fireAt <= nowEpochMs }
                    .sortedByDescending { it.fireAt }
                    .take(limit)
            }
        }

    override suspend fun markFired(
        reminderId: ProjectReminderId,
        lastFiredAt: Long,
    ): Result<Unit> {
        markFiredOverride?.let { return it }
        return runCatchingCancellable {
            val existing =
                reminders.value[reminderId.value]
                    ?: return@runCatchingCancellable
            reminders.value += (reminderId.value to existing.copy(lastFiredAt = lastFiredAt))
        }
    }
}

/**
 * In-memory [AttachmentAnnotationRepository] for ViewModel tests.
 *
 * Holds rows in a `MutableStateFlow` rather than a map, so a test that watches the list
 * sees an emission per write — which is what makes the "a stale note survives a text
 * change" assertions meaningful instead of trivially true.
 *
 * @param currentUser resolves the owning profile the way the real repository does. The
 *   fake does not filter by it: ownership is the repository's contract and these tests are
 *   about the ViewModel, not about profile isolation. [FakeAppDatabase] and
 *   `AttachmentAnnotationRepositoryImpl` cover that.
 * @param idGenerator override for a test that needs a predictable id.
 */
class FakeAttachmentAnnotationRepository(
    private val currentUser: ProfileAwareCurrentUser = FakeProfileAwareCurrentUser(),
    private val idGenerator: () -> AttachmentAnnotationId = { AttachmentAnnotationId.generate() },
    /**
     * Injected, defaulting to [FakeClock].
     *
     * The default this carried was `Clock.System`, which is what
     * `NoDirectClockSystemRuleTest` exists to stop and what the note above this one
     * claimed to be avoiding. Dropping the default entirely would also satisfy the rule,
     * but it would be the wrong fix: the convention at the top of this file is that a
     * fake stamps timestamps with a *fixed* instant and stays overridable, so a test that
     * cares about a timestamp can still say which one. `Clock.System` was wrong for the
     * reason the convention states — a wall-clock default is a way to forget what "now"
     * means — and removing the parameter would not have addressed that.
     */
    private val clock: Clock = FakeClock(),
) : AttachmentAnnotationRepository {
    private val rows = MutableStateFlow<List<AttachmentAnnotation>>(emptyList())

    /**
     * When set, the next write fails with this instead of applying.
     *
     * A field rather than a `Result` to return, because the failure has to come from the
     * same place a real one would — inside the write — and a pre-baked `Result.failure`
     * would let a test pass while the repository's own error handling went unexercised.
     */
    var failNextWrite: Throwable? = null

    /** Calls recorded in order, so a test can assert what reached the repository. */
    val calls = mutableListOf<String>()

    override fun watchForAttachment(attachmentId: AttachmentId): Flow<List<AttachmentAnnotation>> =
        rows.map { all -> all.filter { it.range.attachmentId == attachmentId && !it.isDeleted } }

    override suspend fun create(
        range: TextRange,
        note: String,
    ): Result<AttachmentAnnotation> {
        calls += "create"
        failNextWrite?.let { pending ->
            failNextWrite = null
            return Result.failure(pending)
        }
        val now = clock.now()
        val annotation =
            AttachmentAnnotation(
                id = idGenerator(),
                range = range,
                note = note,
                userId = currentUser.scopedUserId.value,
                createdAt = now,
                updatedAt = now,
            )
        rows.value = rows.value + annotation
        return Result.success(annotation)
    }

    override suspend fun update(
        id: AttachmentAnnotationId,
        note: String,
    ): Result<Unit> {
        calls += "update"
        failNextWrite?.let { pending ->
            failNextWrite = null
            return Result.failure(pending)
        }
        if (rows.value.none { it.id == id }) return Result.failure(NoSuchElementException("$id"))
        rows.value = rows.value.map { if (it.id == id) it.copy(note = note, updatedAt = clock.now()) else it }
        return Result.success(Unit)
    }

    override suspend fun delete(id: AttachmentAnnotationId): Result<Unit> {
        calls += "delete"
        failNextWrite?.let { pending ->
            failNextWrite = null
            return Result.failure(pending)
        }
        if (rows.value.none { it.id == id }) return Result.failure(NoSuchElementException("$id"))
        rows.value = rows.value.map { if (it.id == id) it.copy(deletedAt = clock.now()) else it }
        return Result.success(Unit)
    }

    /** Seeds a row without going through [create], for a test that needs a given id. */
    fun seed(annotation: AttachmentAnnotation) {
        rows.value = rows.value.filterNot { it.id == annotation.id } + annotation
    }
}

open class FakeReminderRepository(private val currentUser: ProfileAwareCurrentUser = FakeProfileAwareCurrentUser()) :
    ReminderRepository {
    internal val reminders = MutableStateFlow<Map<String, Reminder>>(emptyMap())

    fun seed(vararg reminders: Reminder) {
        this.reminders.value = reminders.associateBy { it.id.value }
    }

    // ─── Configurable results (for failure-path tests) ────────────────────
    var upsertOverride: Result<Unit>? = null
    var deleteOverride: Result<Unit>? = null
    var deleteWithUserIdOverride: Result<Unit>? = null
    var deleteByTaskOverride: Result<Unit>? = null
    var markFiredOverride: Result<Unit>? = null

    // ─── Generic CRUD (ambient user) ─────────────────────────────────────────

    // Deliberately NOT scoped to the current user: this is the cross-profile read the
    // alarm re-arm depends on, and a fake that filtered here would hide the very gap the
    // real query exists to close.
    override fun observeAllProfiles(): Flow<List<Reminder>> = reminders.map { map -> map.values.sortedBy { it.fireAt } }

    override fun observeAll(): Flow<List<Reminder>> =
        currentUser.observeForCurrentUser { uid ->
            reminders.map { map ->
                map.values
                    .filter { it.userId == uid }
                    .sortedBy { it.fireAt }
            }
        }

    override fun observe(id: ReminderId): Flow<Reminder?> =
        currentUser.observeForCurrentUser { uid ->
            reminders.map { map -> map.values.firstOrNull { it.id == id && it.userId == uid } }
        }

    override suspend fun get(id: ReminderId): Reminder? {
        val uid = currentUser.scopedUserId.value
        return reminders.value.values.firstOrNull { it.id == id && it.userId == uid }
    }

    override suspend fun upsert(reminder: Reminder): Result<Unit> {
        upsertOverride?.let { return it }
        return runCatchingCancellable {
            reminders.value += (reminder.id.value to reminder)
        }
    }

    override suspend fun delete(id: ReminderId): Result<Unit> {
        deleteOverride?.let { return it }
        return runCatchingCancellable {
            reminders.value = reminders.value.filterKeys { it != id.value }
        }
    }

    override suspend fun delete(
        id: ReminderId,
        userId: UserId,
    ): Result<Unit> {
        deleteWithUserIdOverride?.let { return it }
        return runCatchingCancellable {
            reminders.value = reminders.value.filterKeys { it != id.value }
        }
    }

    // ─── Domain methods ─────────────────────────────────────────────────────

    override fun observeRecurringTaskIds(): Flow<Set<TaskId>> =
        currentUser.observeForCurrentUser { uid ->
            reminders.map { map ->
                map.values
                    .filter { it.userId == uid && it.recurringPattern != null }
                    .mapTo(mutableSetOf()) { it.taskId }
            }
        }

    override fun watchByTask(taskId: TaskId): Flow<List<Reminder>> =
        currentUser.observeForCurrentUser { uid ->
            reminders.map { map ->
                map.values
                    .filter { it.taskId == taskId && it.userId == uid }
                    .sortedBy { it.fireAt }
            }
        }

    override fun watchDueBefore(nowEpochMs: Long): Flow<List<Reminder>> =
        currentUser.observeForCurrentUser { uid ->
            reminders.map { map ->
                map.values
                    .filter { it.fireAt <= nowEpochMs && it.userId == uid }
                    .sortedBy { it.fireAt }
            }
        }

    override fun watchRecentDueBefore(
        nowEpochMs: Long,
        limit: Int,
    ): Flow<List<Reminder>> =
        currentUser.observeForCurrentUser { uid ->
            reminders.map { map ->
                map.values
                    .filter { it.fireAt <= nowEpochMs && it.userId == uid }
                    .sortedBy { r -> -r.fireAt }
                    .take(limit)
            }
        }

    override suspend fun deleteByTask(taskId: TaskId): Result<Unit> {
        deleteByTaskOverride?.let { return it }
        return runCatchingCancellable {
            reminders.value = reminders.value.filterValues { it.taskId != taskId }
        }
    }

    override suspend fun markFired(
        reminderId: ReminderId,
        lastFiredAt: Long,
    ): Result<Unit> {
        markFiredOverride?.let { return it }
        return runCatchingCancellable {
            val existing =
                reminders.value[reminderId.value]
                    ?: return@runCatchingCancellable
            reminders.value += (reminderId.value to existing.copy(lastFiredAt = lastFiredAt))
        }
    }
}

// ─── AuthRepository ───────────────────────────────────────────────────────────

class FakeAuthRepository(initialSession: Session = Session.Anonymous(TestUsers.DEFAULT)) : AuthRepository {
    private val _currentSession = MutableStateFlow(initialSession)

    // Return _currentSession directly — MutableStateFlow IS a StateFlow, so this satisfies
    // the interface. Using asStateFlow() creates a new wrapper each call, which
    // breaks shared subscription state between callers.
    override val currentSession: StateFlow<Session> = _currentSession

    private val _isLoading = MutableStateFlow(false)
    override val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    // ─── Error injection axis ────────────────────────────────────────────────

    /**
     * When non-null, the next [signIn] call returns this result instead of succeeding.
     *
     * Drives the `AUTH-SIGNIN-01` axis: a wrong password response from the server
     * produces an `AppError.Auth` that the UI must display as "wrong password".
     *
     * Reset between tests by [clearCallHistory].
     */
    var signInErrorToInject: Throwable? = null

    /**
     * When non-null, the next [signUp] call returns this result instead of
     * succeeding.
     *
     * A field rather than a one-shot, because a test that checks the UI reaction
     * to a failure needs the fake to still fail on the next call too.
     *
     * Reset between tests by [clearCallHistory].
     */
    var signUpErrorToInject: Throwable? = null

    /**
     * When non-null, the session emitted after the next [signUp] call completes
     * successfully is this value instead of leaving the session unchanged.
     *
     * Drives the `AUTH-SIGNUP-02` axis: a sign-up that requires email
     * confirmation succeeds at the transport layer but produces a `SignedOut`
     * session (the account exists, the user has to confirm the address before
     * they can sign in).
     *
     * Reset between tests by [clearCallHistory].
     */
    var signUpSessionOnSuccess: Session? = null

    override suspend fun signUp(
        email: String,
        password: String,
    ): Result<Unit> {
        val error = signUpErrorToInject
        if (error != null) {
            signUpErrorToInject = null
            return Result.failure(error)
        }
        val sessionOnSuccess = signUpSessionOnSuccess
        signUpSessionOnSuccess = null
        return runCatchingCancellable {
            if (sessionOnSuccess != null) {
                _currentSession.value = sessionOnSuccess
            }
        }
    }

    // These three used to be `Result.success(Unit)` — a success that changed
    // nothing, so a UI flow that signed in would report "you are signed in" while
    // the session stayed anonymous. Nothing could catch that from the UI, because
    // the UI had nothing to observe: `ProfileAwareCurrentUser` reads the session,
    // and the session never moved. Every auth journey therefore had a fake
    // underneath it that could not be asserted against, which is the whole reason
    // the `AUTH-*` scenarios have no carriers.
    //
    // They now transition, keeping the current `userId` so the account does not
    // silently change identity underneath data a test already seeded — a sign-in
    // that swapped the owner would orphan every row and fail somewhere far from
    // here.
    override suspend fun signIn(
        email: String,
        password: String,
    ): Result<Unit> {
        val error = signInErrorToInject
        if (error != null) {
            signInErrorToInject = null
            return Result.failure(error)
        }
        return runCatchingCancellable { _currentSession.value = signedInAs(currentUserId, email) }
    }

    override suspend fun startLocalSession(): Result<Unit> =
        runCatchingCancellable { _currentSession.value = Session.Anonymous(currentUserId) }

    override suspend fun updatePassword(newPassword: String): Result<Unit> =
        runCatchingCancellable { /* Fake: always succeeds */ }

    override suspend fun sendMagicLink(email: String): Result<Unit> =
        runCatchingCancellable { /* Fake: always succeeds */ }

    override suspend fun verifyMagicLink(
        email: String,
        token: String,
    ): Result<Unit> =
        runCatchingCancellable {
            _currentSession.value = signedInAs(currentUserId, email)
        }

    /**
     * The identity this repository currently holds, whichever session carries it.
     *
     * Falls back to [TestUsers.DEFAULT] when signed out, so a test that starts
     * from `SignedOut` and signs in gets the same owner as one that started
     * anonymous — otherwise the two would seed under different owners and the
     * difference would read as a product bug.
     */
    private val currentUserId: UserId
        get() =
            when (val s = _currentSession.value) {
                is Session.SignedIn -> s.userId
                is Session.Anonymous -> s.userId
                else -> TestUsers.DEFAULT
            }

    private fun signedInAs(
        userId: UserId,
        email: String,
    ): Session.SignedIn =
        Session.SignedIn(
            userId = userId,
            email = email,
            // Opaque to everything downstream; a test asserts on the session's
            // identity, never on the token, so a constant says "this stands in for a
            // credential" and cannot be mistaken for one.
            accessToken = "fake-access-token",
            refreshToken = "fake-refresh-token",
        )

    override suspend fun signOut(): Result<Unit> =
        runCatchingCancellable {
            _currentSession.value = Session.SignedOut
        }

    /**
     * Switches the session to a new anonymous user with [userId].
     * For use in tests that simulate profile/user switches.
     */
    fun setUserId(userId: UserId) {
        _currentSession.value = Session.Anonymous(userId)
    }

    /**
     * Resets all injectable error/session fields between tests.
     *
     * Call this in a `@After` or `@Before` method to ensure test isolation when
     * using `signInErrorToInject`, `signUpErrorToInject`, or `signUpSessionOnSuccess`.
     */
    fun clearCallHistory() {
        signInErrorToInject = null
        signUpErrorToInject = null
        signUpSessionOnSuccess = null
    }
}

// ─── ProjectsRepository ──────────────────────────────────────────────────────

class FakeProjectsRepository(
    private val currentUser: ProfileAwareCurrentUser = FakeProfileAwareCurrentUser(),
    private val clock: Clock = FakeClock(),
) : ProjectsRepository {
    internal val store =
        InMemoryStore<Project>(
            keyOf = { it.id.value },
        )

    fun seed(vararg projects: Project) = store.seed(projects.toList())

    fun add(project: Project) = store.upsert(project)

    fun clear() = store.clear()

    // ─── Configurable results (for failure-path tests) ────────────────────
    // Same shape as FakeTaskRepository's block. Without these a test cannot
    // exercise a caller against a failed write at all: `create` always
    // succeeds, so "the caller handles failure" and "the caller was never given
    // one" are the same observation.
    var createOverride: Result<Project>? = null
    var updateOverride: Result<Project>? = null
    var deleteOverride: Result<Unit>? = null
    var restoreOverride: Result<Unit>? = null

    fun clearCallHistory() {
        createOverride = null
        updateOverride = null
        deleteOverride = null
        restoreOverride = null
    }

    // ─── GenericUserScopedRepository ──────────────────────────────────────────

    /**
     * How many times the whole table was asked for.
     *
     * A search that reads every project to find that it matches none of them is
     * a read of the whole table — on every search, and again on every change to
     * it. The count is what a measurement of that cost is made of.
     */
    var observeAllCalls: Int = 0
        private set

    /**
     * How many times the badge lookup was asked for.
     *
     * The lookup is resolved once per list build, not once per row — a list of a
     * thousand rows is one call, and this is what a test asserts that with.
     */
    var observeAllIncludingClosedCalls: Int = 0
        private set

    /**
     * The throwable the next observation fails with.
     *
     * Taken when the list is asked for, not when it is collected: the caller asks
     * for a list per subscription, so the failure belongs to the ask. Null by
     * default, so an existing test changes nothing.
     */
    var observeAllFailure: Throwable? = null

    override fun observeAll(): Flow<List<Project>> {
        observeAllCalls++
        val failure = observeAllFailure
        observeAllFailure = null
        return currentUser.observeForCurrentUser { uid ->
            if (failure != null) {
                flow<List<Project>> { throw failure }
            } else {
                store.state.map { list ->
                    list.values.filter { it.userId == uid && !it.isDeleted && it.closedAt == null }
                }
            }
        }
    }

    override fun observeAllIncludingClosed(): Flow<List<Project>> {
        observeAllIncludingClosedCalls++
        return currentUser.observeForCurrentUser { uid ->
            store.state.map { list ->
                list.values.filter { it.userId == uid && !it.isDeleted }
            }
        }
    }

    override fun observe(id: ProjectId): Flow<Project?> =
        currentUser.observeForCurrentUser { uid ->
            store.state.map { list -> list.values.firstOrNull { it.id == id && it.userId == uid } }
        }

    override suspend fun get(id: ProjectId): Project? {
        val uid = currentUser.scopedUserId.value
        return store[id.value]?.takeIf { it.userId == uid }
    }

    /**
     * Scoped to the current user, matching production's `watchByIdForUser`.
     * Previously this filtered by nothing, so it returned another user's project
     * and any test asserting cross-user isolation passed vacuously.
     */
    override fun observeProject(id: ProjectId): Flow<Project?> =
        currentUser.observeForCurrentUser { uid ->
            store.state.map { list -> list.values.firstOrNull { it.id == id && it.userId == uid } }
        }

    override suspend fun create(item: Project): Result<Project> {
        createOverride?.let { return it }
        return runCatchingCancellable {
            store.upsert(item)
            item
        }
    }

    override suspend fun update(item: Project): Result<Project> {
        updateOverride?.let { return it }
        return runCatchingCancellable {
            store.upsert(item)
            item
        }
    }

    override suspend fun delete(id: ProjectId): Result<Unit> {
        deleteOverride?.let { return it }
        return runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            val existing =
                store[id.value]?.takeIf { it.userId == uid }
                    ?: throw NoSuchElementException("Project $id not found or not owned by current user")
            store.upsert(existing.copy(isDeleted = true, deletedAt = clock.now()))
        }
    }

    /**
     * Applies a project document the way production does.
     *
     * The claim about the inheritance is what the write follows: a document that
     * makes no claim leaves the groups the project has, and a document that
     * claims an empty set takes them away. The fake keeps the inheritance in
     * the project itself — production keeps it in a cross-reference table — and
     * the two say the same thing, which is what makes a test written against
     * the fake a statement about production too.
     */
    override suspend fun upsert(document: ProjectDocument): Project {
        val claim = document.inheritedTagGroupIds
        val inherited = claim ?: store[document.project.id.value]?.inheritedTagGroupIds.orEmpty()
        val project = document.project.copy(inheritedTagGroupIds = inherited)
        store.upsert(project)
        return project
    }

    /**
     * Removes every project of the current profile, deleted ones included.
     *
     * The fake mirrors production: a hard delete of every row the profile owns,
     * not a sweep of the live ones. The deleted projects are exactly the rows a
     * live sweep leaves behind.
     */
    override suspend fun deleteAllForCurrentProfile(): Result<Int> =
        runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            val doomed = store.values().filter { it.userId == uid }
            doomed.forEach { store.remove(it.id.value) }
            doomed.size
        }

    // ─── SoftDeletable ───────────────────────────────────────────────────────

    override suspend fun restore(id: ProjectId): Result<Unit> {
        restoreOverride?.let { return it }
        return runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            val existing =
                store[id.value]?.takeIf { it.userId == uid }
                    ?: throw NoSuchElementException("Project $id not found or not owned by current user")
            store.upsert(existing.copy(isDeleted = false, deletedAt = null))
        }
    }

    // ─── Domain methods ─────────────────────────────────────────────────────

    /**
     * The failure the next subscription to [observeProjectsWithCounts] fails with.
     *
     * Consumed by the subscription it breaks, so the retry after it can succeed.
     * Null by default, so an existing test changes nothing.
     */
    var nextObserveCountsFailure: Throwable? = null

    /**
     * How many times [observeProjectsWithCounts] was asked for the list.
     *
     * A retry that re-observes shows up here as a second call.
     */
    var observeProjectsWithCountsCalls: Int = 0
        private set

    override fun observeProjectsWithCounts(): Flow<List<ProjectWithCountRow>> {
        observeProjectsWithCountsCalls++
        val failure = nextObserveCountsFailure
        nextObserveCountsFailure = null
        return currentUser.observeForCurrentUser { uid ->
            if (failure != null) {
                flow<List<ProjectWithCountRow>> { throw failure }
            } else {
                store.state.map { list ->
                    list.values
                        .filter { it.userId == uid && !it.isDeleted && it.closedAt == null }
                        .map { p ->
                            ProjectWithCountRow(
                                project =
                                    ProjectEntity(
                                        id = p.id.value,
                                        userId = p.userId.value,
                                        name = p.name,
                                        color = p.color,
                                        icon = p.icon?.value,
                                        description = p.description,
                                        createdAt = p.createdAt.toEpochMilliseconds(),
                                        updatedAt = p.updatedAt.toEpochMilliseconds(),
                                        isDefault = p.isDefault,
                                        dueDate = p.dueDate?.toString(),
                                        team = p.team,
                                        isDeleted = p.isDeleted,
                                        deletedAt = p.deletedAt?.toEpochMilliseconds(),
                                        parentId = p.parentId?.value,
                                        sortOrder = p.sortOrder,
                                        idempotencyKey = p.idempotencyKey,
                                        externalId = p.externalId,
                                        sync = SyncColumns(),
                                    ),
                                totalCount = 0,
                                completedCount = 0,
                            )
                        }
                }
            }
        }
    }

    /** The closed projects, most recently closed first — the mirror of the project list. */
    override fun observeClosed(): Flow<List<Project>> =
        currentUser.observeForCurrentUser { uid ->
            store.state.map { list ->
                list.values
                    .filter { it.userId == uid && !it.isDeleted && it.closedAt != null }
                    .sortedByDescending { it.closedAt }
            }
        }

    override fun observeChildrenOf(parentId: ProjectId): Flow<List<Project>> =
        currentUser.observeForCurrentUser { uid ->
            store.state.map { list ->
                list.values.filter { it.parentId == parentId && it.userId == uid && !it.isDeleted }
            }
        }

    /** Scoped to the current user, matching production's `watchByParentForUser`. */
    override fun observeByParent(parentId: ProjectId): Flow<List<Project>> =
        currentUser.observeForCurrentUser { uid ->
            store.state.map { list ->
                list.values.filter { it.parentId == parentId && it.userId == uid && !it.isDeleted }
            }
        }

    /** Scoped to the current user, matching production's `watchByIdForUser`. */
    override fun changes(id: ProjectId): Flow<Project?> =
        currentUser.observeForCurrentUser { uid ->
            store.state.map { list -> list.values.firstOrNull { it.id == id && it.userId == uid } }
        }

    override suspend fun setParent(
        id: ProjectId,
        parentId: ProjectId?,
        updatedAt: Long,
    ) {
        val uid = currentUser.scopedUserId.value
        store[id.value]
            ?.takeIf { it.userId == uid }
            ?.let { existing ->
                store.upsert(
                    existing.copy(
                        parentId = parentId,
                        updatedAt = kotlin.time.Instant.fromEpochMilliseconds(updatedAt),
                    ),
                )
            }
    }

    override suspend fun setSortOrder(
        id: ProjectId,
        sortOrder: Int,
        updatedAt: Long,
    ) {
        val uid = currentUser.scopedUserId.value
        store[id.value]
            ?.takeIf { it.userId == uid }
            ?.let { existing ->
                store.upsert(
                    existing.copy(
                        sortOrder = sortOrder,
                        updatedAt = kotlin.time.Instant.fromEpochMilliseconds(updatedAt),
                    ),
                )
            }
    }

    /** Scoped to the current user, matching production's `findByIdempotencyKeyForUser`. */
    override suspend fun findByIdempotencyKey(key: String): Project? {
        val uid = currentUser.scopedUserId.value
        return store
            .values()
            .firstOrNull { it.idempotencyKey == key && it.userId == uid }
    }

    override suspend fun close(
        id: ProjectId,
        closedAt: Long,
    ): Result<Unit> =
        runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            val existing =
                store[id.value]?.takeIf { it.userId == uid }
                    ?: error("Project $id not found or not owned by user")
            store.upsert(
                existing.copy(
                    closedAt = kotlin.time.Instant.fromEpochMilliseconds(closedAt),
                    updatedAt = kotlin.time.Instant.fromEpochMilliseconds(closedAt),
                ),
            )
        }

    override suspend fun reopen(
        id: ProjectId,
        updatedAt: Long,
    ): Result<Unit> =
        runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            val existing =
                store[id.value]?.takeIf { it.userId == uid }
                    ?: error("Project $id not found or not owned by user")
            store.upsert(
                existing.copy(
                    closedAt = null,
                    updatedAt = kotlin.time.Instant.fromEpochMilliseconds(updatedAt),
                ),
            )
        }
}

// ─── ProjectsTreeSettingsRepository ──────────────────────────────────────────

/**
 * In-memory [ProjectsTreeSettingsRepository]: the folding of the menu's project tree.
 *
 * The folding is a toggle and not a setter here too, so a fake cannot drift from
 * the contract the production repository keeps: the caller asks to fold or unfold,
 * and the state decides which it is.
 */
class FakeProjectsTreeSettingsRepository : ProjectsTreeSettingsRepository {
    private val _collapsedProjectIds = MutableStateFlow<Set<ProjectId>>(emptySet())

    override val collapsedProjectIds: Flow<Set<ProjectId>> = _collapsedProjectIds.asStateFlow()

    override suspend fun toggleCollapsed(projectId: ProjectId) {
        _collapsedProjectIds.update { collapsed ->
            if (projectId in collapsed) collapsed - projectId else collapsed + projectId
        }
    }
}

// ─── TagsRepository ──────────────────────────────────────────────────────────

class FakeTagsRepository(
    private val currentUser: ProfileAwareCurrentUser = FakeProfileAwareCurrentUser(),
    private val clock: Clock = FakeClock(),
) : com.singularity.todo.feature.tags.TagsRepository {
    private val store = InMemoryStore<com.singularity.todo.feature.tags.Tag>(keyOf = { it.id.value })

    fun seed(vararg tags: com.singularity.todo.feature.tags.Tag) = store.seed(tags.toList())

    fun add(tag: com.singularity.todo.feature.tags.Tag) = store.upsert(tag)

    fun clear() = store.clear()

    // ─── Configurable results (for failure-path tests) ────────────────────
    // Same shape as FakeTaskRepository's block, and for the same reason: a
    // caller can only be checked against a failed write if one can be produced.
    var createOverride: Result<com.singularity.todo.feature.tags.Tag>? = null
    var updateOverride: Result<com.singularity.todo.feature.tags.Tag>? = null
    var deleteOverride: Result<Unit>? = null
    var restoreOverride: Result<Unit>? = null

    // ─── GenericUserScopedRepository ──────────────────────────────────────────

    /**
     * How many times the whole table was asked for.
     *
     * A search that reads every tag to find that it matches none of them is a
     * read of the whole table — on every search, and again on every change to
     * it. The count is what a measurement of that cost is made of.
     */
    var observeAllCalls: Int = 0
        private set

    /**
     * When set, the next observation of the tag list fails with this.
     *
     * The failure has to come from the same place a real one would — inside the
     * flow, and across the same hop — so a caller is checked against a failure it
     * really receives, and the throwable it receives is the very instance a test
     * holds.
     */
    var observeAllFailure: Throwable? = null

    override fun observeAll(): Flow<List<com.singularity.todo.feature.tags.Tag>> {
        observeAllCalls++
        val failure = observeAllFailure
        observeAllFailure = null
        if (failure != null) {
            // The same hop the real observation takes: `observeForCurrentUser` opens
            // a channel, and a channel carries a *copy* of the throwable — the
            // original is the copy's cause. A failure that skipped the hop would
            // never exercise what a caller does with that copy.
            return currentUser.observeForCurrentUser {
                flow<List<com.singularity.todo.feature.tags.Tag>> { throw failure }
            }
        }
        return currentUser.observeForCurrentUser { uid ->
            store.state
                .onStart { emit(store.state.value) }
                .map { list -> list.values.filter { it.userId == uid } }
        }
    }

    /** Scoped to the current user, matching production's `watchByIdForUser`. */
    override fun observe(id: TagId): Flow<com.singularity.todo.feature.tags.Tag?> =
        currentUser.observeForCurrentUser { uid ->
            store.state.map { list -> list.values.firstOrNull { it.id == id && it.userId == uid } }
        }

    override suspend fun get(id: TagId): com.singularity.todo.feature.tags.Tag? {
        val uid = currentUser.scopedUserId.value
        return store[id.value]?.takeIf { it.userId == uid }
    }

    override suspend fun create(
        item: com.singularity.todo.feature.tags.Tag,
    ): Result<com.singularity.todo.feature.tags.Tag> {
        createOverride?.let { return it }
        return runCatchingCancellable {
            store.upsert(item)
            item
        }
    }

    override suspend fun update(
        item: com.singularity.todo.feature.tags.Tag,
    ): Result<com.singularity.todo.feature.tags.Tag> {
        updateOverride?.let { return it }
        return runCatchingCancellable {
            store.upsert(item)
            item
        }
    }

    /** Scoped to the current user, matching production's `watchByIdForUser`. */
    override fun observeTag(id: TagId): Flow<com.singularity.todo.feature.tags.Tag?> =
        currentUser.observeForCurrentUser { uid ->
            store.state.map { list -> list.values.firstOrNull { it.id == id && it.userId == uid } }
        }

    override suspend fun delete(id: TagId): Result<Unit> {
        deleteOverride?.let { return it }
        return runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            val existing =
                store[id.value]?.takeIf { it.userId == uid }
                    ?: throw NoSuchElementException("Tag $id not found or not owned by current user")
            // Previously stamped deletedAt = epoch(0) rather than "now", so the tag
            // looked trashed since 1970 — anything comparing the timestamp saw a
            // different value than production produces.
            store.upsert(existing.copy(deletedAt = clock.now()))
        }
    }

    override suspend fun restore(id: TagId): Result<Unit> {
        restoreOverride?.let { return it }
        return runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            val existing =
                store[id.value]?.takeIf { it.userId == uid && it.deletedAt != null }
                    ?: throw NoSuchElementException("Tag $id not found, not owned by current user, or not deleted")
            store.upsert(existing.copy(deletedAt = null))
        }
    }

    override suspend fun upsert(tag: com.singularity.todo.feature.tags.Tag): com.singularity.todo.feature.tags.Tag {
        store.upsert(tag)
        return tag
    }

    /**
     * Removes every tag of the current user, trashed ones included.
     *
     * The trashed ones matter: the production bulk delete does not filter them out,
     * and a fake that kept them would let a test pass where production leaks.
     */
    override suspend fun deleteAllForCurrentProfile(): Result<Int> =
        runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            val doomed =
                store.state.value.values
                    .filter { it.userId == uid }
            doomed.forEach { store.remove(it.id.value) }
            doomed.size
        }
}

// ─── AttachmentRepository ────────────────────────────────────────────────────

open class FakeAttachmentRepository(
    private val currentUser: ProfileAwareCurrentUser = FakeProfileAwareCurrentUser(),
    private val clock: Clock = FakeClock(),
) : com.singularity.todo.core.attachments.AttachmentRepository {
    private val store = InMemoryStore<com.singularity.todo.core.attachments.Attachment>(keyOf = { it.id.value })

    fun seed(vararg attachments: com.singularity.todo.core.attachments.Attachment) = store.seed(attachments.toList())

    // ─── Configurable results (for failure-path tests) ────────────────────
    var createOverride: Result<com.singularity.todo.core.attachments.Attachment>? = null
    var deleteOverride: Result<Unit>? = null
    var saveFileAttachmentOverride: Result<com.singularity.todo.core.attachments.Attachment>? = null
    var addUrlAttachmentOverride: Result<com.singularity.todo.core.attachments.Attachment>? = null

    // ─── Generic CRUD (ambient user) ─────────────────────────────────────────

    override fun observeAll(): Flow<List<com.singularity.todo.core.attachments.Attachment>> =
        currentUser.observeForCurrentUser { uid ->
            store.state.map { list -> list.values.filter { it.userId == uid && it.deletedAt == null } }
        }

    override fun observe(
        id: com.singularity.todo.core.attachments.AttachmentId,
    ): Flow<com.singularity.todo.core.attachments.Attachment?> =
        currentUser.observeForCurrentUser { uid ->
            store.state.map { list ->
                list.values.firstOrNull { it.id == id && it.userId == uid && it.deletedAt == null }
            }
        }

    override suspend fun get(
        id: com.singularity.todo.core.attachments.AttachmentId,
    ): com.singularity.todo.core.attachments.Attachment? {
        val uid = currentUser.scopedUserId.value
        return store.state.value.values
            .firstOrNull { it.id == id && it.userId == uid && it.deletedAt == null }
    }

    override suspend fun create(
        attachment: com.singularity.todo.core.attachments.Attachment,
    ): Result<com.singularity.todo.core.attachments.Attachment> {
        createOverride?.let { return it }
        return runCatchingCancellable {
            val owned = attachment.copy(userId = currentUser.scopedUserId.value)
            store.upsert(owned)
            owned
        }
    }

    override suspend fun delete(id: com.singularity.todo.core.attachments.AttachmentId): Result<Unit> {
        deleteOverride?.let { return it }
        return runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            val existing =
                store.state.value.values
                    .firstOrNull { it.id == id && it.userId == uid && it.deletedAt == null }
                    ?: throw IllegalArgumentException("Attachment $id not found or not owned by current user")
            val ts = clock.now()
            store.upsert(existing.copy(deletedAt = ts))
        }
    }

    override suspend fun restore(id: com.singularity.todo.core.attachments.AttachmentId): Result<Unit> =
        runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            val existing =
                store.state.value.values
                    .firstOrNull { it.id == id && it.userId == uid && it.deletedAt != null }
                    ?: throw IllegalArgumentException("Attachment $id not found or not owned by current user")
            store.upsert(existing.copy(deletedAt = null))
        }

    override suspend fun cleanupDeleted(olderThanMillis: Long): Result<Int> =
        runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            val doomed =
                store.state.value.values.filter { att ->
                    att.userId == uid && att.deletedAt != null &&
                        (olderThanMillis <= 0L || (att.deletedAt as Long) < olderThanMillis)
                }
            doomed.forEach { store.remove(it.id.value) }
            doomed.size
        }

    // ─── Domain methods ─────────────────────────────────────────────────────

    override fun watchByTask(taskId: TaskId): Flow<List<com.singularity.todo.core.attachments.Attachment>> =
        currentUser.observeForCurrentUser { uid ->
            store.state.map { list ->
                list.values.filter {
                    it.taskId == taskId && it.userId == uid &&
                        it.deletedAt == null
                }
            }
        }

    // ─── Domain methods (ambient user) ────────────────────────────────────

    override suspend fun saveFileAttachment(
        taskId: TaskId,
        sourcePath: String,
        mimeType: String?,
    ): Result<com.singularity.todo.core.attachments.Attachment> {
        saveFileAttachmentOverride?.let { return it }
        return runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            // `checksum` / `fileSizeBytes` stay at their defaults. Production
            // computes them from the file via the AttachmentStorage port, which
            // this fake has no access to; inventing values here would make a test
            // assert against a checksum that could never match production.
            // Exercising the checksum path needs a storage double.
            val att =
                com.singularity.todo.core.attachments.Attachment(
                    id =
                        com.singularity.todo.core.attachments.AttachmentId
                            .generate(),
                    taskId = taskId,
                    userId = uid,
                    type = com.singularity.todo.core.attachments.AttachmentType.File,
                    localPath = sourcePath,
                    mimeType = mimeType,
                    createdAt = clock.now(),
                    updatedAt = clock.now(),
                )
            store.upsert(att)
            att
        }
    }

    override suspend fun addUrlAttachment(
        taskId: TaskId,
        url: String,
        title: String?,
    ): Result<com.singularity.todo.core.attachments.Attachment> {
        addUrlAttachmentOverride?.let { return it }
        return runCatchingCancellable {
            // Production rejects malformed URLs before writing; the fake accepted
            // anything, so validation could never be exercised in a test.
            com.singularity.todo.core.attachments.AttachmentDomain
                .validateUrl(url)
                .getOrThrow()
            val uid = currentUser.scopedUserId.value
            val att =
                com.singularity.todo.core.attachments.Attachment(
                    id =
                        com.singularity.todo.core.attachments.AttachmentId
                            .generate(),
                    taskId = taskId,
                    userId = uid,
                    type = com.singularity.todo.core.attachments.AttachmentType.Url,
                    url = url,
                    title =
                        title
                            ?: "",
                    createdAt = clock.now(),
                    updatedAt = clock.now(),
                )
            store.upsert(att)
            att
        }
    }
}

// ─── NotesRepository ─────────────────────────────────────────────────────────

/**
 * The note a creation writes into the store.
 *
 * The counts describe the body that was written, the same rule the production
 * write follows. One place, so two creations cannot drift apart.
 *
 * It lives outside the fake so the fake stays within its size budget.
 */
private fun fakeNote(
    id: com.singularity.todo.feature.notes.NoteId,
    userId: UserId,
    title: String,
    bodyMarkdown: String?,
    bodyHtml: String?,
    now: kotlin.time.Instant,
    taskId: TaskId? = null,
    outgoingLinks: List<String> = emptyList(),
): com.singularity.todo.feature.notes.Note =
    com.singularity.todo.feature.notes.Note(
        id = id,
        userId = userId,
        title = title,
        bodyMarkdown = bodyMarkdown,
        bodyHtml = bodyHtml,
        kind = com.singularity.todo.feature.notes.NoteKind.Plain,
        wordCount =
            bodyMarkdown
                ?.split(Regex("\\s+"))
                ?.count { it.isNotBlank() }
                ?: 0,
        charCount =
            bodyMarkdown?.length
                ?: 0,
        taskId = taskId,
        outgoingLinks = outgoingLinks,
        createdAt = now,
        updatedAt = now,
    )

/**
 * Creates the daily note for [dateKey], or returns the existing one.
 *
 * It lives outside the fake so the fake stays within its size budget.
 */
private suspend fun fakeGetOrCreateDailyNote(
    store: InMemoryStore<com.singularity.todo.feature.notes.Note>,
    currentUser: ProfileAwareCurrentUser,
    clock: Clock,
    dateKey: String,
    projectId: com.singularity.todo.feature.projects.domain.model.ProjectId?,
    fromTemplateId: com.singularity.todo.feature.notes.NoteId?,
): Result<com.singularity.todo.feature.notes.NoteId> =
    runCatchingCancellable {
        val uid = currentUser.scopedUserId.value
        val existing =
            store.state.value.values.firstOrNull {
                it.userId == uid && it.kind == com.singularity.todo.feature.notes.NoteKind.Daily &&
                    it.title == dateKey &&
                    it.projectId == projectId && it.deletedAt == null
            }
        if (existing != null) return@runCatchingCancellable existing.id
        val now = clock.now()
        val newId =
            com.singularity.todo.feature.notes
                .NoteId(
                    com.singularity.todo.core.ids
                        .nextId(),
                )
        val template =
            fromTemplateId?.let {
                store.state.value.values
                    .firstOrNull { n -> n.id == it && n.userId == uid }
            }
        val note =
            com.singularity.todo.feature.notes.Note(
                id = newId,
                userId = uid,
                title = dateKey,
                bodyMarkdown = template?.bodyMarkdown,
                bodyHtml = template?.bodyHtml,
                kind = com.singularity.todo.feature.notes.NoteKind.Daily,
                projectId = projectId,
                color = template?.color,
                wordCount =
                    template
                        ?.bodyMarkdown
                        ?.split(Regex("\\s+"))
                        ?.count { it.isNotBlank() }
                        ?: 0,
                charCount =
                    template?.bodyMarkdown?.length
                        ?: 0,
                createdAt = now,
                updatedAt = now,
            )
        store.upsert(note)
        newId
    }

open class FakeNotesRepository(
    private val currentUser: ProfileAwareCurrentUser = FakeProfileAwareCurrentUser(),
    private val clock: Clock = FakeClock(),
    /**
     * Which project a task belongs to.
     *
     * The fake's stand-in for the join the store runs — `notes.task_id →
     * tasks.project_id` — so a test that wants the notes of a project's tasks
     * says which project its tasks are in.
     */
    private val projectOfTask: (TaskId) -> com.singularity.todo.feature.projects.domain.model.ProjectId? = { null },
) : com.singularity.todo.feature.notes.domain.port.NotesRepository {
    /** Exposes raw store map for tests that need direct map access. */
    val notes: Map<String, com.singularity.todo.feature.notes.Note> get() = store.state.value
    private val store = InMemoryStore<com.singularity.todo.feature.notes.Note>(keyOf = { it.id.value })

    fun seed(note: com.singularity.todo.feature.notes.Note) = store.upsert(note)

    fun add(note: com.singularity.todo.feature.notes.Note) = store.upsert(note)

    fun clear() = store.clear()

    fun clearCallHistory() {
        createOverride = null
        updateOverride = null
        deleteOverride = null
        restoreOverride = null
        createWithContentOverride = null
        createNoteWithTitleOverride = null
        updateContentOverride = null
        archiveOverride = null
        unarchiveOverride = null
        setPinnedOverride = null
        setColorOverride = null
        setSortOrderOverride = null
        setOutgoingLinksOverride = null
    }

    // ─── Configurable results (for failure-path tests) ────────────────────
    var createOverride: Result<com.singularity.todo.feature.notes.Note>? = null
    var updateOverride: Result<com.singularity.todo.feature.notes.Note>? = null
    var deleteOverride: Result<Unit>? = null
    var restoreOverride: Result<Unit>? = null
    var createWithContentOverride: Result<com.singularity.todo.feature.notes.NoteId>? = null
    var createNoteWithTitleOverride: Result<com.singularity.todo.feature.notes.NoteId>? = null
    var updateContentOverride: Result<Unit>? = null

    /**
     * How long [updateContent] suspends before it stores anything.
     *
     * A write that takes time is the window in which the user can still type — and
     * the editor has to notice that the text it is about to leave behind changed
     * while the write was in flight (#2724).
     */
    var updateContentDelayMs: Long = 0L

    var archiveOverride: Result<Unit>? = null
    var unarchiveOverride: Result<Unit>? = null
    var setPinnedOverride: Result<Unit>? = null
    var setColorOverride: Result<Unit>? = null
    var setSortOrderOverride: Result<Unit>? = null
    var setOutgoingLinksOverride: Result<Unit>? = null

    // ─── GenericUserScopedRepository ──────────────────────────────────────────

    /**
     * How many times the whole table was asked for.
     *
     * A search that reads every note to find that it matches none of them is a
     * read of the whole table — on every search, and again on every change to
     * it. The count is what a measurement of that cost is made of.
     */
    var observeAllCalls: Int = 0
        private set

    override fun observeAll(): Flow<List<com.singularity.todo.feature.notes.Note>> {
        observeAllCalls++
        return currentUser.observeForCurrentUser { uid ->
            store.state.map { list ->
                list.values.filter { it.userId == uid && it.archivedAt == null && it.deletedAt == null }
            }
        }
    }

    override fun observe(
        id: com.singularity.todo.feature.notes.NoteId,
    ): Flow<com.singularity.todo.feature.notes.Note?> =
        currentUser.observeForCurrentUser { uid ->
            store.state.map { list -> list.values.firstOrNull { it.id == id && it.userId == uid } }
        }

    override suspend fun get(id: com.singularity.todo.feature.notes.NoteId): com.singularity.todo.feature.notes.Note? {
        val uid = currentUser.scopedUserId.value
        return store.state.value.values
            .firstOrNull { it.id == id && it.userId == uid }
    }

    override suspend fun create(
        item: com.singularity.todo.feature.notes.Note,
    ): Result<com.singularity.todo.feature.notes.Note> {
        createOverride?.let { return it }
        return runCatchingCancellable {
            // The same invariant the production write states: a note hangs on a project
            // or on a task, never on both.
            require(item.projectId == null || item.taskId == null) {
                "A note attaches to a project or to a task, not to both"
            }
            store.upsert(item)
            item
        }
    }

    override suspend fun update(
        item: com.singularity.todo.feature.notes.Note,
    ): Result<com.singularity.todo.feature.notes.Note> {
        updateOverride?.let { return it }
        return runCatchingCancellable {
            store.upsert(item)
            item
        }
    }

    override suspend fun upsert(
        note: com.singularity.todo.feature.notes.Note,
    ): com.singularity.todo.feature.notes.Note =
        run {
            store.upsert(note)
            note
        }

    override suspend fun delete(id: com.singularity.todo.feature.notes.NoteId): Result<Unit> {
        deleteOverride?.let { return it }
        return runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            val existing =
                store[id.value]?.takeIf { it.userId == uid }
                    ?: throw NoSuchElementException("Note $id not found or not owned by current user")
            store.upsert(existing.copy(deletedAt = clock.now()))
        }
    }

    /**
     * Removes every note of the current profile, deleted and archived ones
     * included.
     *
     * The fake mirrors production: a hard delete of every row the profile owns,
     * not a sweep of the live ones. The deleted and archived notes are exactly
     * the rows a live sweep leaves behind.
     */
    override suspend fun deleteAllForCurrentProfile(): Result<Int> =
        runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            val doomed = store.values().filter { it.userId == uid }
            doomed.forEach { store.remove(it.id.value) }
            doomed.size
        }

    // ─── SoftDeletable ─────────────────────────────────────────────────────

    // ─── SoftDeletable ─────────────────────────────────────────────────────

    override suspend fun restore(id: com.singularity.todo.feature.notes.NoteId): Result<Unit> {
        restoreOverride?.let { return it }
        return runCatchingCancellable {
            store[id.value]?.let { existing ->
                store.upsert(existing.copy(deletedAt = null))
            }
        }
    }

    // ─── Domain methods ─────────────────────────────────────────────────────

    override fun watchPinned(): Flow<List<com.singularity.todo.feature.notes.Note>> =
        currentUser.observeForCurrentUser { uid ->
            store.state.map { list ->
                list.values.filter {
                    it.userId == uid && it.isPinned && it.archivedAt == null && it.deletedAt == null
                }
            }
        }

    override fun watchArchived(): Flow<List<com.singularity.todo.feature.notes.Note>> =
        currentUser.observeForCurrentUser { uid ->
            store.state.map { list ->
                list.values.filter { it.userId == uid && it.archivedAt != null && it.deletedAt == null }
            }
        }

    override fun watchRootNotes(): Flow<List<com.singularity.todo.feature.notes.Note>> =
        currentUser.observeForCurrentUser { uid ->
            store.state.map { list ->
                list.values.filter {
                    it.userId == uid && it.parentNoteId == null && !it.isFolder && it.archivedAt == null &&
                        it.deletedAt == null
                }
            }
        }

    /**
     * The notes that carry the text, in the mode the caller states (F6, F8).
     *
     * Title only, as production searches it: the note is searched by its
     * title (F3), and the production path is the index in the word mode and
     * the rows in the contains mode. The fake used to match body text as
     * well, so a test seeded with body content found a note here that
     * production never returns. The fake is the test double, not a better
     * spec — whether note search *should* cover bodies is a product question.
     *
     * The mode is applied with the rule the production code applies, so that
     * the double and the production answer the same question about the same
     * text.
     */
    override fun search(
        query: String,
        mode: SearchMode,
    ): Flow<List<com.singularity.todo.feature.notes.Note>> =
        currentUser.observeForCurrentUser { uid ->
            store.state.map { list ->
                list.values
                    .filter { note ->
                        note.userId == uid && note.archivedAt == null && note.deletedAt == null &&
                            mode.matches(note, query)
                    }.sortedByDescending { note -> note.updatedAt }
            }
        }

    override suspend fun createWithContent(
        id: com.singularity.todo.feature.notes.NoteId,
        title: String,
        bodyMarkdown: String,
        bodyHtml: String,
    ): Result<com.singularity.todo.feature.notes.NoteId> {
        createWithContentOverride?.let { return it }
        return runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            val now = clock.now()
            store.upsert(fakeNote(id, uid, title, bodyMarkdown, bodyHtml, now))
            id
        }
    }

    override suspend fun createNoteWithTitle(title: String): Result<com.singularity.todo.feature.notes.NoteId> {
        createNoteWithTitleOverride?.let { return it }
        return runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            val id =
                com.singularity.todo.feature.notes
                    .NoteId(
                        com.singularity.todo.core.ids
                            .nextId(),
                    )
            val now = clock.now()
            store.upsert(fakeNote(id, uid, title, null, null, now))
            id
        }
    }

    override suspend fun updateContentIfVersion(
        id: com.singularity.todo.feature.notes.NoteId,
        title: String,
        bodyMarkdown: String?,
        bodyHtml: String?,
        expectedUpdatedAt: Long,
    ): Result<Int> =
        runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            val existing =
                store.state.value[id.value]?.takeIf { it.userId == uid }
                    ?: return@runCatchingCancellable 0
            // The production statement matches on the version; the fake does the same
            // comparison the SQL does, so a stale write is visible here too.
            if (existing.updatedAt.toEpochMilliseconds() != expectedUpdatedAt) {
                return@runCatchingCancellable 0
            }
            // Strictly newer, the same rule the production write follows.
            val now = clock.now().toEpochMilliseconds()
            store.upsert(
                existing.copy(
                    title = title,
                    bodyMarkdown = bodyMarkdown,
                    bodyHtml = bodyHtml,
                    updatedAt =
                        kotlin.time.Instant.fromEpochMilliseconds(
                            maxOf(now, expectedUpdatedAt + 1),
                        ),
                ),
            )
            1
        }

    override suspend fun updateContent(
        id: com.singularity.todo.feature.notes.NoteId,
        title: String,
        bodyMarkdown: String,
        bodyHtml: String,
    ): Result<Unit> {
        updateContentOverride?.let { return it }
        return runCatchingCancellable {
            if (updateContentDelayMs > 0L) {
                delay(updateContentDelayMs)
            }
            store[id.value]?.let { existing ->
                store.upsert(
                    existing.copy(
                        title = title,
                        bodyMarkdown = bodyMarkdown,
                        bodyHtml = bodyHtml,
                        wordCount =
                            bodyMarkdown
                                .split(Regex("\\s+"))
                                .count { it.isNotBlank() },
                        charCount = bodyMarkdown.length,
                        updatedAt = clock.now(),
                    ),
                )
            }
        }
    }

    override suspend fun archive(id: com.singularity.todo.feature.notes.NoteId): Result<Unit> {
        archiveOverride?.let { return it }
        return runCatchingCancellable {
            store[id.value]?.let { existing ->
                store.upsert(existing.copy(archivedAt = clock.now()))
            }
        }
    }

    override suspend fun unarchive(id: com.singularity.todo.feature.notes.NoteId): Result<Unit> {
        unarchiveOverride?.let { return it }
        return runCatchingCancellable {
            store[id.value]?.let { existing ->
                store.upsert(existing.copy(archivedAt = null))
            }
        }
    }

    override suspend fun setPinned(
        id: com.singularity.todo.feature.notes.NoteId,
        pinned: Boolean,
    ): Result<Unit> {
        setPinnedOverride?.let { return it }
        return runCatchingCancellable {
            store[id.value]?.let { existing ->
                store.upsert(existing.copy(isPinned = pinned, pinnedAt = if (pinned) clock.now() else null))
            }
        }
    }

    override suspend fun setColor(
        id: com.singularity.todo.feature.notes.NoteId,
        color: com.singularity.todo.feature.notes.NoteColor?,
    ): Result<Unit> {
        setColorOverride?.let { return it }
        return runCatchingCancellable {
            store[id.value]?.let { existing ->
                store.upsert(existing.copy(color = color))
            }
        }
    }

    override suspend fun setSortOrder(
        id: com.singularity.todo.feature.notes.NoteId,
        sortOrder: Int,
    ): Result<Unit> {
        setSortOrderOverride?.let { return it }
        return runCatchingCancellable {
            store[id.value]?.let { existing ->
                store.upsert(existing.copy(sortOrder = sortOrder))
            }
        }
    }

    override suspend fun setOutgoingLinks(
        id: com.singularity.todo.feature.notes.NoteId,
        links: List<String>,
    ): Result<Unit> {
        setOutgoingLinksOverride?.let { return it }
        return runCatchingCancellable {
            store[id.value]?.let { existing ->
                store.upsert(existing.copy(outgoingLinks = links))
            }
        }
    }

    /**
     * The content and the links, in one write — as the production write does it.
     *
     * The fake models the **transaction**: the links write failing rolls the content
     * write back, so a failed write stores nothing. That is the property the
     * production write has, and the reason the note editor's writer may read a failed
     * write as "nothing was stored" (#2724). A fake that stored the content and only
     * then failed the links would model the two-write shape this fake replaced.
     */
    override suspend fun updateContentAndLinks(
        id: com.singularity.todo.feature.notes.NoteId,
        title: String,
        bodyMarkdown: String,
        bodyHtml: String,
        outgoingLinks: List<String>,
    ): Result<Unit> {
        // The links write fails first: the transaction rolls back, and nothing lands.
        setOutgoingLinksOverride?.exceptionOrNull()?.let { return Result.failure(it) }
        updateContentOverride?.exceptionOrNull()?.let { return Result.failure(it) }
        return runCatchingCancellable {
            if (updateContentDelayMs > 0L) {
                delay(updateContentDelayMs)
            }
            store[id.value]?.let { existing ->
                store.upsert(
                    existing.copy(
                        title = title,
                        bodyMarkdown = bodyMarkdown,
                        bodyHtml = bodyHtml,
                        outgoingLinks = outgoingLinks,
                        wordCount =
                            bodyMarkdown
                                .split(Regex("\\s+"))
                                .count { it.isNotBlank() },
                        charCount = bodyMarkdown.length,
                        updatedAt = clock.now(),
                    ),
                )
            }
        }
    }

    /**
     * The creation of a note with its content and its links, in one write.
     *
     * The links are part of the row, so there is nothing that can fail between the
     * two: the fake models the production write, where the links travel with the row.
     */
    override suspend fun createWithContentAndLinks(
        id: com.singularity.todo.feature.notes.NoteId,
        title: String,
        bodyMarkdown: String,
        bodyHtml: String,
        outgoingLinks: List<String>,
        taskId: com.singularity.todo.feature.tasks.domain.model.TaskId?,
    ): Result<Unit> {
        createWithContentOverride?.exceptionOrNull()?.let { return Result.failure(it) }
        setOutgoingLinksOverride?.exceptionOrNull()?.let { return Result.failure(it) }
        updateContentOverride?.exceptionOrNull()?.let { return Result.failure(it) }
        return runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            val now = clock.now()
            store.upsert(
                fakeNote(id, uid, title, bodyMarkdown, bodyHtml, now, taskId, outgoingLinks),
            )
        }
    }

    // ─── Templates and daily notes ────────────────────────────────────────────────

    override fun watchTemplates(): Flow<List<com.singularity.todo.feature.notes.Note>> =
        currentUser.observeForCurrentUser { uid ->
            store.state.map { list ->
                list.values.filter {
                    it.userId == uid && it.kind == com.singularity.todo.feature.notes.NoteKind.Template &&
                        it.deletedAt == null
                }
            }
        }

    override fun watchDailyNotesInRange(
        from: String,
        to: String,
    ): Flow<List<com.singularity.todo.feature.notes.Note>> =
        currentUser.observeForCurrentUser { uid ->
            store.state.map { list ->
                list.values.filter {
                    it.userId == uid && it.kind == com.singularity.todo.feature.notes.NoteKind.Daily &&
                        it.deletedAt == null &&
                        it.title >= from &&
                        it.title <= to
                }
            }
        }

    override suspend fun getDailyNote(
        dateKey: String,
        projectId: com.singularity.todo.feature.projects.domain.model.ProjectId?,
    ): com.singularity.todo.feature.notes.Note? {
        val uid = currentUser.scopedUserId.value
        return store.state.value.values.firstOrNull {
            it.userId == uid && it.kind == com.singularity.todo.feature.notes.NoteKind.Daily && it.title == dateKey &&
                it.projectId == projectId && it.deletedAt == null
        }
    }

    override suspend fun createFromTemplate(
        templateId: com.singularity.todo.feature.notes.NoteId,
        targetTitle: String,
        targetDateKey: String?,
    ): Result<com.singularity.todo.feature.notes.NoteId> =
        runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            val template =
                store.state.value.values
                    .firstOrNull { it.id == templateId && it.userId == uid }
                    ?: throw IllegalArgumentException("Template not found: $templateId")
            val newId =
                com.singularity.todo.feature.notes
                    .NoteId(
                        com.singularity.todo.core.ids
                            .nextId(),
                    )
            val now = clock.now()
            val finalTitle =
                targetDateKey?.let { "$it — $targetTitle" }
                    ?: targetTitle
            val note =
                template.copy(
                    id = newId,
                    title = finalTitle,
                    bodyMarkdown = template.bodyMarkdown,
                    bodyHtml = template.bodyHtml,
                    kind =
                        if (targetDateKey != null) {
                            com.singularity.todo.feature.notes.NoteKind.Daily
                        } else {
                            com.singularity.todo.feature.notes.NoteKind.Plain
                        },
                    color = template.color,
                    wordCount =
                        template.bodyMarkdown
                            ?.split(Regex("\\s+"))
                            ?.count { it.isNotBlank() }
                            ?: 0,
                    charCount =
                        template.bodyMarkdown?.length
                            ?: 0,
                    createdAt = now,
                    updatedAt = now,
                )
            store.upsert(note)
            newId
        }

    override suspend fun saveAsTemplate(id: com.singularity.todo.feature.notes.NoteId): Result<Unit> =
        runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            val existing =
                store[id.value]?.takeIf { it.userId == uid }
                    ?: throw NoSuchElementException("Note $id not found or not owned by current user")
            store.upsert(existing.copy(kind = com.singularity.todo.feature.notes.NoteKind.Template))
        }

    override suspend fun getOrCreateDailyNote(
        dateKey: String,
        projectId: com.singularity.todo.feature.projects.domain.model.ProjectId?,
        fromTemplateId: com.singularity.todo.feature.notes.NoteId?,
    ): Result<com.singularity.todo.feature.notes.NoteId> =
        fakeGetOrCreateDailyNote(store, currentUser, clock, dateKey, projectId, fromTemplateId)

    // ─── Task-logbook ───────────────────────────────────────────────────────────────

    override fun watchForTask(taskId: TaskId): Flow<List<com.singularity.todo.feature.notes.Note>> =
        currentUser.observeForCurrentUser { uid ->
            store.state.map { list ->
                list.values.filter {
                    it.taskId == taskId && it.userId == uid && it.deletedAt == null
                }
            }
        }

    /**
     * How many times the notes of a project were asked for.
     *
     * The project form exists so that a caller does not read the notes of a project
     * one task at a time; this count is what a test asserts that with.
     */
    var watchForProjectCalls: Int = 0
        private set

    /** How many times the notes of a project were counted. */
    var countForProjectCalls: Int = 0
        private set

    override fun watchForProject(
        projectId: com.singularity.todo.feature.projects.domain.model.ProjectId,
        limit: Int,
    ): Flow<List<com.singularity.todo.feature.notes.Note>> {
        watchForProjectCalls++
        return currentUser.observeForCurrentUser { uid ->
            store.state.map { list ->
                list.values
                    .filter { it.userId == uid && it.deletedAt == null && it.belongsTo(projectId) }
                    .sortedWith(noteOrder)
                    .take(limit)
            }
        }
    }

    override suspend fun countForProject(projectId: com.singularity.todo.feature.projects.domain.model.ProjectId): Int {
        countForProjectCalls++
        val uid = currentUser.scopedUserId.value
        return store.state.value.values
            .count { it.userId == uid && it.deletedAt == null && it.belongsTo(projectId) }
    }

    /**
     * The notes attached directly to a project — `notes.project_id`, not the join
     * through the project's tasks that [watchForProject] runs.
     */
    override fun watchPlainAttachedToTask(
        taskId: TaskId,
        limit: Int,
    ): Flow<List<com.singularity.todo.feature.notes.Note>> =
        currentUser.observeForCurrentUser { uid ->
            store.state.map { list ->
                list.values
                    .filter {
                        it.taskId == taskId && it.userId == uid && it.deletedAt == null &&
                            it.archivedAt == null &&
                            it.kind == com.singularity.todo.feature.notes.NoteKind.Plain && !it.isFolder
                    }.sortedWith(noteOrder)
                    .take(limit)
            }
        }

    override fun watchAttachedToProject(
        projectId: com.singularity.todo.feature.projects.domain.model.ProjectId,
        limit: Int,
    ): Flow<List<com.singularity.todo.feature.notes.Note>> =
        currentUser.observeForCurrentUser { uid ->
            store.state.map { list ->
                list.values
                    .filter {
                        it.userId == uid && it.deletedAt == null && it.archivedAt == null &&
                            it.projectId == projectId &&
                            it.kind == com.singularity.todo.feature.notes.NoteKind.Plain && !it.isFolder
                    }.sortedWith(noteOrder)
                    .take(limit)
            }
        }

    /** The Knowledge-article reads, split out of the class to keep it within its size budget. */
    private val knowledgeArticles = FakeKnowledgeArticles(store, currentUser)

    /**
     * The Knowledge articles attached directly to a project — plain, non-folder notes
     * carrying the `## Sources` section, classified before the page is cut.
     */
    override fun watchKnowledgeArticlesForProject(
        projectId: com.singularity.todo.feature.projects.domain.model.ProjectId,
        limit: Int,
    ): Flow<List<com.singularity.todo.feature.notes.Note>> = knowledgeArticles.observeForProject(projectId, limit)

    /** The Knowledge articles attached directly to a task. */
    override fun watchKnowledgeArticlesForTask(
        taskId: TaskId,
        limit: Int,
    ): Flow<List<com.singularity.todo.feature.notes.Note>> = knowledgeArticles.observeForTask(taskId, limit)

    /** Whether the note hangs on a task of [projectId] — the fake's stand-in for the join. */
    private fun com.singularity.todo.feature.notes.Note.belongsTo(
        projectId: com.singularity.todo.feature.projects.domain.model.ProjectId,
    ): Boolean {
        val taskId = taskId ?: return false
        return projectOfTask(taskId) == projectId
    }

    override suspend fun createForTask(
        id: com.singularity.todo.feature.notes.NoteId,
        taskId: TaskId,
        title: String,
        bodyMarkdown: String?,
        bodyHtml: String?,
    ): Result<com.singularity.todo.feature.notes.NoteId> =
        runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            val now = clock.now()
            store.upsert(fakeNote(id, uid, title, bodyMarkdown, bodyHtml, now, taskId))
            id
        }
}

// ─── ProfileRepository ──────────────────────────────────────────────────────────

/**
 * In-memory [ProfileRepository] for tests.
 * Provides a default "Personal" profile so the app works without a real DataStore.
 */
class FakeProfileRepository : ProfileRepository {
    private val _profiles =
        MutableStateFlow(
            listOf(
                Profile(
                    id = ProfileId.default,
                    name = "Personal",
                    emoji = "🏠",
                    colorIdx = 0,
                    isDefault = true,
                    createdAt = kotlin.time.Instant.fromEpochMilliseconds(0),
                    updatedAt = kotlin.time.Instant.fromEpochMilliseconds(0),
                ),
            ),
        )

    private val _activeProfileId = MutableStateFlow(ProfileId.default)

    /**
     * Switches the active profile.
     *
     * Without it, every test using this fake is stuck on [ProfileId.default] — and a
     * fake that cannot change the one thing it models makes its user a test invisible
     * rather than failing.
     */
    fun setActiveProfile(id: ProfileId) {
        _activeProfileId.value = id
    }

    // ─── GenericUserScopedRepository ──────────────────────────────────────────

    override fun observeAll(): Flow<List<Profile>> = _profiles

    override fun observe(id: ProfileId): Flow<Profile?> =
        _profiles.map { list ->
            list.find { it.id == id }
        }

    override suspend fun get(id: ProfileId): Profile? = _profiles.value.find { it.id == id }

    override suspend fun create(item: Profile): Result<Profile> =
        runCatchingCancellable {
            _profiles.value += item
            item
        }

    override suspend fun update(item: Profile): Result<Profile> =
        runCatchingCancellable {
            _profiles.value = _profiles.value.map { if (it.id == item.id) item else it }
            item
        }

    override suspend fun delete(id: ProfileId): Result<Unit> {
        if (_profiles.value.size <= 1) {
            return Result.failure(IllegalStateException("Cannot delete the last remaining profile"))
        }
        _profiles.value = _profiles.value.filter { it.id != id }
        if (_activeProfileId.value == id) {
            _activeProfileId.value = _profiles.value.first().id
        }
        return Result.success(Unit)
    }

    // ─── Profile-specific observers ────────────────────────────────────────────

    override fun activeProfile(): Flow<Profile> =
        _activeProfileId.map { id ->
            _profiles.value.find { it.id == id }
                ?: _profiles.value.first()
        }

    override val activeProfileId: StateFlow<ProfileId> = _activeProfileId

    // ─── Domain methods ───────────────────────────────────────────────────────

    /**
     * Makes [switchTo] fail.
     *
     * Without this hook a fake profile repository can only ever succeed, so a caller
     * that reports "switched" regardless cannot be checked against a failed switch —
     * and a fake that always succeeds is exactly the fake that hid this.
     */
    var switchToFailure: Throwable? = null

    override suspend fun switchTo(id: ProfileId): Result<Unit> {
        switchToFailure?.let { return Result.failure(it) }
        return runCatchingCancellable {
            _activeProfileId.value = id
        }
    }

    override suspend fun findByName(name: String): Profile? =
        _profiles.value.find { it.name.equals(name, ignoreCase = true) }

    override suspend fun ensureDefaults(extraProfiles: List<Triple<String, String, Int>>) {
        // In-memory fake: just append any missing extras; default already present
        // by the initial value of [_profiles].
        for ((name, emoji, colorIdx) in extraProfiles) {
            if (_profiles.value.any { it.name == name }) continue
            _profiles.value +=
                Profile(
                    id = ProfileId.generate(),
                    name = name,
                    emoji = emoji,
                    colorIdx = colorIdx,
                    isDefault = false,
                    createdAt = kotlin.time.Instant.fromEpochMilliseconds(System.currentTimeMillis()),
                    updatedAt = kotlin.time.Instant.fromEpochMilliseconds(System.currentTimeMillis()),
                )
        }
    }
}

/**
 * Builds a [ProfileAwareCurrentUser] from a [FakeAuthRepository] + [FakeProfileRepository].
 *
 * Use [initialUserId] to set the starting user ID — useful in tests where
 * `scopedUserId.value` would otherwise be `UserId.anonymous` before the combine
 * produces its first emission.
 *
 * @param initialUserId Starting user ID for the fake session.
 * @param profileRepository Fake profile repository.
 * @param dispatcher CoroutineDispatcher for the internal scope. Pass
 *   `StandardTestDispatcher(testScheduler)` in tests so `advanceUntilIdle()` drives
 *   all collectors. Defaults to [Dispatchers.Default].
 */
fun FakeProfileAwareCurrentUser(
    initialUserId: UserId = TestUsers.DEFAULT,
    profileRepository: ProfileRepository = FakeProfileRepository(),
    dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Unconfined,
): ProfileAwareCurrentUser {
    val scope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + dispatcher)
    return fakeProfileAwareCurrentUserImpl(
        authRepository = FakeAuthRepository(Session.Anonymous(initialUserId)),
        profileRepository = profileRepository,
        scope = scope,
    )
}

/**
 * Overload that accepts an existing [AuthRepository] — for call sites that already
 * have a [FakeAuthRepository] instance configured.
 *
 * Returns a [ProfileAwareCurrentUser] subclass. The `scopedUserId` is set directly
 * to `currentUser.userId` (bypassing the `combine(profileRepository.activeProfileId)`
 * step). This avoids the synchronous double-emission problem that `combine` produces
 * when both upstreams are already seeded with values: `combine` emits once per
 * upstream change, but its first emission can be lost if `stateIn` subscribes
 * before all upstreams have emitted. Using `currentUser.userId` directly is
 * correct for all test scenarios that exercise auth-session-driven user switches.
 *
 * @param dispatcher CoroutineDispatcher for the internal scope. Pass
 *   `StandardTestDispatcher(testScheduler)` in tests so `advanceUntilIdle()` drives
 *   all collectors. Defaults to [Dispatchers.Default].
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
fun FakeProfileAwareCurrentUser(
    authRepository: AuthRepository,
    profileRepository: ProfileRepository = FakeProfileRepository(),
    dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Unconfined,
): ProfileAwareCurrentUser {
    val scope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + dispatcher)
    return fakeProfileAwareCurrentUserImpl(authRepository, profileRepository, scope)
}

/**
 * Backward-compatible overload that accepts a pre-built [CoroutineScope].
 * Prefer [FakeProfileAwareCurrentUser] with a [dispatcher] parameter in new tests —
 * this overload exists only for call sites that pass `backgroundScope`.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
fun FakeProfileAwareCurrentUser(
    authRepository: AuthRepository,
    profileRepository: ProfileRepository = FakeProfileRepository(),
    scope: CoroutineScope,
): ProfileAwareCurrentUser = fakeProfileAwareCurrentUserImpl(authRepository, profileRepository, scope)

/**
 * Internal factory — shared logic for all [FakeProfileAwareCurrentUser] overloads.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
private fun fakeProfileAwareCurrentUserImpl(
    authRepository: AuthRepository,
    profileRepository: ProfileRepository,
    scope: CoroutineScope,
): ProfileAwareCurrentUser {
    val currentUser = CurrentUser(authRepository, scope)

    val initialUid = (
        authRepository.currentSession.value.let {
            when (it) {
                is Session.SignedIn -> it.userId
                is Session.Anonymous -> it.userId
                else -> UserId.anonymous
            }
        }
    )

    // Build scopedUserId from session changes via plain collect. The collector
    // is launched on the provided [scope] so when the test passes `backgroundScope`,
    // `advanceUntilIdle()` drives it via the TestDispatcher. UNDISPATCHED so the
    // collector subscribes to session synchronously (avoiding the TestDispatcher's
    // "schedule and return" semantics for the initial subscription).
    val fakeScopedUserId = MutableStateFlow(initialUid)
    scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
        authRepository.currentSession.collect { session ->
            fakeScopedUserId.value = extractUserId(session)
        }
    }

    return object : ProfileAwareCurrentUser(currentUser, profileRepository, scope) {
        override val scopedUserId: StateFlow<UserId> = fakeScopedUserId.asStateFlow()
    }
}

private fun extractUserId(session: Session): UserId =
    when (session) {
        is Session.SignedIn -> session.userId
        is Session.Anonymous -> session.userId
        else -> UserId.anonymous
    }

// ─── SavedAgendaViewsRepository ────────────────────────────────────────────────

/**
 * Fake [SavedAgendaViewsRepository] backed by a reactive [MutableStateFlow].
 * Unlike the production [SavedAgendaViewsRepositoryImpl], this implementation
 * replays the current state on every subscription — suitable for unit tests.
 */
class FakeSavedAgendaViewsRepository(
    private val currentUser: ProfileAwareCurrentUser = FakeProfileAwareCurrentUser(),
    private val clock: Clock = FakeClock(),
) : SavedAgendaViewsRepository {
    private val store = MutableStateFlow<Map<SavedAgendaViewKey, SavedAgendaView>>(emptyMap())

    /**
     * How many times [upsert] was called.
     *
     * A map-backed fake cannot tell "one write" from "the same write twice" —
     * the second upsert overwrites the first and the assertion passes either
     * way. The double-save guard is precisely about a duplicate write, so the
     * count is the only observable that can pin it.
     */
    var upsertCount: Int = 0
        private set

    /**
     * Optional gate held open across [upsert], so a test can keep a save
     * in flight while it drives further intents. Null = write straight through.
     */
    var upsertGate: (suspend () -> Unit)? = null

    // ─── GenericUserScopedRepository ──────────────────────────────────────────

    override suspend fun currentUserId(): String = currentUser.scopedUserId.value.value

    override suspend fun duplicateForProfile(
        view: SavedAgendaView,
        targetUserId: String,
    ): Result<SavedAgendaView> =
        runCatchingCancellable {
            val now = clock.now()
            val copy =
                view.copy(
                    id = SavedAgendaViewId.generate(),
                    userId = UserId(targetUserId),
                    createdAt = now,
                    updatedAt = now,
                )
            store.update { map -> map + (SavedAgendaViewKey.of(targetUserId, copy.id.raw) to copy) }
            copy
        }

    override fun observeAll(): Flow<List<SavedAgendaView>> =
        currentUser.observeForCurrentUser { uid ->
            store.map { map ->
                map.values
                    .filter { it.userId == uid }
                    .sortedBy { it.name }
            }
        }

    override fun observe(id: SavedAgendaViewId): Flow<SavedAgendaView?> =
        currentUser.observeForCurrentUser { uid ->
            store.map { map -> map[SavedAgendaViewKey.of(uid.value, id.raw)] }
        }

    override suspend fun get(id: SavedAgendaViewId): SavedAgendaView? {
        val uid = currentUser.scopedUserId.value
        return store.value[SavedAgendaViewKey.of(uid.value, id.raw)]
    }

    override suspend fun create(item: SavedAgendaView): Result<SavedAgendaView> = upsert(item)

    override suspend fun update(item: SavedAgendaView): Result<SavedAgendaView> = upsert(item)

    override suspend fun upsert(view: SavedAgendaView): Result<SavedAgendaView> =
        runCatchingCancellable {
            upsertGate?.invoke()
            upsertCount++
            store.update { map -> map + (SavedAgendaViewKey.of(view.userId.value, view.id.raw) to view) }
            view
        }

    override suspend fun delete(id: SavedAgendaViewId): Result<Unit> =
        runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            store.update { map -> map - SavedAgendaViewKey.of(uid.value, id.raw) }
        }

    /**
     * Removes every saved view of the current profile.
     *
     * The scope is the current profile's scoped user id, so another profile's
     * views are left alone — the same isolation production's `user_id` predicate
     * gives.
     */
    override suspend fun deleteAllForCurrentProfile(): Result<Int> =
        runCatchingCancellable {
            val uid = currentUser.scopedUserId.value.value
            val doomed = store.value.values.filter { it.userId.value == uid }
            store.update { map -> map.filterValues { it.userId.value != uid } }
            doomed.size
        }

    /** Synchronous upsert for tests. */
    fun upsertSync(view: SavedAgendaView) {
        store.update { map -> map + (SavedAgendaViewKey.of(view.userId.value, view.id.raw) to view) }
    }

    /** Get a view by raw ID string for tests. */
    fun getById(id: String): SavedAgendaView? = store.value.values.find { it.id.raw == id }

    /** Get all views for tests. */
    fun getAll(): List<SavedAgendaView> = store.value.values.toList()

    /** Clear all views for test isolation. */
    fun clear() {
        store.value = emptyMap()
        upsertCount = 0
        upsertGate = null
    }
}

/**
 * No-op [FileRevealer] for tests.
 *
 * Reports `true`, like [FakeFileSharePort]: a fake that returned `false` would
 * put every settings test that opens the folder onto the failure branch, and the
 * point of this class is to stand in for a file manager that opened.
 */
class FakeFileRevealer : FileRevealer {
    override suspend fun revealAttachmentsFolder(folderPath: String): Boolean = true

    override fun attachmentsBasePath(): String = "/fake/attachments"
}

/**
 * No-op [FileSharePort] for tests.
 */
class FakeFileSharePort : FileSharePort {
    override fun shareFile(
        filePath: String,
        mimeType: String,
    ): Boolean = true
}

/**
 * [FileOpener] double that records what it was asked to open and reports
 * [OpenOutcome.Opened].
 *
 * `Opened` rather than `NoHandler` for the same reason as [FakeFileRevealer]: a fake
 * that reports "no handler" puts every test that opens an attachment onto the failure
 * screen, which is the branch being tested nowhere and hides the branch that is.
 *
 * [lastOpened] lets a test assert the port was reached at all — the "this code is wired"
 * assertion, which is the one this repository keeps needing.
 */
class FakeFileOpener : FileOpener {
    /** The last file this opener was asked to open, or `null` if never called. */
    var lastOpened: Pair<String, String>? = null
        private set

    /** Every open attempt, in order. */
    val opens: MutableList<Pair<String, String>> = mutableListOf()

    /** When set, [open] reports this instead of [OpenOutcome.Opened]. */
    var outcome: OpenOutcome = OpenOutcome.Opened

    override suspend fun open(
        filePath: String,
        mimeType: String,
    ): OpenOutcome {
        lastOpened = filePath to mimeType
        opens += filePath to mimeType
        return outcome
    }
}

/**
 * No-op [LogBundleExporter] for tests — always returns a fake path.
 */
class FakeLogBundleExporter :
    LogBundleExporter(
        logDirectory = "/fake/logs",
        backupCodec = NoOpBackupCodec,
        fileSystem = MapFileSystem(),
        fileCount = 4,
    ) {
    var exportCalls = 0
        private set
    var lastExportPath: String? = null
        private set

    override suspend fun export(): Result<String> {
        exportCalls++
        lastExportPath = "/fake/logs/singularity-logs-fake.zip"
        return Result.success(lastExportPath!!)
    }
}

private val NoOpBackupCodec =
    object : BackupCodec {
        override suspend fun export(
            manifestBytes: ByteArray,
            payloadBytes: ByteArray,
            attachments: List<Pair<String, String>>,
            destPath: String,
            fs: FileSystem,
        ): Result<Unit> = Result.success(Unit)

        override suspend fun import(
            sourcePath: String,
            fs: FileSystem,
        ): Result<BackupCodec.CodecReadResult> {
            error("not used")
        }

        override suspend fun importFromSource(source: FileSource): Result<BackupCodec.CodecReadResult> {
            error("not used")
        }
    }

/**
 * In-memory fake for [CalendarProviderPort].
 * Holds inserted / updated events and a counter for generated event IDs.
 */
class FakeCalendarProvider : CalendarProviderPort {
    private val events = mutableMapOf<Long, CalendarSyncEvent>()
    private var nextEventId = 1000L

    override suspend fun getAvailableCalendars(): Result<Map<String, String>> =
        Result.success(mapOf("cal1" to "Test Calendar"))

    override suspend fun insertEvent(event: CalendarSyncEvent): Result<Long> = Result.success(nextEventId++)

    override suspend fun updateEvent(
        eventId: Long,
        event: CalendarSyncEvent,
    ): Result<Long> {
        events[eventId] = event
        return Result.success(eventId)
    }

    override suspend fun deleteEvent(eventId: Long): Result<Unit> {
        events.remove(eventId)
        return Result.success(Unit)
    }

    override suspend fun queryEvents(
        calendarId: String?,
        fromMs: Long,
        toMs: Long,
    ): Result<Map<String, Long>> = Result.success(emptyMap())
}

/**
 * In-memory fake for [CalendarAppQueries].
 *
 * @param apps The list of apps to return from [listInstalled].
 */
class FakeCalendarAppQueries(private val apps: List<CalendarAppInfo>) : CalendarAppQueries {
    override suspend fun listInstalled(): List<CalendarAppInfo> = apps
}

/**
 * In-memory [TagGroupRepository].
 *
 * The only tag repository that had no fake until now, and the gap that let the sync
 * pull-handler table go unpinned. It lives here rather than in the sync test that
 * first needed it so the next test does not write a second one.
 */
class FakeTagGroupRepository(private val currentUser: ProfileAwareCurrentUser = FakeProfileAwareCurrentUser()) :
    TagGroupRepository {
    private val store = InMemoryStore<TagGroup>(keyOf = { it.id.value })
    private val inherited = MutableStateFlow<Map<String, Set<TagGroupId>>>(emptyMap())

    fun seed(vararg groups: TagGroup) = groups.forEach(store::upsert)

    fun all(): List<TagGroup> = store.values()

    override fun observeAll(): Flow<List<TagGroup>> =
        currentUser.observeForCurrentUser { uid ->
            store.state
                .onStart { emit(store.state.value) }
                .map { rows -> rows.values.filter { it.userId == uid } }
        }

    override fun observe(id: TagGroupId): Flow<TagGroup?> =
        currentUser.observeForCurrentUser { _ -> store.state.map { it[id.value] } }

    /**
     * Scoped to the current user, matching production's `getByIdForUser`.
     *
     * The sync apply path reads the row that is already here, and a row of
     * another profile is not this profile's row: reading it would let a
     * document be filled with another profile's values. A double that reads
     * across profiles would hide exactly that.
     */
    override suspend fun get(id: TagGroupId): TagGroup? {
        val uid = currentUser.scopedUserId.value
        return store[id.value]?.takeIf { it.userId == uid }
    }

    override suspend fun create(input: CreateTagGroupInput): Result<TagGroup> = unsupported("create")

    override suspend fun update(input: UpdateTagGroupInput): Result<TagGroup> = unsupported("update")

    override suspend fun delete(id: TagGroupId): Result<Unit> {
        store.remove(id.value)
        return Result.success(Unit)
    }

    override fun observeInheritedByProject(projectId: ProjectId): Flow<Set<TagGroupId>> =
        inherited.map { it[projectId.value].orEmpty() }

    override suspend fun setInheritedForProject(
        projectId: ProjectId,
        groupIds: Set<TagGroupId>,
    ): Result<Unit> {
        inherited.value += (projectId.value to groupIds)
        return Result.success(Unit)
    }

    override suspend fun upsert(tagGroup: TagGroup): TagGroup {
        store.upsert(tagGroup)
        return tagGroup
    }

    /**
     * Removes every tag group of the current user, trashed ones included.
     */
    override suspend fun deleteAllForCurrentProfile(): Result<Int> {
        val uid = currentUser.scopedUserId.value
        val doomed =
            store.state.value.values
                .filter { it.userId == uid }
        doomed.forEach { store.remove(it.id.value) }
        return Result.success(doomed.size)
    }

    /**
     * A loud failure rather than a fabricated value.
     *
     * The project rule is that a fake implements every parameter of the interface it
     * stands in for. Satisfying the signature with a plausible-looking guess is how a
     * fake starts answering questions the real repository cannot.
     */
    private fun unsupported(operation: String): Result<Nothing> =
        Result.failure(UnsupportedOperationException("FakeTagGroupRepository.$operation is not needed yet"))
}

/**
 * A [GoogleAuthorizer] that never opens a browser.
 *
 * The consent is a platform activity, so a test that wants one drives this fake
 * rather than a network. It records what it was asked for, which is the "this code
 * is wired" assertion this repository keeps needing.
 */
class FakeGoogleAuthorizer(
    private val result: Result<GoogleCredentials> =
        Result.failure(
            GoogleAuthorizationException("This fake was not given a sign-in to report"),
        ),
    private val clientId: String? = null,
) : GoogleAuthorizer {
    /** The user id the sign-in was asked for, or null if it never ran. */
    var authorizedFor: String? = null
        private set

    /** The client ids this fake was asked to store, in order. */
    val storedClientIds = mutableListOf<String>()

    /** The sign-in this fake prepared, or null when it never prepared one. */
    var prepared: PendingGoogleAuthorization? = null
        private set

    /** The grant this fake was asked to redeem, or null when it never redeemed one. */
    var redeemedGrant: GoogleGrant? = null
        private set

    /** The user id the revoke was asked for, or null when it never ran. */
    var revokedFor: String? = null
        private set

    /** When set, the revoke fails with this instead of succeeding. */
    var revokeFailure: Throwable? = null

    override suspend fun revoke(userId: String): Result<Unit> {
        revokedFor = userId
        val failure = revokeFailure
        return if (failure == null) Result.success(Unit) else Result.failure(failure)
    }

    override suspend fun configuredClientId(): String? = clientId

    override suspend fun storeClientId(clientId: String) {
        storedClientIds += clientId
    }

    override suspend fun beginAuthorization(): Result<PendingGoogleAuthorization> {
        val pending =
            PendingGoogleAuthorization(
                request =
                    GoogleAuthorizationRequest(
                        clientId = clientId ?: "fake-client-id",
                        scopes = listOf("https://www.googleapis.com/auth/calendar"),
                        state = "fake-state",
                        codeChallenge = "fake-code-challenge",
                    ),
                codeVerifier = "fake-code-verifier",
            )
        prepared = pending
        return Result.success(pending)
    }

    override suspend fun redeem(
        pending: PendingGoogleAuthorization,
        grant: GoogleGrant,
        userId: String,
    ): Result<GoogleCredentials> {
        authorizedFor = userId
        redeemedGrant = grant
        return result
    }
}

// ─── ArchiveRepository ────────────────────────────────────────────────────────

/**
 * The archive write, as a test sees it.
 *
 * The archive screen's list is the task repository's trash observation; this
 * port has one operation, and the fake's only job is to answer it. The default
 * is a successful sweep of nothing, so a test that only reads the list does not
 * have to say anything about the write. [archiveCompletedTasksOverride] lets a
 * test make that operation fail without editing the fake.
 */
class FakeArchiveRepository : ArchiveRepository {
    /** When set, the archive answers with this instead of succeeding with zero rows. */
    var archiveCompletedTasksOverride: Result<Int>? = null

    /**
     * How many times the sweep was asked for.
     *
     * A double confirmation must ask once; a call counter is the only way the state
     * can tell "the guard worked" from "the second write happened to change nothing".
     */
    var archiveCompletedTasksCalls: Int = 0
        private set

    override suspend fun archiveCompletedTasks(): Result<Int> {
        archiveCompletedTasksCalls++
        return archiveCompletedTasksOverride ?: Result.success(0)
    }
}
