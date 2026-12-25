package com.singularity.todo.arch

import com.lemonappdev.konsist.api.Konsist
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The navigation boundary, as something a build can fail on.
 *
 * ## The boundary
 *
 * Sing has two navigation levels, and they are deliberately different:
 *
 * - **intra-feature** — a screen inside a nested graph navigates within that graph
 *   through its own typed navigator (`LocalTasksNavigator`, `LocalProjectsNavigator`,
 *   `LocalNotesNavigator`, `LocalAgendaNavigator`, …);
 * - **cross-feature** — a screen that needs another feature's destination uses the
 *   app-level callback, `LocalAppNavigator`.
 *
 * Both are sanctioned. What is *not* sanctioned is a feature screen reaching into the
 * Navigation 3 runtime: holding a `NavBackStack`, adding to it, or reading `Nav3State`.
 * That is the level where "how does Navigation 3 store a stack" stops being a
 * screen author's business — and it is the level where a mistake is invisible in a
 * code review, because the import looks like any other import.
 *
 * ## What this test does *not* forbid
 *
 * The navigation infrastructure itself is allowed the Navigation 3 runtime — it has
 * to be:
 *
 * - the `feature/nav` package and everything under it — the route keys, the state,
 *   the policy, the entry contributors;
 * - the `feature/<feature>/presentation/nav` package of every feature and
 *   everything under it — the graph, the typed navigator it provides, the feature's
 *   deep-link matcher;
 * - the app shell (`App.kt`, the `shell` package, the platform shells) — it owns
 *   the outer display.
 *
 * A graph is not a screen: it *is* navigation infrastructure, and a rule that
 * prohibited it would prohibit the architecture instead of protecting it.
 *
 * ## How a use is found
 *
 * By the *use*, not by the import. A file can name the Navigation 3 runtime in
 * full — `androidx.navigation3.runtime.NavBackStack<NavKey>` — and need no import
 * at all; an import can hide behind an alias — `import …NavBackStack as Stack` —
 * and the alias changes nothing about what the file reaches for. A gate that
 * watched the import list would see neither, and the boundary would be a
 * convention with a test on top of it.
 *
 * So the rule reads the syntax tree ([KotlinReferences]): the imports, the names
 * written in full, and the package the file declares. A comment is not a use,
 * and a string is not a use — the parser knows the difference, and a scanner
 * that removed comments with a regular expression would not.
 */
@Tag("fast")
class NavigationBoundaryTest {
    @Test
    fun `feature UI does not depend on the Navigation 3 runtime`() {
        val offenders = violations(ProductionSources.all())

        assertTrue(
            offenders.isEmpty(),
            "Feature UI reached into the navigation infrastructure. A screen navigates " +
                "through its feature's typed navigator (`LocalTasksNavigator.openDetail(…)`) " +
                "or through `LocalAppNavigator` for a cross-feature destination; the " +
                "Navigation 3 stack belongs to the graph and the shell:\n" +
                offenders.joinToString("\n") { "  - $it" },
        )
    }

    /**
     * The rule has to fire on a plain import.
     *
     * The obvious door: the type is imported by name and used by name.
     */
    @Test
    fun `the rule refuses an imported Navigation 3 type in a feature screen`() {
        val offenders =
            violations(
                listOf(
                    source(
                        path = "feature/tasks/presentation/screen/HypotheticalScreen.kt",
                        text =
                            """
                            package com.singularity.todo.feature.tasks.presentation.screen

                            import androidx.navigation3.runtime.NavBackStack
                            import androidx.navigation3.runtime.NavKey

                            fun navigate(stack: NavBackStack<NavKey>) = stack
                            """.trimIndent(),
                    ),
                ),
            )

        assertEquals(
            2,
            offenders.size,
            "the rule must refuse the imported stack and the imported key — " +
                "otherwise the check over the real tree passes for the wrong reason: $offenders",
        )
    }

    /**
     * The door the import list cannot see: the name written in full.
     *
     * No import, no alias — a type named in full is a use, and the import list
     * says nothing about it. This is the bypass the rule has to close.
     */
    @Test
    fun `the rule refuses a fully qualified Navigation 3 reference without an import`() {
        val offenders =
            violations(
                listOf(
                    source(
                        path = "feature/tasks/presentation/screen/HypotheticalScreen.kt",
                        text =
                            """
                            package com.singularity.todo.feature.tasks.presentation.screen

                            fun navigate(stack: androidx.navigation3.runtime.NavBackStack<Any>) = stack
                            """.trimIndent(),
                    ),
                ),
            )

        assertEquals(
            1,
            offenders.size,
            "a fully qualified reference is a use — the rule must refuse it without " +
                "an import to point at: $offenders",
        )
        assertTrue(
            offenders.single().contains("androidx.navigation3.runtime.NavBackStack"),
            "the refusal must name the offending type: $offenders",
        )
    }

    /**
     * The door the import list sees but misreads: the alias.
     *
     * An aliased import is an import, and the alias changes nothing about what
     * the file reaches for.
     */
    @Test
    fun `the rule refuses an aliased import of a forbidden type`() {
        val offenders =
            violations(
                listOf(
                    source(
                        path = "feature/tasks/presentation/screen/HypotheticalScreen.kt",
                        text =
                            """
                            package com.singularity.todo.feature.tasks.presentation.screen

                            import androidx.navigation3.runtime.NavBackStack as Stack

                            fun navigate(stack: Stack<Any>) = stack
                            """.trimIndent(),
                    ),
                ),
            )

        assertEquals(
            1,
            offenders.size,
            "an alias hides the name, not the dependency — the rule must refuse it: $offenders",
        )
    }

    /**
     * The app's own stack-mutating types, named in full.
     *
     * The forbidden list is a list of exact names, and a name written in full is
     * a use of one of them — whether it is read or called.
     */
    @Test
    fun `the rule refuses a fully qualified use of an app level navigation type`() {
        val offenders =
            violations(
                listOf(
                    source(
                        path = "feature/tasks/presentation/screen/HypotheticalScreen.kt",
                        text =
                            """
                            package com.singularity.todo.feature.tasks.presentation.screen

                            fun read(): Any = com.singularity.todo.feature.nav.Nav3State
                            """.trimIndent(),
                    ),
                ),
            )

        assertEquals(
            1,
            offenders.size,
            "the app's own navigation types are forbidden in feature UI however they " +
                "are named: $offenders",
        )
        assertTrue(
            offenders.single().contains("com.singularity.todo.feature.nav.Nav3State"),
            "the refusal must name the offending type: $offenders",
        )
    }

    /**
     * The control for the exemptions: the sanctioned paths must stay allowed.
     *
     * A rule that refuses everything is as useless as one that accepts everything.
     */
    @Test
    fun `the sanctioned navigation paths stay allowed`() {
        val offenders =
            violations(
                listOf(
                    // Intra-feature: a screen uses its own typed navigator.
                    source(
                        path = "feature/tasks/presentation/screen/HypotheticalScreen.kt",
                        text =
                            """
                            package com.singularity.todo.feature.tasks.presentation.screen

                            import com.singularity.todo.feature.tasks.presentation.nav.TasksNavigator

                            fun open(navigator: TasksNavigator) = navigator.openDetail(1L)
                            """.trimIndent(),
                    ),
                    // Cross-feature: a screen uses the app-level callback.
                    source(
                        path = "feature/tasks/presentation/screen/HypotheticalScreen.kt",
                        text =
                            """
                            package com.singularity.todo.feature.tasks.presentation.screen

                            import com.singularity.todo.feature.nav.LocalAppNavigator

                            fun open(navigator: LocalAppNavigator) = navigator.navigate(1L)
                            """.trimIndent(),
                    ),
                    // The graph itself: the typed navigator owns the stack it navigates.
                    source(
                        path = "feature/tasks/presentation/nav/TasksNavigator.kt",
                        text =
                            """
                            package com.singularity.todo.feature.tasks.presentation.nav

                            import androidx.navigation3.runtime.NavBackStack

                            fun navigate(stack: NavBackStack<Any>) = stack
                            """.trimIndent(),
                    ),
                    // The navigation infrastructure: the state and the stacks it owns.
                    source(
                        path = "feature/nav/Nav3State.kt",
                        text =
                            """
                            package com.singularity.todo.feature.nav

                            import androidx.navigation3.runtime.NavBackStack
                            import com.singularity.todo.feature.nav.Nav3State

                            fun navigate(stack: NavBackStack<Any>): Nav3State = Nav3State()
                            """.trimIndent(),
                    ),
                ),
            )

        assertEquals(
            emptyList(),
            offenders,
            "the sanctioned navigation paths must not be refused: $offenders",
        )
    }

    /**
     * The rule over real files, not only over snippets.
     *
     * The fixtures are files on disk that never compile — they exist to be
     * wrong — and they are read by the same reading the production scan uses.
     * A rule that only fires on a snippet it built itself proves nothing about
     * the tree.
     */
    @Test
    fun `the rule refuses the real files that reach the navigation infrastructure`() {
        val offenders = violations(fixtureSources())

        listOf(
            "FullyQualifiedNavBackStackFixture",
            "AliasedNavBackStackFixture",
            "ImportedNavBackStackFixture",
            "FullyQualifiedNav3StateFixture",
            "WildcardAppNavigationImportFixtureTest",
            "WildcardAppNavBackStackFixtureTest",
            "WildcardLocalScopeLeakFixtureTest",
            "WildcardLocalDeclarationAfterUseFixtureTest",
            "WildcardConstructorParameterFixtureTest",
            "WildcardOwnInitializerFixtureTest",
        ).forEach { fixture ->
            assertTrue(
                offenders.any { offender -> offender.contains(fixture) },
                "the fixture `$fixture was not caught — the rule reads real files, and " +
                    "the file is the one that breaks the rule: $offenders",
            )
        }

        listOf(
            "LocalAppNavigatorFixture",
            "TypedFeatureNavigatorFixture",
            "NavigationInfrastructureFixture",
            "FeatureGraphFixture",
            "WildcardLocalAppNavigatorFixtureTest",
            "WildcardMentionOnlyFixtureTest",
            "WildcardLocalDeclarationFixtureTest",
            "WildcardLocalScopeShadowFixtureTest",
            "WildcardLocalDeclarationBeforeUseFixtureTest",
            "WildcardConstructorPropertyFixtureTest",
            "WildcardLambdaParameterFixtureTest",
            "WildcardForParameterFixtureTest",
            "WildcardCatchParameterFixtureTest",
            "WildcardLocalFunctionRecursionFixtureTest",
            "WildcardExplicitImportTypeOverrideFixtureTest",
            "WildcardExplicitImportFunctionOverrideFixtureTest",
        ).forEach { fixture ->
            assertTrue(
                offenders.none { offender -> offender.contains(fixture) },
                "the fixture `$fixture was refused — it is one of the sanctioned paths: $offenders",
            )
        }
    }

    /**
     * A declaration shadows an import only where the declaration is visible.
     *
     * A class declared inside a function is visible inside that function. A use
     * of the same name outside it reaches for the import, and the import is the
     * app's own navigation core — so the gate has to refuse it. A gate that
     * subtracts the file's declared names from the file's uses would call the
     * file clean, because the name is declared *somewhere* in it.
     */
    @Test
    fun `a local declaration does not hide a forbidden use outside its own scope`() {
        val offenders =
            violations(
                fixtureSources().filter { source ->
                    source.path.contains("WildcardLocalScopeLeakFixtureTest")
                },
            )

        assertEquals(
            1,
            offenders.size,
            "a declaration inside another function does not shadow the import here — " +
                "the rule must refuse the use: $offenders",
        )
        assertTrue(
            offenders.single().contains("com.singularity.todo.feature.nav.Nav3State"),
            "the refusal must name the offending type: $offenders",
        )
    }

    /**
     * The control for the shadow: inside its own scope the declaration is the
     * file's own type, and the use is not a use of the imported symbol.
     */
    @Test
    fun `a local declaration shadows the import inside its own scope`() {
        val offenders =
            violations(
                fixtureSources().filter { source ->
                    source.path.contains("WildcardLocalScopeShadowFixtureTest")
                },
            )

        assertEquals(
            emptyList(),
            offenders,
            "inside the scope of the declaration the name is the file's own: $offenders",
        )
    }

    /**
     * The order of the declaration matters.
     *
     * A declaration of a block is visible from the point it is made to the end
     * of the block — not above it. A use that stands above the declaration
     * reaches for the import, and the import is the app's own navigation core —
     * so the gate has to refuse it. A gate that reads a block's declarations
     * without their order calls the file clean, because the name is declared
     * *somewhere* in the block.
     */
    @Test
    fun `a local declaration below the use does not shadow it`() {
        val offenders =
            violations(
                fixtureSources().filter { source ->
                    source.path.contains("WildcardLocalDeclarationAfterUseFixtureTest")
                },
            )

        assertEquals(
            1,
            offenders.size,
            "a declaration made below the use is not visible there — the rule must " +
                "refuse the call: $offenders",
        )
        assertTrue(
            offenders.single().contains("com.singularity.todo.feature.nav.rememberAppNavBackStack"),
            "the refusal must name the offending function: $offenders",
        )
    }

    /**
     * The control for the order: a declaration made above the use shadows it.
     */
    @Test
    fun `a local declaration above the use shadows it`() {
        val offenders =
            violations(
                fixtureSources().filter { source ->
                    source.path.contains("WildcardLocalDeclarationBeforeUseFixtureTest")
                },
            )

        assertEquals(
            emptyList(),
            offenders,
            "the declaration is visible where the use stands — the name is the file's own: $offenders",
        )
    }

    /**
     * A constructor parameter is not a property of the class.
     *
     * A plain parameter lives in the constructor's own scope; a member function
     * does not see it, so the name there still reaches for the star import — and
     * the app's own stack factory is a use the gate has to refuse.
     */
    @Test
    fun `a plain constructor parameter does not shadow the import in a member function`() {
        val offenders =
            violations(
                fixtureSources().filter { source ->
                    source.path.contains("WildcardConstructorParameterFixtureTest")
                },
            )

        assertEquals(
            1,
            offenders.size,
            "a plain constructor parameter is not visible in the member function — the " +
                "rule must refuse the call: $offenders",
        )
        assertTrue(
            offenders.single().contains("com.singularity.todo.feature.nav.rememberAppNavBackStack"),
            "the refusal must name the offending function: $offenders",
        )
    }

    /**
     * The control for the parameter: a `val`/`var` one is a property, and the
     * whole class sees it.
     */
    @Test
    fun `a constructor property shadows the import in the class`() {
        val offenders =
            violations(
                fixtureSources().filter { source ->
                    source.path.contains("WildcardConstructorPropertyFixtureTest")
                },
            )

        assertEquals(
            emptyList(),
            offenders,
            "a constructor property is the class's own — the name is not a use of the " +
                "imported symbol: $offenders",
        )
    }

    /**
     * A lambda names its parameters too.
     *
     * The parameter is visible in the lambda's body and nowhere else, so the
     * name in the body is the lambda's own — the import is shadowed there.
     */
    @Test
    fun `a lambda parameter shadows the import inside the lambda`() {
        val offenders =
            violations(
                fixtureSources().filter { source ->
                    source.path.contains("WildcardLambdaParameterFixtureTest")
                },
            )

        assertEquals(
            emptyList(),
            offenders,
            "the name inside the lambda is the lambda parameter's own — the import is " +
                "shadowed there: $offenders",
        )
    }

    /**
     * A loop names its parameter too.
     *
     * The parameter is visible in the loop's body and nowhere else, so the name
     * in the body is the loop's own — the import is shadowed there.
     */
    @Test
    fun `a loop parameter shadows the import inside the loop`() {
        val offenders =
            violations(
                fixtureSources().filter { source ->
                    source.path.contains("WildcardForParameterFixtureTest")
                },
            )

        assertEquals(
            emptyList(),
            offenders,
            "the name inside the loop is the loop parameter's own — the import is " +
                "shadowed there: $offenders",
        )
    }

    /**
     * A catch clause names its parameter too.
     *
     * The parameter is visible in the clause's body and nowhere else, so the
     * name in the body is the clause's own — the import is shadowed there.
     */
    @Test
    fun `a catch parameter shadows the import inside the catch clause`() {
        val offenders =
            violations(
                fixtureSources().filter { source ->
                    source.path.contains("WildcardCatchParameterFixtureTest")
                },
            )

        assertEquals(
            emptyList(),
            offenders,
            "the name inside the catch clause is the clause parameter's own — the " +
                "import is shadowed there: $offenders",
        )
    }

    /**
     * A declaration is not in reach inside its own initializer.
     *
     * The compiler agrees: in `val rememberAppNavBackStack =
     * rememberAppNavBackStack(start)` the call reaches for the imported
     * function, because the local variable is only in scope below its own
     * declaration. A gate that reads the declaration as a shadow there calls the
     * file clean — and the app's own stack factory goes unnoticed.
     */
    @Test
    fun `a declaration does not shadow the import inside its own initializer`() {
        val offenders =
            violations(
                fixtureSources().filter { source ->
                    source.path.contains("WildcardOwnInitializerFixtureTest")
                },
            )

        assertEquals(
            1,
            offenders.size,
            "the call inside the initializer reaches for the import — the rule must " +
                "refuse it: $offenders",
        )
        assertTrue(
            offenders.single().contains("com.singularity.todo.feature.nav.rememberAppNavBackStack"),
            "the refusal must name the offending function: $offenders",
        )
    }

    /**
     * The door the import list cannot see: the star import.
     *
     * A star import names a package, not a symbol — `com.singularity.todo.feature.nav.*`
     * matches none of the forbidden names, and the symbol the file then uses is
     * written bare. The import list therefore says nothing about the use, and a
     * gate that reads only the imports walks straight through it.
     */
    @Test
    fun `the rule refuses a forbidden app type reached through a star import`() {
        val offenders =
            violations(
                fixtureSources().filter { source ->
                    source.path.contains("WildcardAppNavigationImportFixtureTest")
                },
            )

        assertEquals(
            1,
            offenders.size,
            "a star import carries the forbidden type into the screen — the rule must " +
                "refuse the use, not the import: $offenders",
        )
        assertTrue(
            offenders.single().contains("com.singularity.todo.feature.nav.Nav3State"),
            "the refusal must name the offending type: $offenders",
        )
    }

    /**
     * The same door, for the app's own stack factory.
     *
     * A forbidden function is forbidden by its name, whatever route the name
     * takes to the call.
     */
    @Test
    fun `the rule refuses a forbidden app function reached through a star import`() {
        val offenders =
            violations(
                fixtureSources().filter { source ->
                    source.path.contains("WildcardAppNavBackStackFixtureTest")
                },
            )

        assertEquals(
            1,
            offenders.size,
            "a star import carries the forbidden function into the screen — the rule " +
                "must refuse the call: $offenders",
        )
        assertTrue(
            offenders.single().contains("com.singularity.todo.feature.nav.rememberAppNavBackStack"),
            "the refusal must name the offending function: $offenders",
        )
    }

    /**
     * The control for the star import: the sanctioned path through it stays allowed.
     *
     * The star import is not the offence — the use of a forbidden symbol is. A
     * rule that refused the package would refuse the architecture instead of
     * protecting it.
     */
    @Test
    fun `a star import of the navigation core stays allowed when only sanctioned names are used`() {
        val offenders =
            violations(
                listOf(
                    source(
                        path = "feature/tasks/presentation/screen/HypotheticalScreen.kt",
                        text =
                            """
                            package com.singularity.todo.feature.tasks.presentation.screen

                            import com.singularity.todo.feature.nav.*

                            fun open(navigator: LocalAppNavigator) = navigator.navigate(1L)
                            """.trimIndent(),
                    ),
                ),
            )

        assertEquals(
            emptyList(),
            offenders,
            "the cross-feature path is sanctioned, star import or not: $offenders",
        )
    }

    /**
     * The control for the star import: an explicit import wins over it.
     *
     * In Kotlin an explicit import has priority over a star import — the name
     * belongs to the imported symbol, and the file never reaches for the member
     * of the star-imported package. A gate that matched the short name against
     * the star-imported package would refuse a file that breaks no rule.
     *
     * The rule holds for a type and for a function alike, so the fixtures of
     * both are read here.
     */
    @Test
    fun `an explicit import wins over the star import`() {
        val offenders = violations(fixtureSources().filter { it.path.contains("ExplicitImport") })

        assertEquals(emptyList(), offenders, "the explicit import owns the name: $offenders")
    }

    /**
     * The control for the mention: a name in prose is not a use.
     */
    @Test
    fun `a forbidden name mentioned in a comment or a string is not a use`() {
        val offenders =
            violations(
                listOf(
                    source(
                        path = "feature/tasks/presentation/screen/HypotheticalScreen.kt",
                        text =
                            """
                            package com.singularity.todo.feature.tasks.presentation.screen

                            import com.singularity.todo.feature.nav.*

                            /** Reads the Nav3State — mentioned, never used. */
                            fun label(): String = "Nav3State"
                            """.trimIndent(),
                    ),
                ),
            )

        assertEquals(
            emptyList(),
            offenders,
            "a mention is not a use — a string that holds the name must not be read as one: $offenders",
        )
    }

    /**
     * The control for the shadow: a declaration of the same name is the file's own.
     */
    @Test
    fun `a local declaration of the same name is not a use of the imported one`() {
        val offenders =
            violations(
                listOf(
                    source(
                        path = "feature/tasks/presentation/screen/HypotheticalScreen.kt",
                        text =
                            """
                            package com.singularity.todo.feature.tasks.presentation.screen

                            import com.singularity.todo.feature.nav.*

                            class Nav3State {
                                val value: Int = 0
                            }

                            fun own(): Nav3State = Nav3State()
                            """.trimIndent(),
                    ),
                ),
            )

        assertEquals(
            emptyList(),
            offenders,
            "a declaration shadows the import — the use is the file's own type: $offenders",
        )
    }

    /**
     * The scan has to read the tree it claims to guard.
     *
     * A check over zero files reports green exactly like a check over all of them —
     * so the scan asserts its own subject: the feature tree is there, and the feature
     * screens really do navigate (through the sanctioned paths).
     */
    @Test
    fun `the scan reads the feature tree`() {
        val featureFiles =
            ProductionSources.all().filter { source -> source.packageName.startsWith(FEATURE_ROOT) }

        assertTrue(
            featureFiles.isNotEmpty(),
            "the scan must see the feature tree — otherwise the boundary check above " +
                "passes over nothing",
        )

        val sanctioned =
            featureFiles
                .flatMap { source -> source.references.imports }
                .filter { name ->
                    name == "com.singularity.todo.feature.nav.LocalAppNavigator" ||
                        name.endsWith(".presentation.nav.LocalTasksNavigator") ||
                        name.endsWith(".presentation.nav.LocalProjectsNavigator") ||
                        name.endsWith(".presentation.nav.LocalNotesNavigator") ||
                        name.endsWith(".presentation.nav.LocalAgendaNavigator")
                }

        assertTrue(
            sanctioned.isNotEmpty(),
            "the scan must see the sanctioned navigation paths — a feature screen that " +
                "navigates at all is the subject of this boundary",
        )
    }

    /** The refusals among [sources]: `path: name — why`. */
    private fun violations(sources: List<ProductionSource>): List<String> =
        sources
            .filter { source -> isFeatureUi(source.packageName) }
            .flatMap { source ->
                forbidden(source).map { name ->
                    "${source.path}: $name — ${why(name)}"
                }
            }

    /**
     * The names in [source] the boundary refuses.
     *
     * Two doors, and a use is a use through either of them: the import list,
     * and the names the code writes in full. The alias is not a third door — an
     * aliased import is an import, and the import list already carries the path
     * the alias hides.
     */
    private fun forbidden(source: ProductionSource): List<String> {
        val references = source.references
        val imported = references.imports.filter { path -> isForbidden(path) }
        val qualified = references.qualifiedNames.filter { name -> isForbidden(name) }

        // The star import: the package the file reaches for with a star, and the
        // forbidden member of it the file then uses by its short name. The
        // import list cannot see this — the star names a package, and the use is
        // written bare — but the two halves together say what the file reaches
        // for.
        val star = starViolations(references)

        // The syntax tree names a qualified type twice: once as the whole path
        // (`androidx.navigation3.runtime.NavBackStack`) and once as the package
        // the path is built on (`androidx.navigation3.runtime`). The package is
        // not a second offence — it is the beginning of the first one — so among
        // the names written in full, a name that another name continues is
        // dropped. The imports are not pruned this way: two different imported
        // types of the same package are two offences, not one.
        val pruned =
            qualified.filter { name ->
                qualified.none { other -> other != name && other.startsWith("$name.") }
            }

        return (imported + pruned + star).distinct()
    }

    /**
     * The forbidden symbols a file reaches through a star import.
     *
     * The star import is not the offence — the use of a forbidden symbol is. So
     * the package the star names is matched against the forbidden symbols *of
     * that package* — exactly, because a star import does not bring the members
     * of the packages below it — and the symbol has to be *used* by its short
     * name, and not shadowed by a declaration of the file's own.
     *
     * The forbidden names come from [FORBIDDEN_APP_TYPES] itself: a second list
     * would be a second truth, and the two would drift apart.
     *
     * An explicit import has priority over a star import in Kotlin's own
     * resolution: `import com.singularity.todo.feature.nav.*` and
     * `import some.allowed.types.Nav3State` side by side make `Nav3State` the
     * one of the second import. A file that imports another symbol of the same
     * short name never reaches for the member of the star-imported package —
     * so the use is not a use of the forbidden symbol, and the gate has to leave
     * the file alone.
     */
    private fun starViolations(references: References): List<String> =
        references.starImports.flatMap { packageName ->
            FORBIDDEN_APP_TYPES.filter { forbidden ->
                forbidden.substringBeforeLast(".") == packageName &&
                    references.unqualifiedUses.any { use ->
                        use.name == forbidden.substringAfterLast(".") &&
                            !use.shadowedByDeclaration &&
                            (use.explicitImport == null || use.explicitImport == forbidden)
                    }
            }
        }

    /**
     * Is this name forbidden?
     *
     * A name written in full may carry more than the forbidden name —
     * `…Nav3State.foo()` is a use of `Nav3State` — so the rule matches the name
     * and the names below it, on the segment boundary. The app's own types are
     * matched exactly: `Nav3State` is a prefix of `Nav3StateFactory`, and a
     * prefix rule would refuse the factory too — the kind of rule that looks
     * thorough and is wrong.
     */
    private fun isForbidden(name: String): Boolean {
        if (name == NAV3_ROOT || name.startsWith("$NAV3_ROOT.")) return true

        return FORBIDDEN_APP_TYPES.any { forbidden ->
            name == forbidden || name.startsWith("$forbidden.")
        }
    }

    /**
     * Is this package feature *UI* — a screen, a content block, a host?
     *
     * The navigation infrastructure is not UI, however it is filed:
     * the `feature/nav` package is the app's navigation core, and the
     * `feature/<feature>/presentation/nav` package of a feature is that feature's
     * own graph and typed navigator — the two places that are *supposed* to hold a
     * back stack.
     */
    private fun isFeatureUi(packageName: String): Boolean {
        if (!packageName.startsWith(FEATURE_ROOT)) return false
        if (packageName == FEATURE_NAV || packageName.startsWith("$FEATURE_NAV.")) return false

        return !isFeatureNavPackage(packageName)
    }

    /**
     * Is this the navigation package of a feature?
     *
     * The shape of the package, not a list of the features that exist today: a
     * feature that grows a nav package gets the exemption without a list here
     * having to know about it, and a package that is not navigation infrastructure
     * cannot claim the exemption by being named in a list.
     */
    private fun isFeatureNavPackage(packageName: String): Boolean =
        packageName.endsWith(".presentation.nav") || packageName.contains(".presentation.nav.")

    /** Why the name is refused. */
    private fun why(name: String): String =
        if (name == NAV3_ROOT || name.startsWith("$NAV3_ROOT.")) {
            "the Navigation 3 runtime belongs to the graph and the shell; a screen " +
                "navigates through its feature navigator or `LocalAppNavigator`"
        } else {
            "the app's stack-mutating navigation infrastructure; a screen navigates " +
                "through its feature navigator or `LocalAppNavigator`"
        }

    /** A source, given as the path it is reported under and the code it holds. */
    private fun source(
        path: String,
        text: String,
    ): ProductionSource = ProductionSource(path = path, text = text)

    /**
     * The fixture files, read the way the production scan reads its files.
     *
     * They live outside the Kotlin source path — they exist to be wrong — so
     * they are read from the fixtures root the build declares.
     */
    private fun fixtureSources(): List<ProductionSource> =
        Konsist
            .scopeFromExternalDirectory(fixtureRoot())
            .files
            .map { file -> ProductionSource(path = file.path, text = file.text) }

    /** The directory the navigation fixtures live in. */
    private fun fixtureRoot(): String {
        val root =
            System.getProperty("jvmTestFixtures.root")
                ?: error(
                    "jvmTestFixtures.root system property is not set — " +
                        "see the jvmTest task config in shared/build.gradle.kts",
                )

        return File(root, "arch/navigation").path
    }

    private companion object {
        /** Any type of the Navigation 3 runtime — the whole library, not one package. */
        const val NAV3_ROOT = "androidx.navigation3"

        /** The packages the features live in. */
        const val FEATURE_ROOT = "com.singularity.todo.feature."

        /** The app's navigation core. */
        const val FEATURE_NAV = "com.singularity.todo.feature.nav"

        /**
         * The app's own stack-mutating navigation infrastructure, by exact name.
         *
         * Exact names, not a package prefix: `Nav3State` is a prefix of
         * `Nav3StateFactory`, and a prefix rule would refuse the factory too — the
         * kind of rule that looks thorough and is wrong.
         */
        val FORBIDDEN_APP_TYPES =
            setOf(
                "com.singularity.todo.feature.nav.Nav3State",
                "com.singularity.todo.feature.nav.LocalNav3State",
                "com.singularity.todo.feature.nav.Navigator",
                "com.singularity.todo.feature.nav.AppNavStacks",
                "com.singularity.todo.feature.nav.Nav3SavedState",
                "com.singularity.todo.feature.nav.appNavSavedStateConfig",
                "com.singularity.todo.feature.nav.rememberAppNavBackStack",
            )
    }
}
