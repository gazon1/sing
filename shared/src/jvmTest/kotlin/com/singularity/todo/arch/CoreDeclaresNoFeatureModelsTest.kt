package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * No core package declares a public API that names a feature model (#3506).
 *
 * ## The failure this exists to prevent
 *
 * 'core/search/SearchTextIndex' published a core contract whose vocabulary was the
 * features': 'observeTasks(): Flow<List<IndexedRecord<Task>>>', 'observeNotes()',
 * 'observeProjects()', 'observeTags()'. The core package therefore owned an API it
 * could not answer in its own words, and the implementation of that API lived in
 * 'feature/search' — the dependency pointed the wrong way, and the only thing that
 * kept it compiling was that both packages sat in the same module.
 *
 * The port moved to 'feature/search/domain/port' (#3506). This rule is what keeps it
 * there: a core package that names 'Task', 'Note', 'Project' or 'Tag' in a public
 * signature is the same defect, wherever it is written.
 *
 * ## What counts as "a public API"
 *
 * A declaration that is not 'private': a function (its receiver, its parameters, its
 * result and its type-parameter bounds), a property, a class (its supertypes, its
 * constructor parameters — primary *and* secondary — and its type-parameter bounds),
 * or a typealias (the type it aliases, the bounds of its type parameters, and every
 * use of it). An 'internal'
 * declaration is published too: a core package that hands a 'Task' to the rest of the
 * module is already speaking the feature's vocabulary.
 *
 * A 'private' constructor publishes nothing: nobody outside the class can call it, so
 * the model in its signature is the implementation's own business. The properties it
 * declares are a different matter — a 'val' parameter of a private constructor is a
 * member of the class, and the outside world reads it. The constructor of an enum
 * class is private the same way, whether or not the source writes the word: an enum is
 * built by its entries, so nobody outside can call it. That family of shapes has its
 * own class, [CorePrivateConstructorTest].
 *
 * A mention inside a function *body* is not an API — a local 'val tasks: List<Task>'
 * is the implementation's own business, and so is a 'DocType.Task' — and neither is
 * a 'private' declaration.
 *
 * The type is read whole, not by its outermost name: 'Flow<List<IndexedRecord<Task>>>'
 * publishes a task, one generic deep.
 *
 * ## How the type is read
 *
 * The types are *resolved*, not matched: [CoreFeatureModelScan] walks the Kotlin syntax
 * tree and resolves every named type against the scope of the file that names it. An
 * import alias ('import ...model.Task as WorkItem'), a star import ('import
 * ...model.*'), a fully qualified name
 * ('com.singularity.todo.feature.tasks.domain.model.Task') and a typealias
 * ('typealias CoreTask = Task') all name the model, and a type that merely *shares* a
 * simple name with a model is not the model.
 *
 * ## The scope, and the three exceptions
 *
 * The scan reads every source set of the three modules where the application and the
 * core libraries meet: ':shared' (the application), ':core-domain' and
 * ':core-database'. A module that cannot see the features' models at all — ':mvi',
 * ':core-base' — cannot break this rule by construction.
 *
 * The entries of [allowlist] are debt that this issue does not own. Each names the
 * declaration that owes it and the issue that owns it; removing an entry without
 * closing that issue is the same regression as adding one without an ADR.
 *
 * The exception is per *declaration*, and it is pinned by the declaration's signature:
 * a file that is allowed to publish one 'Task' is still watched for the next one, and
 * a new overload of an allowed declaration is a new finding — it is not covered by an
 * exception that names another signature.
 */
@Tag("fast")
class CoreDeclaresNoFeatureModelsTest {
    @Test
    fun `no core package declares a public API that names a feature model`() {
        val scan = realScan()
        val offenders =
            coreSources()
                .flatMap { source -> scan.offendersIn(source) }
                .filterNot { offender -> isAllowed(offender, allowlist) }

        if (offenders.isNotEmpty()) {
            fail(
                "A core package declares a public API that names a feature model:\n" +
                    offenders.joinToString("\n") { "  - " + it.report() } +
                    "\n\nThe vocabulary of a feature belongs to the feature. A core package " +
                    "that returns a Task is a core package that answers questions about " +
                    "tasks — move the contract to the feature that owns it (#3506).",
            )
        }
    }

    @Test
    fun `the rule sees a feature model when one is there`() {
        // A guard that has never fired is indistinguishable from one that is not looking.
        val synthetic =
            """
            package com.singularity.todo.core.search

            import com.singularity.todo.feature.tasks.domain.model.Task

            interface SearchTextIndex {
                fun observeTasks(): List<Task>
            }
            """.trimIndent()

        assertEquals(
            listOf("SearchTextIndex.observeTasks() [Task]"),
            offendersIn(synthetic),
            "the rule found nothing in a core file that returns a Task — the rule has " +
                "stopped detecting, so the rule above is vacuous",
        )
    }

    @Test
    fun `the rule reads a nested type, not only the outermost one`() {
        // The shape the defect had: the model sits inside a generic, one level down.
        // A rule that read only the outermost type would see 'Flow' and stop there,
        // and the port that was moved away from core would pass the rule it broke.
        val synthetic =
            """
            package com.singularity.todo.core.search

            import com.singularity.todo.feature.tasks.domain.model.Task
            import kotlinx.coroutines.flow.Flow

            interface SearchTextIndex {
                fun observeTasks(): Flow<List<IndexedRecord<Task>>>
            }

            data class IndexedRecord<T>(val value: T)
            """.trimIndent()

        assertEquals(
            listOf("SearchTextIndex.observeTasks() [Task]"),
            offendersIn(synthetic),
            "the rule read only the outermost type of a return type — a model nested " +
                "inside a generic is published just as much as one that stands alone",
        )
    }

    @Test
    fun `a private declaration and a local mention are not a public API`() {
        // The two shapes that are allowed: a core file may hold a model in its own
        // implementation, as long as it does not publish it.
        val synthetic =
            """
            package com.singularity.todo.core.search

            import com.singularity.todo.feature.tasks.domain.model.Task

            class Seed {
                private val tasks: List<Task> = emptyList()

                fun plan(): Int {
                    val tasks: List<Task> = emptyList()
                    return tasks.size
                }
            }
            """.trimIndent()

        assertEquals(
            emptyList(),
            offendersIn(synthetic),
            "the rule read a private field or a local variable as a published API",
        )
    }

    @Test
    fun `a constructor property, a supertype and a typealias are published API`() {
        // The three shapes that are not functions and not properties, and that the
        // outside world sees all the same: 'class Seed(val task: Task)' publishes
        // a task, 'class Seed : Task()' publishes a task, and
        // 'typealias Seeded = Task' publishes a task.
        val synthetic =
            """
            package com.singularity.todo.core.seed

            import com.singularity.todo.feature.tasks.domain.model.Task

            class Seed(val task: Task) : Task()

            typealias Seeded = Task
            """.trimIndent()

        assertEquals(
            listOf("Seed [Task]", "Seed(Task) [Task]", "Seeded [Task]"),
            offendersIn(synthetic),
            "the rule read only functions and properties — a constructor property, " +
                "a supertype and a typealias are published just as much",
        )
    }

    @Test
    fun `a model brought in by a star import is a model`() {
        // 'import ...model.*' brings the model into scope under its simple name.
        // A rule that read only the exact imports would not see it.
        val synthetic =
            """
            package com.singularity.todo.core.seed

            import com.singularity.todo.feature.tasks.domain.model.*

            interface SeedPort {
                fun seed(): Task
            }
            """.trimIndent()

        assertEquals(
            listOf("SeedPort.seed() [Task]"),
            offendersIn(synthetic),
            "the rule did not see a model that the file imported with a star — the " +
                "name is in scope just the same",
        )
    }

    @Test
    fun `a model brought in by an aliased import is a model`() {
        // 'import ...Task as WorkItem' binds another name to the model. A rule that
        // looked for the name 'Task' in the text would find nothing at all.
        val synthetic =
            """
            package com.singularity.todo.core.seed

            import com.singularity.todo.feature.tasks.domain.model.Task as WorkItem

            interface SeedPort {
                fun seed(): WorkItem
            }
            """.trimIndent()

        assertEquals(
            listOf("SeedPort.seed() [Task]"),
            offendersIn(synthetic),
            "the rule did not resolve the import alias — the model is in scope under " +
                "the name the import gave it",
        )
    }

    @Test
    fun `a model named in full is a model`() {
        // The name in full needs no import at all.
        val synthetic =
            """
            package com.singularity.todo.core.seed

            interface SeedPort {
                fun seed(): com.singularity.todo.feature.tasks.domain.model.Task
            }
            """.trimIndent()

        assertEquals(
            listOf("SeedPort.seed() [Task]"),
            offendersIn(synthetic),
            "the rule did not see a model written out in full — the name resolves " +
                "without any import",
        )
    }

    @Test
    fun `a model reached through an aliased package is a model`() {
        // 'import ...domain.model as models' and then 'models.Task': the qualifier is a
        // name the file gave to a package, and the model is behind it.
        val synthetic =
            """
            package com.singularity.todo.core.seed

            import com.singularity.todo.feature.tasks.domain.model as models

            interface SeedPort {
                fun seed(): models.Task
            }
            """.trimIndent()

        assertEquals(
            listOf("SeedPort.seed() [Task]"),
            offendersIn(synthetic),
            "the rule did not resolve the aliased package — the name the file gave it " +
                "says what the qualifier stands for, and the model is behind it",
        )
    }

    @Test
    fun `a public typealias publishes the model it aliases and every use of it`() {
        // The alias is the way around: the declaration names the model, and every
        // declaration that returns the alias publishes the model behind it.
        val synthetic =
            """
            package com.singularity.todo.core.seed

            import com.singularity.todo.feature.tasks.domain.model.Task

            typealias CoreTask = Task

            interface SeedPort {
                fun seed(): CoreTask
            }
            """.trimIndent()

        assertEquals(
            listOf("CoreTask [Task]", "SeedPort.seed() [Task]"),
            offendersIn(synthetic),
            "the rule did not resolve the typealias — neither the alias that publishes " +
                "the model nor the declaration that returns it was found",
        )
    }

    @Test
    fun `a constructor parameter publishes the model it names`() {
        // 'val' or not: the parameter of a constructor is in the constructor's
        // signature, and the signature is what the outside world calls.
        val synthetic =
            """
            package com.singularity.todo.core.seed

            import com.singularity.todo.feature.tasks.domain.model.Task

            class CoreHolder(val task: Task)

            class CoreReader(task: Task)
            """.trimIndent()

        assertEquals(
            listOf("CoreHolder(Task) [Task]", "CoreReader(Task) [Task]"),
            offendersIn(synthetic),
            "the rule read only the properties of a constructor and not its plain " +
                "parameters — both are in the signature the caller sees",
        )
    }

    @Test
    fun `a secondary constructor publishes the model it names`() {
        val synthetic =
            """
            package com.singularity.todo.core.seed

            import com.singularity.todo.feature.tasks.domain.model.Task

            class CoreHolder {
                constructor(task: Task)
            }
            """.trimIndent()

        assertEquals(
            listOf("CoreHolder.secondary(Task) [Task]"),
            offendersIn(synthetic),
            "the rule read only the primary constructor — a secondary constructor " +
                "is a signature the outside world calls just the same",
        )
    }

    @Test
    fun `a generic bound publishes the model it names`() {
        val synthetic =
            """
            package com.singularity.todo.core.seed

            import com.singularity.todo.feature.tasks.domain.model.Task

            fun <T : Task> process(value: T) = Unit
            """.trimIndent()

        assertEquals(
            listOf("process(T) [Task]"),
            offendersIn(synthetic),
            "the rule did not read the type-parameter bounds — 'fun <T : Task>' " +
                "publishes a task as plainly as 'fun find(): Task' does",
        )
    }

    @Test
    fun `a where clause bound publishes the model it names`() {
        // The same bound in the other spelling: 'fun <T> process(value: T) where T : Task'.
        // A rule that read only the inline bound would leave this one as a door.
        val synthetic =
            """
            package com.singularity.todo.core.seed

            import com.singularity.todo.feature.tasks.domain.model.Task

            fun <T> process(value: T) where T : Task = Unit
            """.trimIndent()

        assertEquals(
            listOf("process(T) [Task]"),
            offendersIn(synthetic),
            "the rule read only the inline type-parameter bound — a `where` clause " +
                "states the same bound in the other spelling, and it publishes the " +
                "model just as much",
        )
    }

    @Test
    fun `an internal declaration is published API`() {
        val synthetic =
            """
            package com.singularity.todo.core.seed

            import com.singularity.todo.feature.tasks.domain.model.Task

            internal fun seed(): Task = error("not called")
            """.trimIndent()

        assertEquals(
            listOf("seed() [Task]"),
            offendersIn(synthetic),
            "the rule read 'internal' as hidden — a core package that hands a model " +
                "to the rest of the module speaks the feature's vocabulary already",
        )
    }

    @Test
    fun `an extension property publishes the model it extends`() {
        // 'val Task.dueLabel: String' — the receiver of an extension property is
        // published just as much as the receiver of an extension function.
        val synthetic =
            """
            package com.singularity.todo.core.seed

            import com.singularity.todo.feature.tasks.domain.model.Task

            val Task.dueLabel: String get() = ""
            """.trimIndent()

        assertEquals(
            listOf("Task.dueLabel [Task]"),
            offendersIn(synthetic),
            "the rule read the type of a property but not its receiver — an " +
                "extension property on a feature model publishes that model",
        )
    }

    @Test
    fun `a type that only shares a simple name with a model is not a model`() {
        // The other side of the rule: a core type called 'Task' is a core type.
        val synthetic =
            """
            package com.singularity.todo.core.search

            import com.singularity.todo.core.other.Task

            interface SearchTextIndex {
                fun find(): Task
            }
            """.trimIndent()

        assertEquals(
            emptyList(),
            offendersIn(synthetic),
            "the rule matched the simple name and reported a core type of the same " +
                "name — the name means what the import says it means",
        )
    }

    @Test
    fun `a typealias bounded by a model publishes the model`() {
        // 'typealias Bounded<T : Task> = T' names the model nowhere but in the
        // bound: the target is a type parameter. A rule that read only the target
        // would call this alias innocent.
        val synthetic =
            """
            package com.singularity.todo.core.seed

            import com.singularity.todo.feature.tasks.domain.model.Task

            typealias Bounded<T : Task> = T
            """.trimIndent()

        assertEquals(
            listOf("Bounded [Task]"),
            offendersIn(synthetic),
            "the rule read only the type a typealias stands for — the bound of the " +
                "alias's own type parameter publishes the model just as much",
        )
    }

    @Test
    fun `a generic extension publishes the model its receiver is bounded by`() {
        // 'fun <T : Task> T.process()' — the receiver is a type parameter, and the
        // model sits in the bound. The same bound on an extension property is the
        // same publication.
        val synthetic =
            """
            package com.singularity.todo.core.seed

            import com.singularity.todo.feature.tasks.domain.model.Task

            fun <T : Task> T.process(): String = ""

            val <T : Task> T.label: String get() = ""
            """.trimIndent()

        assertEquals(
            listOf("T.process() [Task]", "T.label [Task]"),
            offendersIn(synthetic),
            "the rule did not read the bound of a generic extension — a receiver " +
                "bounded by a model publishes that model, be the extension a " +
                "function or a property",
        )
    }

    @Test
    fun `a new overload of an allowed declaration is not excused`() {
        // The exception names a signature, not a name: the next overload of the same
        // function is a different declaration and a different debt.
        val synthetic =
            """
            package com.singularity.todo.core.database

            import com.singularity.todo.feature.tags.TagId
            import com.singularity.todo.feature.tasks.domain.model.Task
            import com.singularity.todo.feature.tasks.domain.model.TaskId

            class TaskEntity

            fun TaskEntity.toTask(
                tags: List<TagId> = emptyList(),
                blockedBy: Set<TaskId> = emptySet(),
                followsUp: Set<TaskId> = emptySet(),
            ): Task = error("not called")

            fun TaskEntity.toTask(entity: TaskEntity): Task = error("not called")
            """.trimIndent()
        val source =
            CoreSource(
                path = "core-database/commonMain/com/singularity/todo/core/database/Mappers.kt",
                text = synthetic,
            )
        val scan = coreFeatureModelScan(listOf(source), listOf(source))
        val offenders = scan.offendersIn(source)

        assertEquals(
            listOf("TaskEntity.toTask(List<TagId>, Set<TaskId>, Set<TaskId>)"),
            offenders.filter { isAllowed(it, allowlist) }.map { it.signature },
            "the exception named the wrong declaration — the allowed signature is " +
                "not the one the allowlist holds",
        )
        assertEquals(
            listOf("TaskEntity.toTask(TaskEntity)"),
            offenders.filterNot { isAllowed(it, allowlist) }.map { it.signature },
            "the new overload was excused by an exception that names another " +
                "signature — an exception has to be pinned to a declaration",
        )
    }

    @Test
    fun `every allowlist entry names a declaration that still owes the debt`() {
        // An entry that names a declaration which no longer declares a feature model
        // is debt that was paid without the entry being removed — and the next reader
        // trusts the list. The entry goes when the declaration is fixed.
        val scan = realScan()
        val offenders = coreSources().flatMap { source -> scan.offendersIn(source) }
        val missing =
            allowlist.flatMap { (path, entries) ->
                entries
                    .filterNot { entry ->
                        val signature = entry.substringBefore("|")
                        val model = entry.substringAfter("|")
                        offenders.any { it.path == path && it.signature == signature && it.model == model }
                    }.map { entry -> path + ": " + entry }
            }

        assertTrue(
            missing.isEmpty(),
            "these allowlist entries name a declaration that no longer declares a " +
                "feature model: " + missing.joinToString() + ". Remove the entry, or " +
                "point it at the declaration that does.",
        )
    }

    @Test
    fun `every allowlist entry names a file that exists`() {
        // The allowlist is keyed by the path the scan produces: the module, the
        // source set and the path of the file inside it. A key that names nothing
        // on disk is an entry that excuses nothing and hides the next one.
        val missing =
            allowlist.keys.filterNot { path ->
                fileOf(path)?.isFile == true
            }

        assertTrue(
            missing.isEmpty(),
            "these allowlist entries name a file that is not on disk: " +
                missing.joinToString() + ". The key is the module, the source set and " +
                "the path inside the source root — as the scan builds it.",
        )
    }

    @Test
    fun `the scan reads a core file at all`() {
        assertTrue(
            coreSources().isNotEmpty(),
            "the scan found no core source to read — the roots the build declares are " +
                "not where this test expects them, and a scan over nothing reports green",
        )
    }

    @Test
    fun `the scan reads every source set it names`() {
        // A root the build does not hand over is a root that is silently not scanned:
        // the scan reports green over less code, and nobody notices.
        val missing = roots.filter { System.getProperty(it.property) == null }.map { it.property }

        assertTrue(
            missing.isEmpty(),
            "the build did not hand over these source roots, so the scan skipped them: " +
                missing.joinToString() + ". Declare them in shared/build.gradle.kts.",
        )
    }

    @Test
    fun `every source set the rule names has core sources to read`() {
        // A root that is handed over and then reads nothing is a root that was
        // renamed, moved or emptied: the scan reads over it and reports green.
        // The name in the list is a claim about what is read, so it has to hold.
        val silent =
            sourceSets()
                .filter { it.sources.isEmpty() }
                .map { it.root.module + "/" + it.root.sourceSet }

        assertTrue(
            silent.isEmpty(),
            "these source sets are named by the rule and read nothing: " +
                silent.joinToString() + ". Either the tree moved — point the root at " +
                "its new home — or the source set holds no core package, and the " +
                "name has no business in the list.",
        )
    }

    // ── the scan ──────────────────────────────────────────────────────────────────

    /**
     * A source root the scan reads: the module it belongs to, the source set inside
     * it, and the system property the build hands that root over under.
     *
     * The property is named, not derived: the build says where each tree is, and a
     * tree the build does not name is a tree the scan cannot see.
     */
    private data class Root(val module: String, val sourceSet: String, val property: String)

    /** Every source root of the modules where the application meets the core. */
    private val roots =
        listOf(
            Root("shared", "commonMain", "commonMain.root"),
            Root("shared", "jvmMain", "jvmMain.root"),
            Root("shared", "androidMain", "androidMain.root"),
            Root("shared", "jvmAndroidMain", "jvmAndroidMain.root"),
            Root("core-domain", "commonMain", "coreDomain.root"),
            Root("core-database", "commonMain", "coreDatabase.root"),
            Root("core-database", "jvmMain", "coreDatabaseJvmMain.root"),
            Root("core-database", "androidMain", "coreDatabaseAndroidMain.root"),
        )

    /**
     * The core packages that may not publish a feature model: the file, and the
     * declarations in it that are allowed to name one.
     *
     * The entry is a *signature* — the name of the declaration, its receiver, its
     * parameters and the model it is allowed to name — so a new overload of the same
     * function is a new finding and not a covered one.
     *
     * - 'core/database/Mappers.kt' — the entity-to-model mapping. It converts a row
     *   into the model the feature owns; it does not define a contract in the
     *   feature's words. Owned by the epic #3510.
     * - 'core/seed/SeedTaskWriter.kt' — the seed's write port, which writes the rows
     *   a fixture asks for. Owned by #3507 (the seed orchestration moves out of core).
     * - 'core/tree/Cascade.kt' — the generic traversal and the task/project extension
     *   in one file. Owned by #3509.
     */
    private val allowlist =
        mapOf(
            "core-database/commonMain/com/singularity/todo/core/database/Mappers.kt" to
                setOf(
                    "projectWithInheritance(ProjectDao, ProjectInheritedTagGroupDao, String, String)|Project",
                    "replaceInheritedTagGroups(ProjectInheritedTagGroupDao, Project)|Project",
                    "TaskEntity.toTask(List<TagId>, Set<TaskId>, Set<TaskId>)|Task",
                    "ProjectEntity.toProject()|Project",
                ),
            "shared/commonMain/com/singularity/todo/core/seed/SeedTaskWriter.kt" to
                setOf("SeedTaskWriter.writeFixtures(List<Task>)|Task"),
            "shared/commonMain/com/singularity/todo/core/tree/Cascade.kt" to
                setOf(
                    "Task.cascadeProjectColor(List<Task>, List<Project>)|Task",
                    "Task.cascadeProjectColor(List<Task>, List<Project>)|Project",
                ),
        )

    /** True when [offender] names a declaration the allowlist excuses. */
    private fun isAllowed(
        offender: CoreFeatureModelOffender,
        allowlist: Map<String, Set<String>>,
    ): Boolean = allowlist[offender.path]?.contains(offender.signature + "|" + offender.model) == true

    /** The scan over the core sources of the tree, with the tree's typealiases indexed. */
    private fun realScan(): CoreFeatureModelScan = coreFeatureModelScan(coreSources(), aliasSources())

    /** Every core source of the modules where the application meets the core. */
    private fun coreSources(): List<CoreSource> = sourceSets().flatMap { it.sources }

    /**
     * The core sources of every source set the rule names, one entry per root.
     *
     * The root is kept with its sources, because a root that yields nothing is a
     * root that is scanned over nothing — and a scan over nothing reports green.
     */
    private fun sourceSets(): List<SourceSet> =
        roots
            .mapNotNull { root ->
                val kotlinRoot = System.getProperty(root.property)?.let { File(it) } ?: return@mapNotNull null
                val directory = File(kotlinRoot, "com/singularity/todo/core")
                val sources =
                    if (!directory.isDirectory) {
                        emptyList()
                    } else {
                        directory
                            .walkTopDown()
                            .filter { it.isFile && it.extension == "kt" }
                            .map { it.toSource(root, kotlinRoot) }
                            .toList()
                    }
                SourceSet(root, kotlinRoot, sources)
            }

    /** A source set the rule reads: the root it was named by, and its core sources. */
    private data class SourceSet(val root: Root, val kotlinRoot: File, val sources: List<CoreSource>)

    /**
     * The files that declare a typealias, anywhere under the roots the rule names.
     *
     * A typealias is resolved in the scope of the file that declares it, so the index
     * has to reach the whole tree and not only the core packages — and the files are
     * picked by their text, because a file without the word declares no alias.
     */
    private fun aliasSources(): List<CoreSource> =
        roots.flatMap { root ->
            val kotlinRoot = System.getProperty(root.property)?.let { File(it) } ?: return@flatMap emptyList()
            kotlinRoot
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .filter { it.readText().contains("typealias") }
                .map { it.toSource(root, kotlinRoot) }
                .toList()
        }

    /**
     * The file an allowlist key names, or null when the key names nothing.
     *
     * The key is the module, the source set and the path of the file inside it —
     * the path the scan builds. Reading it back is what makes the key a path and
     * not a string that looks like one.
     */
    private fun fileOf(key: String): File? {
        val parts = key.split("/")
        if (parts.size < 3) return null
        val module = parts[0]
        val sourceSet = parts[1]
        val relative = parts.drop(2).joinToString("/")
        val root = roots.firstOrNull { it.module == module && it.sourceSet == sourceSet } ?: return null
        val kotlinRoot = System.getProperty(root.property)?.let { File(it) } ?: return null
        return File(kotlinRoot, relative)
    }

    private fun File.toSource(
        root: Root,
        kotlinRoot: File,
    ): CoreSource =
        CoreSource(
            path =
                root.module + "/" + root.sourceSet + "/" +
                    path.replace('\\', '/').removePrefix(kotlinRoot.path.replace('\\', '/') + "/"),
            text = readText(),
        )

    /** The offenders of a synthetic core file, as the rule would report them. */
    private fun offendersIn(text: String): List<String> {
        val source = CoreSource(path = "Synthetic.kt", text = text)
        val scan = coreFeatureModelScan(listOf(source), listOf(source))
        return scan.offendersIn(source).map { it.signature + " [" + it.model + "]" }
    }
}
