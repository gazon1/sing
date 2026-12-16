@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.mcp.introspection

import com.singularity.todo.core.di.coreLoggingModule
import com.singularity.todo.core.di.domainModule
import com.singularity.todo.core.di.jvmPlatformModule
import com.singularity.todo.feature.profile.Profile
import com.singularity.todo.feature.profile.ProfileBootstrapper
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.feature.profile.domain.port.ProfileRepository
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.Koin
import org.koin.dsl.koinApplication
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

@Suppress("LongMethod", "NoRunBlocking") // JVM harness drives the real app state synchronously
@Epic("Agent")
@Feature("Headless screen inspector")
@Tag("slow")
@Tag("slow:data")
class ScreenInspectorRuntimeTest {
    @Test
    fun `agent can discover inspect invoke wait and verify task detail`() =
        withRuntime { runtime, koin ->
            val taskRepo: TaskRepository = koin.get()
            val created =
                kotlinx.coroutines
                    .runBlocking {
                        val userId = taskRepo.currentUserId()
                        taskRepo.create(
                            Task(
                                id = TaskId("task-1"),
                                title = "Original",
                                priority = TaskPriority.None,
                                userId = userId,
                                createdAt = Clock.System.now(),
                                updatedAt = Clock.System.now(),
                            ),
                        )
                    }.getOrThrow()

            val caps = runtime.capabilities()
            val screens = caps["screens"]!!.jsonArray
            assertTrue(screens.any { it.jsonObject["id"]!!.jsonPrimitive.content == "tasks.task-detail" })

            val opened =
                runtime.open(
                    "tasks.task-detail",
                    buildJsonObject { put("taskId", created.id.value) },
                )
            val sessionId = opened["sessionId"]!!.jsonPrimitive.content
            assertEquals("tasks.task-detail", opened["screen"]!!.jsonPrimitive.content)

            // `open` waits for the session to settle: the first observation is one an agent
            // can act on, not a `loading` it has to guess its way past. Without the wait this
            // read `loading` every time in the CLI, where nothing else occupies the process.
            assertEquals(
                "loaded",
                opened["snapshot"]!!.jsonObject["status"]?.jsonPrimitive?.content,
                "open must report a settled screen, got $opened",
            )

            awaitLoaded(runtime, sessionId)

            val described = runtime.describe(sessionId)
            assertEquals("loaded", described["status"]!!.jsonPrimitive.content)
            assertNotNull(described["focus"]?.jsonObject)
            val actions = described["actions"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
            assertTrue("set_priority" in actions)
            assertTrue("add_checklist_item" in actions)
            assertTrue(actions.contains("toggle_complete"))

            val unknown =
                runCatching {
                    kotlinx.coroutines.runBlocking {
                        runtime.invoke(
                            sessionId,
                            "nope",
                            JsonObject(emptyMap()),
                        )
                    }
                }
            assertTrue(unknown.isFailure)
            val unknownErr = unknown.exceptionOrNull() as InspectorException
            assertEquals(InspectorErrorCode.UNKNOWN_ACTION, unknownErr.code)

            val badInput =
                runCatching {
                    kotlinx.coroutines.runBlocking {
                        runtime.invoke(
                            sessionId,
                            "set_priority",
                            buildJsonObject { put("priority", "extreme") },
                        )
                    }
                }
            assertTrue(badInput.isFailure)
            assertEquals(
                InspectorErrorCode.INVALID_ACTION_INPUT,
                (badInput.exceptionOrNull() as InspectorException).code,
            )

            val invoked =
                kotlinx.coroutines.runBlocking {
                    runtime.invoke(
                        sessionId,
                        "set_priority",
                        buildJsonObject { put("priority", "high") },
                    )
                }
            val opId = invoked["operationId"]!!.jsonPrimitive.content
            val invokeStatus = invoked["status"]!!.jsonPrimitive.content
            assertTrue(
                invokeStatus in setOf("accepted", "completed"),
                "invoke status: $invokeStatus payload=$invoked",
            )

            val waited =
                if (invokeStatus == "completed") {
                    invoked
                } else {
                    kotlinx.coroutines.runBlocking { runtime.wait(sessionId, opId, 5_000) }
                }
            assertEquals("completed", waited["status"]!!.jsonPrimitive.content, "wait result: $waited")

            awaitState(runtime, sessionId) {
                it.jsonObject["subject"]
                    ?.jsonObject
                    ?.get("priority")
                    ?.jsonPrimitive
                    ?.content == "high"
            }
            val verified = runtime.snapshot(sessionId)
            assertEquals(
                "high",
                verified["subject"]!!.jsonObject["priority"]!!.jsonPrimitive.content,
            )

            runtime.close(sessionId)
        }

    @Test
    fun `the settle wait returns a still-loading screen at its deadline instead of failing`() {
        // A screen that never settles is the branch `open` cannot exercise against the real
        // task-detail screen (it always loads). Without this, the deadline could start
        // throwing or reporting `loaded` and every other test here would still pass.
        var clock = 0L
        var sleeps = 0

        kotlinx.coroutines.runBlocking {
            awaitSettledStatus(
                status = { "loading" },
                timeoutMs = 100L,
                pollMs = 20L,
                now = { clock },
                sleep = { step ->
                    sleeps++
                    clock += step
                },
            )
        }

        assertTrue(sleeps > 0, "the wait must poll while the screen reports loading")
        assertTrue(clock >= 100L, "the wait must run until its deadline, clock=$clock")

        // The other half: a screen that settles stops the wait early.
        var polls = 0
        var secondClock = 0L
        kotlinx.coroutines.runBlocking {
            awaitSettledStatus(
                status = { if (++polls >= 3) "loaded" else "loading" },
                timeoutMs = 100L,
                pollMs = 20L,
                now = { secondClock },
                sleep = { secondClock += it },
            )
        }
        assertEquals(3, polls, "the wait must stop as soon as the screen leaves loading")
    }

    @Test
    fun `idempotent and destructive actions complete against real coordinator and repository`() =
        withRuntime { runtime, koin ->
            val taskRepo: TaskRepository = koin.get()
            val created =
                kotlinx.coroutines
                    .runBlocking {
                        val userId = taskRepo.currentUserId()
                        taskRepo.create(
                            Task(
                                id = TaskId("task-destructive"),
                                title = "Destructive",
                                priority = TaskPriority.High,
                                userId = userId,
                                createdAt = Clock.System.now(),
                                updatedAt = Clock.System.now(),
                            ),
                        )
                    }.getOrThrow()

            val sessionId =
                runtime
                    .open("tasks.task-detail", buildJsonObject { put("taskId", created.id.value) })["sessionId"]!!
                    .jsonPrimitive
                    .content
            awaitLoaded(runtime, sessionId)

            // Same-value/idempotent priority change: post-condition already satisfied, must not hang.
            val samePriority =
                kotlinx.coroutines.runBlocking {
                    runtime.invoke(sessionId, "set_priority", buildJsonObject { put("priority", "high") })
                }
            val samePriorityOp = samePriority["operationId"]!!.jsonPrimitive.content
            val samePriorityStatus = samePriority["status"]!!.jsonPrimitive.content
            val samePriorityDone =
                if (samePriorityStatus == "completed") {
                    samePriority
                } else {
                    kotlinx.coroutines.runBlocking { runtime.wait(sessionId, samePriorityOp, 5_000) }
                }
            assertEquals(
                "completed",
                samePriorityDone["status"]!!.jsonPrimitive.content,
                "same priority: $samePriorityDone",
            )
            awaitState(runtime, sessionId) {
                it.jsonObject["subject"]
                    ?.jsonObject
                    ?.get("priority")
                    ?.jsonPrimitive
                    ?.content == "high"
            }
            assertEquals(
                TaskPriority.High,
                kotlinx.coroutines.runBlocking { taskRepo.get(TaskId("task-destructive")) }?.priority,
            )

            val added =
                kotlinx.coroutines.runBlocking {
                    runtime.invoke(sessionId, "add_checklist_item", buildJsonObject { put("title", "Step A") })
                }
            val addOp = added["operationId"]!!.jsonPrimitive.content
            val addedDone =
                if (added["status"]!!.jsonPrimitive.content == "completed") {
                    added
                } else {
                    kotlinx.coroutines.runBlocking { runtime.wait(sessionId, addOp, 5_000) }
                }
            assertEquals("completed", addedDone["status"]!!.jsonPrimitive.content, "add checklist: $addedDone")
            awaitState(runtime, sessionId) {
                it.jsonObject["subject"]
                    ?.jsonObject
                    ?.get("checklist")
                    ?.jsonArray
                    ?.any { item -> item.jsonObject["title"]?.jsonPrimitive?.content == "Step A" } == true
            }

            val deleted =
                kotlinx.coroutines.runBlocking {
                    runtime.invoke(sessionId, "delete_task", JsonObject(emptyMap()))
                }
            val deleteOp = deleted["operationId"]!!.jsonPrimitive.content
            val deletedDone =
                if (deleted["status"]!!.jsonPrimitive.content == "completed") {
                    deleted
                } else {
                    kotlinx.coroutines.runBlocking { runtime.wait(sessionId, deleteOp, 5_000) }
                }
            assertEquals("completed", deletedDone["status"]!!.jsonPrimitive.content, "delete: $deletedDone")
            awaitState(runtime, sessionId) {
                it.jsonObject["subject"]
                    ?.jsonObject
                    ?.get("archived")
                    ?.jsonPrimitive
                    ?.booleanOrNull == true
            }
            assertNotNull(
                kotlinx.coroutines.runBlocking { taskRepo.get(TaskId("task-destructive")) }?.archivedAt,
                "delete_task must archive task in repository",
            )

            val restored =
                kotlinx.coroutines.runBlocking {
                    runtime.invoke(sessionId, "restore_task", JsonObject(emptyMap()))
                }
            val restoreOp = restored["operationId"]!!.jsonPrimitive.content
            val restoredDone =
                if (restored["status"]!!.jsonPrimitive.content == "completed") {
                    restored
                } else {
                    kotlinx.coroutines.runBlocking { runtime.wait(sessionId, restoreOp, 5_000) }
                }
            assertEquals("completed", restoredDone["status"]!!.jsonPrimitive.content, "restore: $restoredDone")
            awaitState(runtime, sessionId) {
                it.jsonObject["subject"]
                    ?.jsonObject
                    ?.get("archived")
                    ?.jsonPrimitive
                    ?.booleanOrNull == false
            }
            assertNull(
                kotlinx.coroutines.runBlocking { taskRepo.get(TaskId("task-destructive")) }?.archivedAt,
                "restore_task must unarchive task in repository",
            )

            runtime.close(sessionId)
        }

    @Test
    fun `a cancelled open leaves no session behind`() =
        withRuntime { runtime, koin ->
            // The wait is held open by the injected settle, so the cancel lands while `open`
            // is genuinely suspended. The real screen settles too fast to race reliably —
            // that race is what made the first version of this test flaky.
            //
            // The settle also captures the session, so the cleanup is observable: an empty
            // registry alone would still pass if `open` forgot to close the session, and the
            // leak is the abandoned state collector, not the map entry.
            var captured: ScreenSession? = null
            val holding =
                ScreenInspectorRuntime(koin) { session ->
                    captured = session
                    kotlinx.coroutines.awaitCancellation()
                }
            val taskRepo: TaskRepository = koin.get()
            val created =
                kotlinx.coroutines
                    .runBlocking {
                        taskRepo.create(
                            Task(
                                id = TaskId("task-cancelled"),
                                title = "Cancelled",
                                priority = TaskPriority.None,
                                userId = taskRepo.currentUserId(),
                                createdAt = Clock.System.now(),
                                updatedAt = Clock.System.now(),
                            ),
                        )
                    }.getOrThrow()

            try {
                kotlinx.coroutines.runBlocking {
                    val job =
                        CoroutineScope(Job()).launch(start = CoroutineStart.UNDISPATCHED) {
                            holding.open(
                                "tasks.task-detail",
                                buildJsonObject { put("taskId", created.id.value) },
                            )
                        }
                    job.cancel()
                    job.join()
                }

                val listed = holding.sessions()
                assertEquals(
                    0,
                    listed["sessions"]!!.jsonArray.size,
                    "a cancelled open must not leave a session: $listed",
                )
                assertEquals(
                    kotlinx.serialization.json.JsonNull,
                    listed["currentSessionId"],
                    "a cancelled open must not become the current session: $listed",
                )

                // A closed session's collector is dead, so a later repository write never
                // reaches its snapshot. An unclosed one picks the new title up — that is the
                // resource leak this test exists to catch, made observable. The write happens
                // *after* the cancellation, so a `loaded` snapshot alone proves nothing.
                val session = assertNotNull(captured, "the settle must have received the session")
                kotlinx.coroutines.runBlocking {
                    taskRepo.update(
                        created.copy(
                            title = "Changed after cancellation",
                            updatedAt = Clock.System.now(),
                        ),
                    )
                }
                val deadline = System.currentTimeMillis() + 2_000
                while (System.currentTimeMillis() < deadline) {
                    val title =
                        session
                            .snapshot()["subject"]
                            ?.jsonObject
                            ?.get("title")
                            ?.jsonPrimitive
                            ?.contentOrNull
                    assertTrue(
                        title != "Changed after cancellation",
                        "the cancelled session must be closed, but its collector still ran: $title",
                    )
                    Thread.sleep(25)
                }
            } finally {
                holding.close()
            }
            runtime.sessions() // the outer runtime is untouched
        }

    @Test
    fun `unknown screen and session errors are structural`() =
        withRuntime { runtime, _ ->
            val unknownScreen = runCatching { runtime.open("tasks.nope", JsonObject(emptyMap())) }
            assertTrue(unknownScreen.isFailure)
            assertEquals(
                InspectorErrorCode.UNKNOWN_SCREEN,
                (unknownScreen.exceptionOrNull() as InspectorException).code,
            )

            val unknownSession = runCatching { runtime.snapshot("missing-session") }
            assertTrue(unknownSession.isFailure)
            assertEquals(
                InspectorErrorCode.SESSION_NOT_FOUND,
                (unknownSession.exceptionOrNull() as InspectorException).code,
            )
        }

    @Test
    fun `wait timeout does not terminalize a pending operation`() =
        runBlocking {
            val tracker = OperationTracker()
            val op = tracker.create("toggle_complete")

            val timedOut = op.await(1)
            assertEquals(OperationStatus.TIMEOUT, timedOut.status)
            assertEquals(op.id, timedOut.id)
            assertEquals(false, op.isDone(), "wait timeout must not mark operation terminal")

            op.complete(OperationRecord(op.id, op.action, OperationStatus.COMPLETED))
            val done = op.await(1_000)
            assertEquals(OperationStatus.COMPLETED, done.status)
            assertEquals(true, op.isDone())
        }

    @Test
    fun `runtime wait observes completion after a non-terminal timeout response`() =
        withRuntime { runtime, koin ->
            val taskRepo: TaskRepository = koin.get()
            runBlocking {
                val userId = taskRepo.currentUserId()
                taskRepo.create(
                    Task(
                        id = TaskId("task-2"),
                        title = "Slow",
                        userId = userId,
                        createdAt = Clock.System.now(),
                        updatedAt = Clock.System.now(),
                    ),
                )
            }.getOrThrow()
            val sessionId =
                runtime
                    .open("tasks.task-detail", buildJsonObject { put("taskId", "task-2") })["sessionId"]!!
                    .jsonPrimitive
                    .content
            awaitLoaded(runtime, sessionId)

            val invoked =
                runBlocking {
                    runtime.invoke(sessionId, "toggle_complete", JsonObject(emptyMap()))
                }
            val opId = invoked["operationId"]!!.jsonPrimitive.content
            val waited = runBlocking { runtime.wait(sessionId, opId, 1) }
            assertEquals(opId, waited["operationId"]!!.jsonPrimitive.content)
            val waitStatus = waited["status"]!!.jsonPrimitive.content
            assertTrue(
                waitStatus in setOf("timeout", "completed", "failed"),
                "wait status: $waitStatus payload=$waited",
            )

            val done = runBlocking { runtime.wait(sessionId, opId, 10_000) }
            assertEquals("completed", done["status"]!!.jsonPrimitive.content, "wait result: $done")
            awaitState(runtime, sessionId) {
                it.jsonObject["subject"]
                    ?.jsonObject
                    ?.get("completed")
                    ?.jsonPrimitive
                    ?.booleanOrNull == true
            }
            runtime.close(sessionId)
        }

    @Test
    fun `cancel is unsupported for in-flight operations and unknown operations fail structurally`() =
        withRuntime { runtime, koin ->
            val taskRepo: TaskRepository = koin.get()
            kotlinx.coroutines
                .runBlocking {
                    val userId = taskRepo.currentUserId()
                    taskRepo.create(
                        Task(
                            id = TaskId("task-3"),
                            title = "Ops",
                            userId = userId,
                            createdAt = Clock.System.now(),
                            updatedAt = Clock.System.now(),
                        ),
                    )
                }.getOrThrow()
            val sessionId =
                runtime
                    .open("tasks.task-detail", buildJsonObject { put("taskId", "task-3") })["sessionId"]!!
                    .jsonPrimitive
                    .content
            awaitLoaded(runtime, sessionId)

            val invoked =
                kotlinx.coroutines.runBlocking {
                    runtime.invoke(sessionId, "toggle_complete", JsonObject(emptyMap()))
                }
            val opId = invoked["operationId"]!!.jsonPrimitive.content

            val cancel = runCatching { runtime.cancel(sessionId, opId) }
            if (cancel.isFailure) {
                assertEquals(
                    InspectorErrorCode.UNSUPPORTED,
                    (cancel.exceptionOrNull() as InspectorException).code,
                )
            } else {
                // Operation may have completed before cancel was attempted; then cancel reports terminal state.
                val status = cancel.getOrThrow()["status"]!!.jsonPrimitive.content
                assertTrue(status in setOf("completed", "failed"))
            }

            val missingCancel = runCatching { runtime.cancel(sessionId, "missing-op") }
            assertEquals(
                InspectorErrorCode.OPERATION_NOT_FOUND,
                (missingCancel.exceptionOrNull() as InspectorException).code,
            )
            val wait = runCatching { kotlinx.coroutines.runBlocking { runtime.wait(sessionId, "missing-op", 10) } }
            assertEquals(InspectorErrorCode.OPERATION_NOT_FOUND, (wait.exceptionOrNull() as InspectorException).code)

            // Dispatched action must still be able to complete (cancellation is not reported as stopping it).
            val done = kotlinx.coroutines.runBlocking { runtime.wait(sessionId, opId, 10_000) }
            assertTrue(done["status"]!!.jsonPrimitive.content in setOf("completed", "failed", "timeout"))
            runtime.close(sessionId)
        }

    @Test
    fun `runtime lifecycle closes sessions independently and repeat close is safe`() =
        withRuntime { runtime, koin ->
            val taskRepo: TaskRepository = koin.get()
            kotlinx.coroutines.runBlocking {
                val userId = taskRepo.currentUserId()
                taskRepo.create(
                    Task(
                        id = TaskId("task-a"),
                        title = "A",
                        userId = userId,
                        createdAt = Clock.System.now(),
                        updatedAt = Clock.System.now(),
                    ),
                )
                taskRepo.create(
                    Task(
                        id = TaskId("task-b"),
                        title = "B",
                        userId = userId,
                        createdAt = Clock.System.now(),
                        updatedAt = Clock.System.now(),
                    ),
                )
            }

            val a =
                runtime
                    .open("tasks.task-detail", buildJsonObject { put("taskId", "task-a") })["sessionId"]!!
                    .jsonPrimitive
                    .content
            val b =
                runtime
                    .open("tasks.task-detail", buildJsonObject { put("taskId", "task-b") })["sessionId"]!!
                    .jsonPrimitive
                    .content
            awaitLoaded(runtime, a)
            awaitLoaded(runtime, b)

            val closedA = runtime.close(a)
            assertEquals(true, closedA["closed"]!!.jsonPrimitive.booleanOrNull)
            val secondCloseA = runCatching { runtime.close(a) }
            assertTrue(secondCloseA.isFailure)
            assertEquals(
                InspectorErrorCode.SESSION_NOT_FOUND,
                (secondCloseA.exceptionOrNull() as InspectorException).code,
            )

            // Other session remains usable.
            assertEquals("loaded", runtime.snapshot(b)["status"]!!.jsonPrimitive.content)

            runtime.close(b)
            val closedAgain = runCatching { runtime.close(b) }
            assertTrue(closedAgain.isFailure)

            // Runtime-level close is safe even after explicit session closes.
            runtime.close()
            runtime.close()
        }

    // `open` is suspend (it waits for the screen to settle), so the harness body is too and
    // the whole block runs under one `runBlocking` — the same bridge a CLI process uses.
    private fun withRuntime(block: suspend (ScreenInspectorRuntime, Koin) -> Unit) {
        val tempHome =
            kotlin.io.path
                .createTempDirectory("screen-inspector-test")
                .toFile()
        val prevHome = System.getProperty("user.home")
        val prevName = System.getProperty("user.name")
        System.setProperty("user.home", tempHome.absolutePath)
        if (System.getProperty("user.name").isNullOrBlank()) System.setProperty("user.name", "test")
        val app =
            koinApplication {
                modules(
                    listOf(jvmPlatformModule(File(tempHome, "app")), coreLoggingModule()) +
                        domainModule(ProfileId.fromString(AGENT_PROFILE_ID)),
                )
            }
        try {
            val koin = app.koin
            kotlinx.coroutines.runBlocking {
                koin.get<ProfileBootstrapper>().run()
                // The profile this process works as has to exist as a row.
                //
                // The write guard answers "is this scope alive?" by reading the
                // profile row, and a scope whose profile row is missing is a scope
                // nobody reads any more — so the guard refuses the write, and it is
                // right to. The production host seeds the profile it works as
                // (`BootstrapTheProfiles` seeds "AI Agent"), so the fixture has to
                // seed the row too: without it, this harness writes into a scope
                // that does not exist and the refusal is the correct answer.
                koin
                    .get<ProfileRepository>()
                    .create(
                        Profile(
                            id = ProfileId.fromString(AGENT_PROFILE_ID),
                            name = "AI Agent",
                            emoji = "🤖",
                            colorIdx = 1,
                            isDefault = false,
                            createdAt = Instant.fromEpochMilliseconds(0),
                            updatedAt = Instant.fromEpochMilliseconds(0),
                        ),
                    ).getOrThrow()
                val runtime = ScreenInspectorRuntime(koin)
                try {
                    block(runtime, koin)
                } finally {
                    runtime.close()
                }
            }
        } finally {
            runCatching { app.close() }
            if (prevHome != null) System.setProperty("user.home", prevHome) else System.clearProperty("user.home")
            if (prevName != null) System.setProperty("user.name", prevName)
        }
    }

    /** The profile this process works as. Its row is seeded in [withRuntime]. */
    private companion object {
        const val AGENT_PROFILE_ID = "ai-agent"
    }

    private fun awaitLoaded(
        runtime: ScreenInspectorRuntime,
        sessionId: String,
    ) {
        awaitState(runtime, sessionId) { it.jsonObject["status"]?.jsonPrimitive?.content == "loaded" }
    }

    private fun awaitState(
        runtime: ScreenInspectorRuntime,
        sessionId: String,
        predicate: (kotlinx.serialization.json.JsonElement) -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            val snap = runtime.snapshot(sessionId)
            if (predicate(snap)) return
            Thread.sleep(20)
        }
        val snap = runtime.snapshot(sessionId)
        error("Timed out waiting for state. snapshot=$snap")
    }
}
