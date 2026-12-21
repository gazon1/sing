package com.singularity.todo.importer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SyntheticBackupGeneratorVersionContractTest {
    private val fixedParams =
        GenerateParams(
            seed = 42L,
            profile = "1k",
            tasks = 20,
            projects = 3,
            taskHierarchyDepth = 2,
            subtaskShare = 0.2,
            tags = 5,
            dependencyDensity = 0.2,
            notes = 10,
            checklistItems = 20,
            taskReminders = 10,
            agendaViews = 2,
            projectReminders = 2,
            tagGroups = 2,
            projectTagGroups = 2,
            savedSearches = 2,
            timeEntries = 5,
        )

    @Test
    fun `generator v3 is deterministic for same seed and params`() {
        val a = SyntheticBackupGenerator.generate(fixedParams)
        val b = SyntheticBackupGenerator.generate(fixedParams)

        assertEquals(3, a.manifest.generatorVersion)
        assertEquals(a.manifest, b.manifest)
        assertEquals(a.payload, b.payload, "same seed+params must produce identical payload in v3")
    }

    @Test
    fun `v3 fixed seed params produce stable golden payload contract`() {
        val dataset = SyntheticBackupGenerator.generate(fixedParams)
        val payload = dataset.payload

        assertEquals(3, dataset.manifest.generatorVersion)
        assertEquals(com.singularity.todo.core.backup.BackupFormat.json_schema_version, dataset.manifest.schemaVersion)

        // Stable dependency selection/order for this fixed fixture.
        assertEquals(
            expectedDependencies(),
            payload.taskDependencies.map { it.taskId to it.dependsOnTaskId },
        )
        assertTrue(payload.taskDependencies.none { it.taskId == it.dependsOnTaskId })
        assertEquals(payload.taskDependencies.size, payload.taskDependencies.toSet().size)

        // v3-documented RNG-dependent fields (note attachment picks, checklist isCompleted picks,
        // task reminder type/offset/view picks) are fixed by this golden fixture.
        assertEquals(
            expectedNotes(),
            payload.notes.map { Triple(it.id, it.taskId, it.projectId) },
        )
        assertEquals(
            expectedChecklistItems(),
            payload.checklistItems.map { listOf<Any?>(it.id, it.taskId, it.isCompleted, it.sortOrder) },
        )
        assertEquals(
            expectedTaskReminders(),
            payload.taskReminders.map { listOf<Any?>(it.id, it.taskId, it.type, it.offsetMinutes, it.viewId) },
        )

        // Preserved/non-random surfaces remain stable for the same v3 fixture.
        assertEquals(expectedTaskIds(), payload.tasks.take(3).map { it.id })
        assertEquals(expectedProjectIds(), payload.projects.map { it.id })
        assertEquals(expectedTagIds(), payload.tags.map { it.id })
    }

    /** The dependency pairs of the fixed fixture, in the order the generator picks them. */
    private fun expectedDependencies(): List<Pair<String, String>> =
        listOf(
            "a326e581-21eb-4a43-868e-822013f12906" to "186906ce-db81-42d2-acbd-5889b4ee4d35",
            "fcad36f7-dcea-438d-ad3f-a7310308181a" to "60638f1e-95f4-473d-8afe-a7ae6eba96bc",
            "54525e12-abaa-40cd-8c93-59cc9492a64e" to "68a3da6f-da42-470b-91dd-4b0c5abc0685",
            "99221ad3-4963-4da2-8efa-49be00feec26" to "a326e581-21eb-4a43-868e-822013f12906",
        )

    /** The notes of the fixed fixture, with the task and project they hang on. */
    private fun expectedNotes(): List<Triple<String, String?, String?>> =
        listOf(
            Triple("6bfbb9b9-ce30-49c0-bf13-676b675f0515", "b096f4e8-4779-4458-a5bb-431aa4bbf24a", null),
            Triple("79f72b5f-e30d-492c-b950-97e6d99fd38d", "43ac42b9-5cca-4b63-b2d9-c9fb6fc18cd5", null),
            Triple("be2f1f67-9388-4e39-9697-feee1fefb796", "a49b513f-7132-4e45-9460-b8033ddb7a69", null),
            Triple("212e75cf-f83b-4cb1-9f7b-ea94f146ba15", null, "b61ddf79-f3cf-42ff-8b42-410586bf75dd"),
            Triple("50025a24-96e4-4504-94ae-73efbb0d0ae6", "b096f4e8-4779-4458-a5bb-431aa4bbf24a", null),
            Triple("4975b23a-b94a-4d51-9df2-475392adc0e6", "68a3da6f-da42-470b-91dd-4b0c5abc0685", null),
            Triple("741cda96-1c65-4e78-a7cd-0a59d180895f", null, "8655679c-ed6a-4e8a-9178-066fe6565168"),
            Triple("a019f2e4-96c8-42a8-a3db-263e0005e20c", "ccbf86f3-aaa6-4713-89e5-648927dbf44c", null),
            Triple("1fc2c530-af42-4944-8fa7-4789e511cbc9", "a326e581-21eb-4a43-868e-822013f12906", null),
            Triple("3ad45ac5-f8f5-4a6c-b501-f38408777022", "b096f4e8-4779-4458-a5bb-431aa4bbf24a", null),
        )

    /** The checklist items of the fixed fixture: id, task, done flag and order. */
    private fun expectedChecklistItems(): List<List<Any?>> =
        listOf(
            listOf<Any?>("3aa3bfb1-c6f1-4f3b-a7ea-7ce1a11b2f1b", "68a3da6f-da42-470b-91dd-4b0c5abc0685", false, 0),
            listOf<Any?>("8de62307-ca44-4b78-92ba-b59e34c659af", "43ac42b9-5cca-4b63-b2d9-c9fb6fc18cd5", false, 0),
            listOf<Any?>("3c37a0c5-cb33-4ec8-8105-5d42e8c24e69", "60638f1e-95f4-473d-8afe-a7ae6eba96bc", true, 0),
            listOf<Any?>("e41afc10-f8c1-49fd-a092-29c6844c1abf", "42f5cf16-0e9a-45dc-9360-ce0e9b85faa3", false, 0),
            listOf<Any?>("8e3a2159-ad00-4087-9441-c5272db7935d", "b096f4e8-4779-4458-a5bb-431aa4bbf24a", true, 0),
            listOf<Any?>("2ea0b407-924f-4fe4-a780-8ce56a8f3a98", "bab63982-c634-4a80-b975-5a5fbbbf2277", false, 0),
            listOf<Any?>("f5f63f53-aa4b-4ac0-a163-ee00c710ef7c", "ccbf86f3-aaa6-4713-89e5-648927dbf44c", true, 0),
            listOf<Any?>("d24dbc22-2e09-4cfc-b0e9-517a8953e1b0", "186906ce-db81-42d2-acbd-5889b4ee4d35", false, 0),
            listOf<Any?>("234e877d-0239-4192-af4f-726f9c9c6da4", "08caa304-6337-4539-9db0-2226b2543f17", false, 0),
            listOf<Any?>("e58b9655-2f9d-4e1e-8dcc-85799418bad4", "a326e581-21eb-4a43-868e-822013f12906", false, 0),
            listOf<Any?>("d1985031-765d-4e18-a1e8-92eed8a822a3", "b445ffce-df37-45f2-bd3e-2443e8117936", true, 0),
            listOf<Any?>("c08a9ec3-9d39-4ae1-a0af-ee1d85b1ee46", "1063488f-8796-4c3e-8902-a6c2778ba817", false, 0),
            listOf<Any?>("51bb58ef-2838-41e5-8fa9-a0ad8b4b6144", "a49b513f-7132-4e45-9460-b8033ddb7a69", true, 0),
            listOf<Any?>("8396d008-f5f1-41fe-8b59-bff528e4c6c9", "fcad36f7-dcea-438d-ad3f-a7310308181a", false, 0),
            listOf<Any?>("96a9844f-41e3-4f94-afe8-d52f5bd57372", "54525e12-abaa-40cd-8c93-59cc9492a64e", false, 0),
            listOf<Any?>("2e3c9fbb-d7a6-4a6f-b2d7-5486001aea13", "018c18c8-7ddb-4d53-9074-ed3edfe95f25", false, 0),
            listOf<Any?>("47ed638f-672f-4111-8f24-0f63f72f3f0a", "4c992273-ea6d-4e48-bf2f-b08059f2b5b7", false, 0),
            listOf<Any?>("aedd7308-815d-4a5f-85a8-8a5e85b53c0a", "f928d0aa-3fb0-4500-8485-31edfb0923f6", false, 0),
            listOf<Any?>("fcd438c4-f31e-4cfc-a844-ba0c9a062b9b", "99221ad3-4963-4da2-8efa-49be00feec26", false, 0),
            listOf<Any?>("7175eba3-3334-42b8-b1d6-9067ffce399c", "6a1cd021-86e4-46cc-9cc6-4bf5e3e9b9aa", false, 0),
        )

    /** The task reminders of the fixed fixture: id, task, kind, offset and view. */
    private fun expectedTaskReminders(): List<List<Any?>> =
        listOf(
            listOf<Any?>(
                "0540364f-828e-46f5-ba17-824c4ccdfdd9",
                "68a3da6f-da42-470b-91dd-4b0c5abc0685",
                "gentle",
                0,
                null,
            ),
            listOf<Any?>(
                "0638daf9-5c16-4160-8096-edb3e5d2295e",
                "43ac42b9-5cca-4b63-b2d9-c9fb6fc18cd5",
                "gentle",
                60,
                "e21b7b06-94e0-4d97-9427-9d8129ca12da",
            ),
            listOf<Any?>(
                "f862a4fc-b816-4bf4-b23b-8a4e1afd9b14",
                "60638f1e-95f4-473d-8afe-a7ae6eba96bc",
                "gentle",
                60,
                "e21b7b06-94e0-4d97-9427-9d8129ca12da",
            ),
            listOf<Any?>(
                "6050fb72-e77e-4987-9708-ef74f2f65038",
                "42f5cf16-0e9a-45dc-9360-ce0e9b85faa3",
                "gentle",
                60,
                null,
            ),
            listOf<Any?>(
                "9c725ab6-d7b7-457e-9765-7ba78960ac92",
                "b096f4e8-4779-4458-a5bb-431aa4bbf24a",
                "gentle",
                15,
                null,
            ),
            listOf<Any?>(
                "1a56dcec-3349-4204-8f9f-09cdd45e4e9d",
                "bab63982-c634-4a80-b975-5a5fbbbf2277",
                "annoying",
                15,
                null,
            ),
            listOf<Any?>(
                "9b5d352e-7158-4694-a2f9-bf9691e6dbde",
                "ccbf86f3-aaa6-4713-89e5-648927dbf44c",
                "annoying",
                15,
                "e21b7b06-94e0-4d97-9427-9d8129ca12da",
            ),
            listOf<Any?>(
                "e9c5c9c7-bf6e-408f-9d1b-692485424903",
                "186906ce-db81-42d2-acbd-5889b4ee4d35",
                "gentle",
                30,
                null,
            ),
            listOf<Any?>(
                "e2b44e79-f338-41a3-9656-2aa7d21371c3",
                "08caa304-6337-4539-9db0-2226b2543f17",
                "gentle",
                60,
                null,
            ),
            listOf<Any?>(
                "dfc5dc38-d78a-4df8-a3b8-c11f7de46bed",
                "a326e581-21eb-4a43-868e-822013f12906",
                "gentle",
                60,
                null,
            ),
        )

    /** The ids of the first tasks of the fixed fixture. */
    private fun expectedTaskIds(): List<String> =
        listOf(
            "68a3da6f-da42-470b-91dd-4b0c5abc0685",
            "43ac42b9-5cca-4b63-b2d9-c9fb6fc18cd5",
            "60638f1e-95f4-473d-8afe-a7ae6eba96bc",
        )

    /** The ids of the projects of the fixed fixture. */
    private fun expectedProjectIds(): List<String> =
        listOf(
            "79cd0ed4-63cb-41b9-98fa-62bda7df1d8b",
            "8655679c-ed6a-4e8a-9178-066fe6565168",
            "b61ddf79-f3cf-42ff-8b42-410586bf75dd",
        )

    /** The ids of the tags of the fixed fixture. */
    private fun expectedTagIds(): List<String> =
        listOf(
            "7c52567d-3722-40b1-863c-7e2c367b9937",
            "787db8cc-0b00-4d29-828f-5c35f97c4585",
            "5f8f176d-d41b-4982-a32b-ee0b188e400b",
            "2f687b92-1fd2-4001-a914-7d7aad28e70b",
            "ddd150bd-c878-40f2-b244-fd018198a633",
        )

    @Test
    fun `same seed and params produce same dependency list in fresh JVM processes`() {
        val first = runGenerator("42", "dependencies")
        val second = runGenerator("42", "dependencies")
        assertEquals(first, second)
        assertTrue(first.contains("->"))
    }

    private fun runGenerator(
        seed: String,
        mode: String,
    ): String {
        val javaHome = System.getProperty("java.home")
        val javaBin = "$javaHome/bin/java"
        val classpath = System.getProperty("synthetic.test.classpath", System.getProperty("java.class.path"))
        val process =
            ProcessBuilder(
                javaBin,
                "-cp",
                classpath,
                "com.singularity.todo.importer.SyntheticBackupCrossProcessMainKt",
                seed,
                mode,
            ).redirectErrorStream(true)
                .start()
        val output = StringBuilder()
        val reader = process.inputStream.bufferedReader()
        val thread =
            Thread {
                reader.forEachLine { line -> output.appendLine(line) }
            }
        thread.start()
        val finished = process.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            thread.join(5_000)
            error("generator process timed out")
        }
        thread.join(5_000)
        val text = output.toString().trim()
        assertEquals(0, process.exitValue(), "generator process failed: $text")
        return text.lines().last()
    }
}
