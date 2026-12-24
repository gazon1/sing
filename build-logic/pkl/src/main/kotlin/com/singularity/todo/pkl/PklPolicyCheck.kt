package com.singularity.todo.pkl

import java.io.File
import java.nio.file.Files

/** One fixture, one expectation. */
internal class Scenario(
    val name: String,
    val fixture: String,
    val allowlist: String,
    val environment: Map<String, String>,
    val succeeds: Boolean,
    /** The strings the diagnostics have to name — the module, the property. */
    val diagnosticsMention: List<String> = emptyList(),
    /** The strings the diagnostics must NOT contain. */
    val diagnosticsExclude: List<String> = emptyList(),
    /** The strings the evaluated output have to contain. */
    val outputContains: List<String> = emptyList(),
    /** The files of the fixture directory the scenario copies into the root. */
    val companions: List<String> = emptyList(),
    /** A Pkl module next to the configuration root, outside it. */
    val outsideModule: Boolean = false,
    /** A symlink INSIDE the configuration root that points at the module outside it. */
    val symlink: Boolean = false,
)

/** One generation, one expectation about the tree it writes. */
internal class CodegenScenario(
    val name: String,
    val fixture: String,
    val succeeds: Boolean,
    /** The file the output directory holds BEFORE the run. */
    val staleFile: String? = null,
    /** The output has to hold no generated Kotlin at all. */
    val outputMustBeEmpty: Boolean = false,
    /** The files of the fixture directory the scenario copies into the root. */
    val companions: List<String> = emptyList(),
    /** A Pkl module next to the configuration root, outside it. */
    val outsideModule: Boolean = false,
    /** A symlink inside the configuration root that points at the module outside it. */
    val symlink: Boolean = false,
    /** The generated files the tree has to hold. */
    val generatedFiles: List<String> = emptyList(),
)

/**
 * The policy of the evaluation, proven against the fixtures.
 *
 * The scenarios are the two halves of a contract:
 *
 * - the positive ones — a module that is valid evaluates, an approved
 *   variable reaches the output, the one allowed property is readable;
 * - the negative ones — an unapproved variable is invisible, a system
 *   property is refused, a package module is refused, a file outside the
 *   configuration root is refused, a malformed module fails with diagnostics
 *   that name it, a property that is named like a secret is refused, a value
 *   that has the shape of one is refused;
 * - the generated tree — a declaration that was removed leaves no Kotlin
 *   behind, and a failed generation leaves no output that could be mistaken
 *   for a complete one.
 *
 * The positive scenarios are what make the negative ones mean something: a
 * policy that refuses everything passes every refusal.
 */
internal object PklPolicyCheck {
    /** The variable the positive environment scenario uses, and its value. */
    private const val APPROVED_VARIABLE = "APPROVED_FIXTURE_ID"
    private const val APPROVED_VALUE = "fixture-approved-value"
    private const val UNAPPROVED_VARIABLE = "UNAPPROVED_FIXTURE_ID"
    private const val UNAPPROVED_VALUE = "fixture-unapproved-value-must-not-leak"

    /**
     * The value of an APPROVED variable that has the shape of a secret. The
     * classification says what a variable is for; it does not make a
     * key-shaped value a public identifier.
     */
    private const val SECRET_SHAPED_VALUE = "sk-0123456789abcdef01234567"

    /** The allowlist of the positive scenario: one name, one classification. */
    private val APPROVED_ALLOWLIST = "$APPROVED_VARIABLE\tpublic-identifier\tthe fixture identifier\n"

    /** The allowlist of the negative scenarios: nothing is approved. */
    private val EMPTY_ALLOWLIST = "# nothing is approved\n"

    /** The module next to the configuration root: the one the escapes name. */
    private val OUTSIDE_MODULE =
        """
        module com.singularity.todo.core.config.Outside

        value: String = "outside-the-root"
        """.trimIndent() + "\n"

    /** The scenarios of the evaluation. */
    val SCENARIOS: List<Scenario> =
        listOf(
            Scenario(
                name = "a valid module evaluates",
                fixture = "Valid.pkl",
                allowlist = EMPTY_ALLOWLIST,
                environment = emptyMap(),
                succeeds = true,
                outputContains = listOf("gpt-4o-mini"),
            ),
            Scenario(
                name = "an approved variable reaches the output",
                fixture = "ApprovedEnv.pkl",
                allowlist = APPROVED_ALLOWLIST,
                environment = mapOf(APPROVED_VARIABLE to APPROVED_VALUE),
                succeeds = true,
                outputContains = listOf(APPROVED_VALUE),
            ),
            Scenario(
                name = "the one allowed property is readable",
                fixture = "AllowedProp.pkl",
                allowlist = EMPTY_ALLOWLIST,
                environment = emptyMap(),
                succeeds = true,
            ),
            Scenario(
                name = "an unapproved variable is invisible",
                fixture = "UnapprovedEnv.pkl",
                allowlist = EMPTY_ALLOWLIST,
                environment = mapOf(UNAPPROVED_VARIABLE to UNAPPROVED_VALUE),
                succeeds = false,
                diagnosticsMention = listOf(UNAPPROVED_VARIABLE),
                diagnosticsExclude = listOf(UNAPPROVED_VALUE),
            ),
            Scenario(
                name = "an approved variable whose value is shaped like a secret is refused",
                fixture = "ApprovedEnv.pkl",
                allowlist = APPROVED_ALLOWLIST,
                environment = mapOf(APPROVED_VARIABLE to SECRET_SHAPED_VALUE),
                succeeds = false,
                diagnosticsMention = listOf(APPROVED_VARIABLE),
                diagnosticsExclude = listOf(SECRET_SHAPED_VALUE),
            ),
            Scenario(
                name = "a system property is refused",
                fixture = "ForbiddenProp.pkl",
                allowlist = EMPTY_ALLOWLIST,
                environment = emptyMap(),
                succeeds = false,
                diagnosticsMention = listOf("prop"),
            ),
            Scenario(
                name = "a package module is refused",
                fixture = "ForbiddenPackage.pkl",
                allowlist = EMPTY_ALLOWLIST,
                environment = emptyMap(),
                succeeds = false,
                diagnosticsMention = listOf("package://"),
            ),
            Scenario(
                name = "a file outside the configuration root is refused",
                fixture = "OutOfRoot.pkl",
                allowlist = EMPTY_ALLOWLIST,
                environment = emptyMap(),
                succeeds = false,
                diagnosticsMention = listOf("outside.txt"),
            ),
            Scenario(
                name = "an import inside the configuration root resolves",
                fixture = "NestedImport.pkl",
                allowlist = EMPTY_ALLOWLIST,
                environment = emptyMap(),
                succeeds = true,
                outputContains = listOf("nested-import-value"),
                companions = listOf("parts/Helper.pkl"),
            ),
            Scenario(
                name = "a Pkl module outside the configuration root is refused",
                fixture = "OutOfRootModule.pkl",
                allowlist = EMPTY_ALLOWLIST,
                environment = emptyMap(),
                succeeds = false,
                diagnosticsMention = listOf("Outside.pkl", "root directory"),
                outsideModule = true,
            ),
            Scenario(
                name = "a Pkl module behind a symlink out of the root is refused",
                fixture = "SymlinkEscape.pkl",
                allowlist = EMPTY_ALLOWLIST,
                environment = emptyMap(),
                succeeds = false,
                diagnosticsMention = listOf("Outside.pkl", "root directory"),
                symlink = true,
            ),
            Scenario(
                name = "an empty endpoint fails the evaluation with the property",
                fixture = "EmptyEndpoint.pkl",
                allowlist = EMPTY_ALLOWLIST,
                environment = emptyMap(),
                succeeds = false,
                diagnosticsMention = listOf("EmptyEndpoint", "openAiBaseUrl"),
            ),
            Scenario(
                name = "a required value that nothing provides fails with the property",
                fixture = "MissingRequired.pkl",
                allowlist = EMPTY_ALLOWLIST,
                environment = emptyMap(),
                succeeds = false,
                diagnosticsMention = listOf("MissingRequired", "id"),
            ),
            Scenario(
                name = "a malformed module fails with the module name",
                fixture = "Malformed.pkl",
                allowlist = EMPTY_ALLOWLIST,
                environment = emptyMap(),
                succeeds = false,
                diagnosticsMention = listOf("Malformed"),
            ),
            Scenario(
                name = "a value of the wrong type fails with the property",
                fixture = "WrongType.pkl",
                allowlist = EMPTY_ALLOWLIST,
                environment = emptyMap(),
                succeeds = false,
                diagnosticsMention = listOf("WrongType", "id"),
            ),
            Scenario(
                name = "a property named like a secret is refused",
                fixture = "SecretName.pkl",
                allowlist = EMPTY_ALLOWLIST,
                environment = emptyMap(),
                succeeds = false,
                diagnosticsMention = listOf("SecretName", "apiKey"),
            ),
            Scenario(
                name = "a value shaped like a secret is refused",
                fixture = "SecretValue.pkl",
                allowlist = EMPTY_ALLOWLIST,
                environment = emptyMap(),
                succeeds = false,
                diagnosticsMention = listOf("SecretValue", "defaultModelId"),
            ),
        )

    /** The scenarios of the generation. */
    val CODEGEN_SCENARIOS: List<CodegenScenario> =
        listOf(
            CodegenScenario(
                name = "the generated tree carries no stale Kotlin",
                fixture = "Valid.pkl",
                succeeds = true,
                staleFile = "Stale.kt",
            ),
            CodegenScenario(
                name = "a failed generation leaves no complete output",
                fixture = "Malformed.pkl",
                succeeds = false,
                outputMustBeEmpty = true,
            ),
            CodegenScenario(
                name = "an import inside the configuration root generates",
                fixture = "NestedImport.pkl",
                succeeds = true,
                companions = listOf("parts/Helper.pkl"),
                generatedFiles = listOf("NestedImport.kt", "Helper.kt"),
            ),
            CodegenScenario(
                name = "a Pkl module outside the configuration root is refused",
                fixture = "OutOfRootModule.pkl",
                succeeds = false,
                outsideModule = true,
                outputMustBeEmpty = true,
            ),
            CodegenScenario(
                name = "a Pkl module behind a symlink out of the root is refused",
                fixture = "SymlinkEscape.pkl",
                succeeds = false,
                symlink = true,
                outputMustBeEmpty = true,
            ),
        )

    /** The sequence of two generations: a module that is replaced by another one. */
    data class SequenceScenario(
        val name: String,
        val first: String,
        val second: String,
        val firstClass: String,
        val secondClass: String,
    )

    val SEQUENCE_SCENARIOS: List<SequenceScenario> =
        listOf(
            SequenceScenario(
                name = "a removed module leaves no Kotlin behind",
                first = "sequence/First.pkl",
                second = "sequence/Second.pkl",
                firstClass = "First",
                secondClass = "Second",
            ),
        )

    /**
     * The scenarios, run against the fixtures.
     *
     * The failures are returned and not thrown: every scenario runs, so that
     * one broken rule does not hide the others.
     */
    fun run(
        fixtures: File,
        cli: PklCli,
        workspace: File,
    ): List<String> {
        val failures = mutableListOf<String>()
        SCENARIOS.forEach { scenario ->
            val failure = checkScenario(scenario, fixtures, cli, workspace)
            if (failure != null) {
                failures += failure
            }
        }
        CODEGEN_SCENARIOS.forEach { scenario ->
            val failure = checkCodegenScenario(scenario, fixtures, cli, workspace)
            if (failure != null) {
                failures += failure
            }
        }
        SEQUENCE_SCENARIOS.forEach { scenario ->
            val failure = checkCodegenSequence(scenario, fixtures, cli, workspace)
            if (failure != null) {
                failures += failure
            }
        }
        return failures
    }

    /** Run one scenario and return what is wrong with it, if anything is. */
    private fun checkScenario(
        scenario: Scenario,
        fixtures: File,
        cli: PklCli,
        workspace: File,
    ): String? {
        val fixture = File(fixtures, scenario.fixture)
        if (!fixture.isFile) {
            return "${scenario.name}: the fixture ${fixture.path} of the scenario is missing"
        }
        val room = File(workspace, "scenario")
        room.deleteRecursively()
        room.mkdirs()
        val root =
            buildRoot(room, fixtures, scenario.fixture, scenario.companions, scenario.outsideModule, scenario.symlink)
        // The file the out-of-root scenario tries to read: it EXISTS, so the
        // refusal is about the ROOT and not about a missing file.
        File(room, "outside.txt").writeText("outside the root\n")
        val allowlist = File(room, "approved-environment.tsv")
        allowlist.writeText(scenario.allowlist)
        val output = File(room, "evaluated.json")

        val result = evaluate(scenario, root, allowlist, cli, output)
        if (result.succeeded != scenario.succeeds) {
            val verdict = if (scenario.succeeds) "succeeded and should not have" else "failed and should not have"
            return "${scenario.name}: the evaluation $verdict\n${result.diagnostics.trim()}"
        }
        if (scenario.succeeds) {
            if (result.evaluated.isBlank()) {
                return "${scenario.name}: the evaluation succeeded and wrote no output"
            }
        }
        scenario.diagnosticsMention.forEach { needle ->
            if (!result.diagnostics.contains(needle)) {
                return "${scenario.name}: the diagnostics do not name '$needle'\n${result.diagnostics.trim()}"
            }
        }
        scenario.diagnosticsExclude.forEach { needle ->
            if (result.diagnostics.contains(needle)) {
                return "${scenario.name}: the diagnostics contain the value '$needle'"
            }
        }
        scenario.outputContains.forEach { needle ->
            if (!result.evaluated.contains(needle)) {
                return "${scenario.name}: the output does not contain '$needle'"
            }
        }
        return null
    }

    /** One evaluation, as it happened: whether it worked, and what it said. */
    private class EvaluationResult(val succeeded: Boolean, val evaluated: String, val diagnostics: String)

    /**
     * The evaluation of one scenario, through the policy of the plugin.
     *
     * The scenario runs the SAME code the task runs: the allowlist, the
     * secret scan, the sanitized environment and the official CLI. A check
     * that ran a copy of the rules would prove that the copy works.
     */
    private fun evaluate(
        scenario: Scenario,
        root: File,
        allowlist: File,
        cli: PklCli,
        output: File,
    ): EvaluationResult =
        try {
            val evaluation =
                PklEvaluation(
                    modulesDir = root,
                    rootModule = scenario.fixture,
                    allowlist = allowlist,
                    approvedEnvironment = scenario.environment,
                    cli = cli,
                )
            evaluation.check()
            val outcome = evaluation.cli().evaluate(evaluation.rootModuleFile, root, output, evaluation.values)
            if (outcome.exitCode != 0) {
                EvaluationResult(false, "", outcome.diagnostics)
            } else {
                val findings = PklPolicy.findSecretValuesInData(PklJson.parse(output))
                if (findings.isNotEmpty()) {
                    EvaluationResult(false, "", findings.joinToString("\n"))
                } else {
                    EvaluationResult(true, output.readText(), outcome.diagnostics)
                }
            }
        } catch (error: PklPolicyException) {
            EvaluationResult(false, "", error.message ?: "")
        }

    /** Run one generation and return what is wrong with it, if anything is. */
    private fun checkCodegenScenario(
        scenario: CodegenScenario,
        fixtures: File,
        cli: PklCli,
        workspace: File,
    ): String? {
        val fixture = File(fixtures, scenario.fixture)
        if (!fixture.isFile) {
            return "${scenario.name}: the fixture ${fixture.path} of the scenario is missing"
        }
        val room = File(workspace, "codegen")
        room.deleteRecursively()
        room.mkdirs()
        val root =
            buildRoot(room, fixtures, scenario.fixture, scenario.companions, scenario.outsideModule, scenario.symlink)
        val allowlist = File(room, "approved-environment.tsv")
        allowlist.writeText(EMPTY_ALLOWLIST)
        val output = File(room, "generated")
        output.mkdirs()
        if (scenario.staleFile != null) {
            // The stale Kotlin of a declaration that was removed: it compiles,
            // and the application can still use it.
            File(output, scenario.staleFile).writeText("package stale\nclass Stale {}\n")
        }

        val result = generate(scenario.fixture, root, allowlist, cli, output)
        if (result.succeeded != scenario.succeeds) {
            val verdict = if (scenario.succeeds) "succeeded and should not have" else "failed and should not have"
            return "${scenario.name}: the generation $verdict\n${result.diagnostics.trim()}"
        }
        if (scenario.staleFile != null) {
            if (File(output, scenario.staleFile).exists()) {
                return "${scenario.name}: the stale Kotlin '${scenario.staleFile}' survived the generation — " +
                    "a declaration that was removed leaves Kotlin that still compiles"
            }
            if (result.generated.isEmpty()) {
                return "${scenario.name}: the generation wrote no Kotlin at all"
            }
        }
        if (scenario.outputMustBeEmpty && result.generated.isNotEmpty()) {
            return "${scenario.name}: the failed generation left ${result.generated.size} generated file(s) " +
                "behind — a partial output must not look like a complete one"
        }
        scenario.generatedFiles.forEach { name ->
            if (name !in result.generated) {
                return "${scenario.name}: the generation wrote no $name — the generated tree does not hold " +
                    "the class the module declares"
            }
        }
        return null
    }

    /** One generation, as it happened. */
    private class GenerationResult(val succeeded: Boolean, val diagnostics: String, val generated: List<String>)

    /**
     * One generation, through the policy of the plugin.
     *
     * The generation is written to a staging tree and published after it is
     * complete — the same way the task does it — so that a failed generation
     * leaves no Kotlin behind that could be mistaken for a complete one.
     */
    private fun generate(
        rootModule: String,
        root: File,
        allowlist: File,
        cli: PklCli,
        output: File,
    ): GenerationResult {
        val staging = PklFiles.stagingOf(output)
        staging.deleteRecursively()
        staging.mkdirs()
        return try {
            val evaluation =
                PklEvaluation(
                    modulesDir = root,
                    rootModule = rootModule,
                    allowlist = allowlist,
                    approvedEnvironment = emptyMap(),
                    cli = cli,
                )
            evaluation.check()
            val outcome = evaluation.cli().codegen(evaluation.modules, root, staging, evaluation.values)
            if (outcome.exitCode != 0) {
                GenerationResult(false, outcome.diagnostics, emptyList())
            } else {
                File(staging, "resources").deleteRecursively()
                val generated =
                    staging
                        .walkTopDown()
                        .filter {
                            it.isFile &&
                                it.name.endsWith(
                                    ".kt",
                                )
                        }.map { it.name }
                        .sorted()
                        .toList()
                PklFiles.publish(staging, output)
                GenerationResult(true, outcome.diagnostics, generated)
            }
        } catch (error: PklPolicyException) {
            GenerationResult(false, error.message ?: "", emptyList())
        }
    }

    /**
     * Two generations of the same tree, one after the other.
     *
     * The first generation writes the Kotlin of a module; the module is then
     * removed and replaced by another one, and the second generation runs
     * against the SAME output directory. What the first generation left
     * behind has to be gone.
     */
    private fun checkCodegenSequence(
        scenario: SequenceScenario,
        fixtures: File,
        cli: PklCli,
        workspace: File,
    ): String? {
        val first = File(fixtures, scenario.first)
        val second = File(fixtures, scenario.second)
        listOf(first, second).forEach { source ->
            if (!source.isFile) {
                return "${scenario.name}: the fixture ${source.path} of the scenario is missing"
            }
        }
        val room = File(workspace, "sequence")
        room.deleteRecursively()
        room.mkdirs()
        val root = File(room, "root")
        root.mkdirs()
        val allowlist = File(room, "approved-environment.tsv")
        allowlist.writeText(EMPTY_ALLOWLIST)
        val output = File(room, "generated")
        output.mkdirs()

        first.copyTo(File(root, first.name), overwrite = true)
        val firstRun = generate(first.name, root, allowlist, cli, output)
        if (!firstRun.succeeded) {
            return "${scenario.name}: the first generation failed\n${firstRun.diagnostics.trim()}"
        }
        val firstFiles =
            output
                .walkTopDown()
                .filter {
                    it.isFile && it.name.endsWith(".kt")
                }.map { it.relativeTo(output).path }
                .toList()

        File(root, first.name).delete()
        second.copyTo(File(root, second.name), overwrite = true)
        val secondRun = generate(second.name, root, allowlist, cli, output)
        if (!secondRun.succeeded) {
            return "${scenario.name}: the second generation failed\n${secondRun.diagnostics.trim()}"
        }
        val secondFiles =
            output
                .walkTopDown()
                .filter {
                    it.isFile && it.name.endsWith(".kt")
                }.map { it.relativeTo(output).path }
                .toList()

        if (firstFiles.none { it.endsWith("${scenario.firstClass}.kt") }) {
            return "${scenario.name}: the first generation wrote no ${scenario.firstClass}.kt — the scenario " +
                "proves nothing about a tree that was never generated"
        }
        if (secondFiles.none { it.endsWith("${scenario.secondClass}.kt") }) {
            return "${scenario.name}: the second generation wrote no ${scenario.secondClass}.kt"
        }
        if (secondFiles.any { it.endsWith("${scenario.firstClass}.kt") }) {
            return "${scenario.name}: the second generation left the Kotlin of the removed module behind — " +
                "a declaration that was removed still compiles"
        }
        // The package of the removed module is gone as well: a renamed package
        // leaves a directory behind, and the directory is what a compiler reads.
        val stalePackage = firstFiles.firstOrNull { it.contains('/') }?.substringBeforeLast('/', "")
        if (stalePackage != null && stalePackage.isNotEmpty() && secondFiles.any { it.startsWith("$stalePackage/") }) {
            return "${scenario.name}: the second generation left the package '$stalePackage' behind — " +
                "a renamed package leaves Kotlin behind"
        }
        return null
    }

    /**
     * The configuration root of a scenario, with everything it needs.
     *
     * The root holds the fixture of the scenario and the modules it imports
     * from INSIDE the root. The module OUTSIDE the root is created next to it,
     * and the symlink that points at it is created inside the root: an import
     * that names a path inside the root and reaches outside it is the escape
     * the symlink scenario is about.
     */
    private fun buildRoot(
        workspace: File,
        fixtures: File,
        fixtureName: String,
        companions: List<String>,
        outsideModule: Boolean,
        symlink: Boolean,
    ): File {
        val root = File(workspace, "root")
        root.mkdirs()
        val fixture = File(fixtures, fixtureName)
        if (!fixture.isFile) {
            throw PklPolicyException("${fixture.path}: the fixture of the scenario is missing")
        }
        fixture.copyTo(File(root, fixture.name), overwrite = true)

        companions.forEach { companion ->
            val source = File(fixtures, companion)
            if (!source.isFile) {
                throw PklPolicyException("${source.path}: the companion of the scenario is missing")
            }
            val target = File(root, companion)
            target.parentFile?.mkdirs()
            source.copyTo(target, overwrite = true)
        }

        val outside = File(workspace, "outside")
        if (outsideModule || symlink) {
            outside.mkdirs()
            File(outside, "Outside.pkl").writeText(OUTSIDE_MODULE)
        }
        if (symlink) {
            val link = File(root, "escape")
            Files.deleteIfExists(link.toPath())
            Files.createSymbolicLink(link.toPath(), outside.toPath())
        }
        return root
    }
}
