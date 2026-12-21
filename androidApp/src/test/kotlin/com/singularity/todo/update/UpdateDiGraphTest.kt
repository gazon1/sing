package com.singularity.todo.update

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.common.IntentSenderForResultStarter
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.singularity.todo.core.config.RemoteConfigPort
import com.singularity.todo.core.config.RemoteConfigSnapshot
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.test.fakes.RecordingCrashReportingPort
import com.singularity.todo.update.updateDiModule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import org.junit.jupiter.api.parallel.ResourceLock
import org.koin.core.KoinApplication
import org.koin.dsl.koinApplication
import org.koin.dsl.module

/**
 * The name of the resource the mocked main dispatcher is.
 *
 * `Dispatchers.Main` is global state for the whole JVM, so the classes that
 * replace it are serialized under this name — see the class below.
 */
internal const val MAIN_DISPATCHER_LOCK = "Dispatchers.Main"

/**
 * The update path's DI graph resolves.
 *
 * ## Why this exists
 *
 * The gate asks for its collaborators by their *ports* — [PlayUpdateClient],
 * [UpdateStorePort], [DirectUrlStore], [UpdateCooldown]. A Koin binding that
 * registers only the concrete class leaves the port unresolvable, and the
 * failure is a NoDefinitionFoundException thrown the first time the gate is
 * resolved — on the user's device, at the first resume.
 *
 * The koin-compiler-plugin cannot catch it here: the Android graph is
 * assembled from a runtime-computed module list, so the plugin reports the
 * graph as unverifiable and checks nothing inside it. The same gap is why
 * shared has AndroidGraphResolutionTest — ADR
 * 2026-10-06-the-sync-engine-needs-the-repositories-and-the-repositories-need-the-engine
 * records the cycle that shipped through it.
 *
 * ## What it does not do
 *
 * It resolves definitions; it does not exercise them. No Play Task is
 * awaited, no browser is opened, no offer is made. A single is lazy, so
 * resolving it runs its factory — which is exactly where a missing binding
 * and a cycle live.
 *
 * ## The main dispatcher
 *
 * The main dispatcher is global state: JUnit runs the methods of a class
 * concurrently, and two of them replacing the dispatcher at the same time is
 * the failure the `@Execution(SAME_THREAD)` pin below exists to prevent. The
 * pin sits directly above the class, with no comment in between: the
 * tag-coverage scanner reads the contiguous block of annotations above the
 * class header, and a comment in the middle of it hides the tag.
 *
 * The mocked main dispatcher is global state for the *whole JVM*, not for the
 * class: another class that runs at the same time takes its scheduler, and
 * then the two classes drive one queue from two threads. The resource lock
 * below keeps the classes that touch the main dispatcher apart.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
@Execution(ExecutionMode.SAME_THREAD)
@ResourceLock(MAIN_DISPATCHER_LOCK)
class UpdateDiGraphTest {
    /**
     * The update scope runs on the main thread, and a JVM unit test has no
     * main thread. The dispatcher is replaced for the duration of the test;
     * the scope itself is the production one.
     */
    @BeforeEach
    fun installMainDispatcher() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @AfterEach
    fun removeMainDispatcher() {
        Dispatchers.resetMain()
    }

    @Test
    fun `the update module resolves the gate`() {
        val koin = graph().koin

        assertNotNull(koin.get<AppUpdateGate>())
    }

    @Test
    fun `the update scope does not replace the platform's background scope`() {
        val koin = graph().koin

        // The unqualified CoroutineScope is the platform's. The update
        // scope is bound under a qualifier of its own, so it cannot take
        // this one over — an override here would move the notifier's and the
        // pomodoro timer's background work onto the main thread.
        assertSame(platformScope, koin.get<CoroutineScope>())
    }

    private fun graph(): KoinApplication =
        koinApplication {
            modules(
                listOf(updateDiModule(sideloadUpdateUrl = null)) +
                    listOf(
                        module {
                            single<Context> { FakeContext() }
                            single<CrashReportingPort> { RecordingCrashReportingPort() }
                            single<RemoteConfigPort> { FakeRemoteConfigPort() }
                            // Play's own manager is replaced: the real one
                            // reads the package manager, which a JVM unit
                            // test has no answer for. The client under it is
                            // the real one.
                            single<AppUpdateManager> { FakeAppUpdateManager() }
                            // The platform module's background scope. The
                            // update scope is qualified, so it must not
                            // replace this one.
                            single<CoroutineScope> { platformScope }
                        },
                    ),
            )
        }

    private companion object {
        val platformScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}

/**
 * A Context that answers the two calls the update path makes.
 *
 * ContextWrapper is used rather than a hand-written subclass: Context
 * declares over a hundred abstract methods, and the wrapper implements all
 * of them by delegation — to nothing, which is why the two methods that are
 * actually called are overridden here.
 */
private class FakeContext : ContextWrapper(null) {
    override fun getApplicationContext(): Context = this

    override fun getSharedPreferences(
        name: String?,
        mode: Int,
    ): SharedPreferences = FakeSharedPreferences()
}

/** The preferences the cooldown is stored in. A map, and nothing else. */
private class FakeSharedPreferences : SharedPreferences {
    private val values = mutableMapOf<String, Any?>()

    override fun getAll(): MutableMap<String, *> = values

    override fun getString(
        key: String?,
        defValue: String?,
    ): String? = values[key] as? String ?: defValue

    override fun getStringSet(
        key: String?,
        defValues: MutableSet<String>?,
    ): MutableSet<String>? = (values[key] as? Set<String>)?.toMutableSet() ?: defValues

    override fun getInt(
        key: String?,
        defValue: Int,
    ): Int = values[key] as? Int ?: defValue

    override fun getLong(
        key: String?,
        defValue: Long,
    ): Long = values[key] as? Long ?: defValue

    override fun getFloat(
        key: String?,
        defValue: Float,
    ): Float = values[key] as? Float ?: defValue

    override fun getBoolean(
        key: String?,
        defValue: Boolean,
    ): Boolean = values[key] as? Boolean ?: defValue

    override fun contains(key: String?): Boolean = values.containsKey(key)

    override fun edit(): SharedPreferences.Editor = FakeEditor()

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit

    private inner class FakeEditor : SharedPreferences.Editor {
        private val pending = mutableMapOf<String, Any?>()
        private val removed = mutableSetOf<String>()

        override fun putString(
            key: String?,
            value: String?,
        ): SharedPreferences.Editor = put(key, value)

        override fun putStringSet(
            key: String?,
            value: MutableSet<String>?,
        ): SharedPreferences.Editor = put(key, value)

        override fun putInt(
            key: String?,
            value: Int,
        ): SharedPreferences.Editor = put(key, value)

        override fun putLong(
            key: String?,
            value: Long,
        ): SharedPreferences.Editor = put(key, value)

        override fun putFloat(
            key: String?,
            value: Float,
        ): SharedPreferences.Editor = put(key, value)

        override fun putBoolean(
            key: String?,
            value: Boolean,
        ): SharedPreferences.Editor = put(key, value)

        override fun remove(key: String?): SharedPreferences.Editor {
            key?.let { removed += it }
            return this
        }

        override fun clear(): SharedPreferences.Editor {
            removed += values.keys
            return this
        }

        override fun commit(): Boolean {
            apply()
            return true
        }

        override fun apply() {
            removed.forEach { values.remove(it) }
            values.putAll(pending)
            pending.clear()
            removed.clear()
        }

        private fun put(
            key: String?,
            value: Any?,
        ): SharedPreferences.Editor {
            key?.let { pending[it] = value }
            return this
        }
    }
}

/** The remote config the gate reads its priority and its store type from. */
private class FakeRemoteConfigPort : RemoteConfigPort {
    private val state = MutableStateFlow(RemoteConfigSnapshot.defaults())

    override suspend fun snapshot(): RemoteConfigSnapshot = state.value

    override suspend fun refresh(): Result<RemoteConfigSnapshot> = Result.success(state.value)

    override fun observe(): StateFlow<RemoteConfigSnapshot> = state
}

/**
 * Play's update manager, without Play.
 *
 * The real one reads the package manager while it is being constructed, so
 * it cannot be built in a JVM unit test. Every method here answers "there is
 * nothing to report" — the test resolves the graph, it does not talk to
 * Play.
 */
private class FakeAppUpdateManager : AppUpdateManager {
    val listeners = mutableListOf<InstallStateUpdatedListener>()

    override fun registerListener(listener: InstallStateUpdatedListener) {
        listeners += listener
    }

    override fun unregisterListener(listener: InstallStateUpdatedListener) {
        listeners -= listener
    }

    override fun getAppUpdateInfo(): Task<AppUpdateInfo> = noPlay()

    override fun startUpdateFlow(
        appUpdateInfo: AppUpdateInfo,
        activity: Activity,
        options: AppUpdateOptions,
    ): Task<Int> = noPlay()

    override fun completeUpdate(): Task<Void> = noPlay()

    override fun startUpdateFlowForResult(
        appUpdateInfo: AppUpdateInfo,
        activityResultLauncher: ActivityResultLauncher<IntentSenderRequest>,
        options: AppUpdateOptions,
    ): Boolean = false

    override fun startUpdateFlowForResult(
        appUpdateInfo: AppUpdateInfo,
        requestCode: Int,
        activity: Activity,
        flags: Int,
    ): Boolean = false

    override fun startUpdateFlowForResult(
        appUpdateInfo: AppUpdateInfo,
        requestCode: Int,
        intentSenderForResultStarter: IntentSenderForResultStarter,
        flags: Int,
    ): Boolean = false

    override fun startUpdateFlowForResult(
        appUpdateInfo: AppUpdateInfo,
        activity: Activity,
        options: AppUpdateOptions,
        requestCode: Int,
    ): Boolean = false

    override fun startUpdateFlowForResult(
        appUpdateInfo: AppUpdateInfo,
        intentSenderForResultStarter: IntentSenderForResultStarter,
        options: AppUpdateOptions,
        requestCode: Int,
    ): Boolean = false

    private fun <T> noPlay(): Task<T> = Tasks.forException(IllegalStateException("there is no Play in a unit test"))
}
