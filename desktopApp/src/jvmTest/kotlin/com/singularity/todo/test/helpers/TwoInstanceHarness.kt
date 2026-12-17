package com.singularity.todo.test.helpers

import com.singularity.todo.core.auth.AuthRepository
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.AppDatabaseFactory
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.database.contract.createSqlDriver
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.ProfileLifecycleApi
import com.singularity.todo.core.sync.SyncApiClient
import com.singularity.todo.core.sync.SyncOutcome
import com.singularity.todo.core.sync.SyncRepository
import com.singularity.todo.feature.profile.Profile
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.feature.profile.domain.port.ProfileRepository
import com.singularity.todo.feature.profile.scopedUserIdFor
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.SharedProfile
import com.singularity.todo.test.fakes.SharedSyncClient
import com.singularity.todo.test.fakes.SharedSyncServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.koin.core.Koin
import org.koin.core.KoinApplication
import org.koin.dsl.module
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Two app instances in one JVM, each with its own database file, talking to one
 * shared sync server.
 *
 * ## What this is for
 *
 * The desktop sync carriers need two *whole instances*: two Koin graphs, two
 * databases, two clients — one per side of a sync. A test that mounts the app
 * twice through [runDesktopAppTest] cannot do that: the harness builds one graph
 * per test, and two databases in one graph are not two instances.
 *
 * So the two instances are built here, without a UI. What each one *is* is
 * deliberately the production thing — the same module list, the same
 * repositories, the same ports — with exactly the substitutions a carrier needs:
 * a per-instance real database (Room file, not the in-memory fake), a shared
 * fake sync transport ([SyncApiClient] → [SharedSyncServer]), and a deterministic
 * local auth seam ([AuthRepository] → [FakeAuthRepository]) so `signIn`/sync scope
 * never touch Supabase or the network.
 *
 * ## How the substitutions are made
 *
 * All go through the `overrides` seam of [buildDesktopAppKoin], which loads
 * last and therefore wins Koin's last-definition-wins rule. Nothing is rebound
 * behind the harness's back: the DAO bindings in the test platform module read
 * `get<AppDatabase>()`, so rebinding the database reaches every DAO, and the
 * sync/auth bindings are replaced wholesale.
 *
 * The `UnitOfWork` *is* replaced, with the real `RoomUnitOfWork` over the
 * instance's own database: the guarded profile delete counts the queue and
 * deletes the profile in one transaction, and a pass-through fake — which
 * cannot roll back and holds no lock — could not say whether that transaction
 * holds. The other carriers never roll a block back, so for them the
 * difference is invisible; for the delete guard it is the whole point.
 *
 * ## No process-wide state
 *
 * Every instance gets its own [KoinApplication]; `startKoin` is never called and
 * the global Koin context is never touched, so two instances in one JVM cannot
 * race for one graph. Everything written lives under one temp directory, which
 * is removed when the harness is closed.
 *
 * ## Usage
 *
 * ```kotlin
 * TwoInstanceHarness.start().use { harness ->
 *     harness.instanceA.syncClient.batchPush(request)
 *     harness.instanceB.pull()
 * }
 * ```
 */
class TwoInstanceHarness private constructor(
    /** The first instance. */
    var instanceA: InstanceHandle,
    /** The second instance. */
    var instanceB: InstanceHandle,
    /** The server both instances talk to. */
    val server: SharedSyncServer,
    /** The account-wide profile lifecycle server both instances talk to. */
    private val lifecycleServer: SharedProfileLifecycleServer,
    private val instances: MutableList<Instance>,
    private val tempDir: File,
) : Closeable {
    /**
     * Closes both graphs, both databases, and removes the temp directory.
     *
     * The graphs are closed before the databases, so nothing can resolve a DAO
     * against a closed file.
     */
    override fun close() {
        instances.forEach { it.close() }
        tempDir.deleteRecursively()
    }

    /**
     * Restarts one instance: the same database file, a new graph.
     *
     * The rows the instance holds — and the changes it has queued — live in the
     * file, so they are still there after the restart; the graph is what is
     * rebuilt. The transport is the same object too, so an instance that was
     * offline when it was closed is offline when it comes back.
     */
    suspend fun restart(instance: InstanceHandle): InstanceHandle {
        val old = instances.first { it.handle === instance }
        val connection = old.handle.connection
        val client = old.handle.client
        old.close()
        instances.remove(old)
        val rebuilt =
            buildInstance(
                old.handle.name,
                old.handle.account,
                client,
                connection,
                tempDir,
                server,
                lifecycleServer,
            )
        instances += rebuilt
        if (instance === instanceA) instanceA = rebuilt.handle else instanceB = rebuilt.handle
        rebuilt.handle.ensureDefaultProfile()
        rebuilt.handle.awaitIdentitySettled()
        return rebuilt.handle
    }

    /**
     * One of the two instances.
     *
     * @property name which instance this is — `A` or `B`.
     * @property koin this instance's own Koin graph.
     * @property databasePath the absolute path of this instance's database file.
     * @property database the database this graph resolves, exposed so a test
     *   can prove the graph uses the file at [databasePath] and not a fake.
     * @property connection the seam over that client: the test switches the
     *   instance offline and back through it.
     * @property lifecycleApi the account-wide profile lifecycle transport this instance
     *   talks to. It is the SAME transport on both instances — that is what makes a
     *   profile deletion on one visible on the other.
     * @property account the account this instance is authenticated as.
     */
    class InstanceHandle internal constructor(
        val name: String,
        val koin: Koin,
        val databasePath: String,
        val database: AppDatabase,
        val connection: SwitchableSyncApiClient,
        /** The transport under the switch — the account it answers to. */
        val client: SharedSyncClient,
        /** The account-wide profile lifecycle transport this instance talks to. */
        val lifecycleApi: ProfileLifecycleApi,
        /** The account this instance is authenticated as. */
        var account: String,
        private val server: SharedSyncServer,
    ) {
        /**
         * The client this instance syncs through — the same object as [connection].
         *
         * It is the connection that is given, and the connection is what a test
         * switches offline and back; the name is here for the tests that only
         * want to ask the server something.
         */
        val syncClient: SyncApiClient get() = connection

        /** The rows this instance holds, through the production repository. */
        val tasks: TaskRepository get() = koin.get()

        /** The profiles this instance holds. */
        val profiles: ProfileRepository get() = koin.get()

        /**
         * Runs one sync cycle for this instance, through the app's own path.
         *
         * The test asks for it; nothing polls in the background, so what the
         * instance holds afterwards is decided by the test and not by a timer.
         */
        suspend fun pull(): SyncOutcome {
            val outcome = koin.get<SyncRepository>().syncOnce()
            applyAccountProfiles()
            return outcome
        }

        /** How many changes are waiting to be pushed. */
        suspend fun pendingChanges(): Int = database.syncOutboxDao().countForOwner(account)

        /**
         * Signs this instance in as [account].
         *
         * The session and the transport move together: the session is the
         * identity the sync scope is built from, and the transport is the
         * identity the server answers to. A test that moved one and not the
         * other would ask the server for one account's events and apply them
         * under another's scope — the client filters a pulled event by profile,
         * never by owner.
         */
        suspend fun signIn(account: String): Result<Unit> {
            val auth = koin.get<AuthRepository>()
            if (auth !is FakeAuthRepository) {
                return Result.failure(IllegalStateException("the harness's auth seam is not the fake it binds"))
            }
            auth.signInAs(UserId(account), "$account@example.com")
            client.authenticatedAs = account
            this.account = account
            awaitAccountSettled(account)
            return Result.success(Unit)
        }

        /**
         * Creates a profile and makes it the active one.
         *
         * The account's server learns the profile too: the profiles of an
         * account are the server's to hold, and a device that never hears of a
         * profile cannot switch to it.
         */
        suspend fun createProfile(name: String): Profile {
            val repository = profiles
            val profile =
                Profile(
                    id = ProfileId.generate(),
                    name = name,
                    emoji = "🏠",
                    colorIdx = 0,
                    isDefault = false,
                    createdAt = Instant.fromEpochMilliseconds(0),
                    updatedAt = Instant.fromEpochMilliseconds(0),
                )
            repository.create(profile).getOrThrow()
            repository.switchTo(profile.id).getOrThrow()
            awaitProfileSettled(profile.id)
            server.registerProfile(
                account,
                SharedProfile(
                    id = profile.id.value,
                    name = profile.name,
                    emoji = profile.emoji,
                    colorIdx = profile.colorIdx,
                ),
            )
            return profile
        }

        /**
         * Switches the active profile and waits until the graph believes it.
         *
         * The active profile lives in a DataStore, so the switch reaches the
         * graph's own state a dispatch later — a test that read the profile
         * right after the switch would read the old one and prove nothing.
         *
         * A switch that did not happen is a failure, not a detail: the test
         * would go on to assert against the profile it never left, and every
         * assertion after it would be about the wrong scope. So the refusal is
         * loud here rather than a `Result` the caller may forget to read.
         */
        suspend fun switchToProfile(id: ProfileId) {
            val result = profiles.switchTo(id)
            result.getOrElse { failure ->
                throw IllegalStateException("the instance could not switch to the profile ${id.value}", failure)
            }
            awaitProfileSettled(id)
        }

        /** The id of the profile this instance is working as. */
        suspend fun activeProfileId(): ProfileId = koin.get<ProfileAwareCurrentUser>().profileId.value

        /**
         * Waits until this instance's identity is the one [profileId] names.
         *
         * Two waits, because there are two identities: the live one, derived
         * from the session and the active profile, and the cached one the
         * repositories read. The live one is the truth and the cached one is
         * allowed to lag it by a dispatch — so the wait is for the live one
         * first, and only then for the cached one to catch up with it.
         */
        private suspend fun awaitProfileSettled(profileId: ProfileId) {
            val user = koin.get<ProfileAwareCurrentUser>()
            val expected = scopedUserIdFor(profileId, user.userId.value)
            withContext(Dispatchers.Default) {
                withTimeout(30.seconds) {
                    user.liveScopedUserId.first { it == expected }
                }
            }
            user.scopedUserId.first { it == expected }
        }

        /**
         * Waits until this instance's identity belongs to [account].
         *
         * The session is a flow, and the scope is derived from it: a test that
         * signs in and pulls straight away would pull under the *old*
         * identity — the one the instance still was a dispatch earlier — and
         * would prove nothing about the account it just signed in as.
         */
        private suspend fun awaitAccountSettled(account: String) {
            val user = koin.get<ProfileAwareCurrentUser>()
            val expected = scopedUserIdFor(user.profileId.value, UserId.fromString(account))
            withContext(Dispatchers.Default) {
                withTimeout(30.seconds) {
                    user.liveScopedUserId.first { it == expected }
                }
            }
            user.scopedUserId.first { it == expected }
        }

        /**
         * Applies the account's profiles as the server holds them.
         *
         * A profile the instance does not have yet is created; one it already
         * has is left alone, so a second pull does not make a second copy of
         * the same profile.
         *
         * The client protocol cannot carry a profile yet — there is no
         * `DocType.Profile` — so this channel is the fake's, standing in for the
         * one the protocol will grow.
         */
        private suspend fun applyAccountProfiles() {
            val known =
                profiles
                    .observeAll()
                    .first()
                    .map { it.id.value }
                    .toSet()
            server
                .profiles(account)
                .filter { it.id !in known }
                .forEach { remote ->
                    profiles
                        .create(
                            Profile(
                                id = ProfileId.fromString(remote.id),
                                name = remote.name,
                                emoji = remote.emoji,
                                colorIdx = remote.colorIdx,
                                isDefault = false,
                                createdAt = Instant.fromEpochMilliseconds(0),
                                updatedAt = Instant.fromEpochMilliseconds(0),
                            ),
                        ).getOrThrow()
                }
        }

        internal suspend fun awaitIdentitySettled() {
            val user = koin.get<ProfileAwareCurrentUser>()
            val live = user.liveScopedUserId.first()
            user.scopedUserId.first { it == live }
        }

        /**
         * Makes sure this instance holds the default profile.
         *
         * A device that has never created a profile has no *row* for the default
         * one — the default is a fallback the repository answers with, not a
         * record — and switching to a profile that has no row is refused. A
         * carrier that switches back to the default profile would be refused
         * too, and would go on to assert against the profile it never left.
         *
         * So the harness seeds the row every real setup has: the same call the
         * application and the tool host make on start.
         */
        internal suspend fun ensureDefaultProfile() {
            profiles.ensureDefaults()
        }
    }

    companion object {
        /** The account both instances act as, unless the caller names another. */
        const val DEFAULT_ACCOUNT: String = "two-instance-account"

        /**
         * Starts two instances against one shared server.
         *
         * Returns only when both graphs' profile-scoped identity has settled:
         * `ProfileAwareCurrentUser.scopedUserId` is seeded with `anonymous` and
         * corrected by a background collector, so a caller that reads it right
         * after construction can get a different user on each instance. The
         * repositories read that cached value, so a test that does not wait
         * here proves "the row is invisible" with two different owners instead
         * of two databases.
         *
         * @param account the account instance A is authenticated as.
         * @param accountB the account instance B is authenticated as — the same
         *   one by default, because a sync is a conversation between two devices
         *   of one account, and a different one when a test wants to see that the
         *   two do not talk to each other.
         */
        suspend fun start(
            account: String = DEFAULT_ACCOUNT,
            accountB: String = account,
        ): TwoInstanceHarness {
            val tempDir = Files.createTempDirectory("singularity-two-instance-").toFile()
            val server = SharedSyncServer()
            val lifecycleServer = SharedProfileLifecycleServer()
            val built = mutableListOf<Instance>()
            var completed = false
            return try {
                val clientA = server.client(account)
                val clientB = server.client(accountB)
                built +=
                    buildInstance(
                        "A",
                        account,
                        clientA,
                        SwitchableSyncApiClient(clientA),
                        tempDir,
                        server,
                        lifecycleServer,
                    )
                built +=
                    buildInstance(
                        "B",
                        accountB,
                        clientB,
                        SwitchableSyncApiClient(clientB),
                        tempDir,
                        server,
                        lifecycleServer,
                    )
                val harness =
                    TwoInstanceHarness(
                        instanceA = built[0].handle,
                        instanceB = built[1].handle,
                        server = server,
                        lifecycleServer = lifecycleServer,
                        instances = built,
                        tempDir = tempDir,
                    )
                built.forEach { it.handle.ensureDefaultProfile() }
                harness.awaitIdentitySettled()
                completed = true
                harness
            } finally {
                if (!completed) {
                    built.forEach { it.close() }
                    tempDir.deleteRecursively()
                }
            }
        }

        /** Waits until each graph's cached scoped identity equals the live one. */
        private suspend fun TwoInstanceHarness.awaitIdentitySettled() {
            listOf(instanceA, instanceB).forEach { it.awaitIdentitySettled() }
        }

        private fun buildInstance(
            name: String,
            account: String,
            client: SharedSyncClient,
            connection: SwitchableSyncApiClient,
            tempDir: File,
            server: SharedSyncServer,
            lifecycleServer: SharedProfileLifecycleServer,
        ): Instance {
            val databaseFile = File(tempDir, "instance-$name.db")
            val database = AppDatabaseFactory.build(createSqlDriver(), databaseFile.absolutePath)
            return try {
                val overrides =
                    module {
                        single<AppDatabase> { database }
                        // The real transaction, not the pass-through fake: the
                        // guarded profile delete counts the queue and deletes in
                        // one transaction, and a fake that cannot roll back cannot
                        // say whether that transaction holds.
                        single<UnitOfWork> { RoomUnitOfWork(database) }
                        single<SyncApiClient> { connection }
                        // The account-wide profile lifecycle transport. Both instances get
                        // the SAME server, so a profile deleted on one is delivered to the
                        // other; a per-instance transport would prove nothing.
                        single<ProfileLifecycleApi> { lifecycleServer }
                        // Deterministic local auth: carriers call signIn/syncOnce and must
                        // never reach Supabase or the network. testPlatformModule() also
                        // binds FakeAuthRepository(), but binding it here makes the harness
                        // contract explicit regardless of module ordering.
                        single<AuthRepository> { FakeAuthRepository(sessionFor(account)) }
                    }
                val application = buildDesktopAppKoin(overrides = overrides)
                Instance(
                    handle =
                        InstanceHandle(
                            name = name,
                            koin = application.koin,
                            databasePath = databaseFile.absolutePath,
                            database = database,
                            connection = connection,
                            client = client,
                            lifecycleApi = lifecycleServer,
                            account = account,
                            server = server,
                        ),
                    application = application,
                    database = database,
                )
            } catch (failure: Throwable) {
                database.close()
                throw failure
            }
        }

        /**
         * The session an instance starts with.
         *
         * Signed in from the start, and signed in as the account: the sync scope
         * is `(owner, profile)`, and the owner comes from the session. An
         * instance that started anonymous would have no scope to sync in, and a
         * carrier would have to sign in before it could say anything.
         */
        private fun sessionFor(account: String): Session =
            Session.SignedIn(
                userId = UserId(account),
                email = "$account@example.com",
                accessToken = "fake-access-token",
                refreshToken = "fake-refresh-token",
            )

        /** One built instance: its handle, its graph and its database. */
        private class Instance(
            val handle: InstanceHandle,
            val application: KoinApplication,
            val database: AppDatabase,
        ) {
            fun close() {
                application.close()
                database.close()
            }
        }
    }
}
