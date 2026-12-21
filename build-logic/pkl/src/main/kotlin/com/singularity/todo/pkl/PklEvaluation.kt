package com.singularity.todo.pkl

import java.io.File

/**
 * One evaluation of a configuration: the modules, the approved environment
 * and the rules that guard them.
 *
 * The rules are checked BEFORE the evaluator starts: a secret that reaches
 * the evaluator has already reached the output, the diagnostics and the build
 * cache.
 */
internal class PklEvaluation(
    val modulesDir: File,
    val rootModule: String,
    allowlist: File,
    approvedEnvironment: Map<String, String>,
    localValues: Map<String, String> = emptyMap(),
    private val cli: PklCli,
) {
    /**
     * EVERY module of the configuration, in every directory of it: a module
     * under `parts/` is part of the configuration, and the secret scan and
     * the generator have to see it.
     *
     * Only files whose REAL path stays inside the real root of the
     * configuration are kept: a symbolic link that points outside the root
     * never enters the list, and nothing is read before its real path has
     * been checked against that root. A lexical check would not be enough,
     * because it does not resolve symbolic links.
     */
    val modules: List<File> =
        run {
            val rootReal =
                try {
                    modulesDir.toPath().toRealPath()
                } catch (error: Exception) {
                    null
                }
            if (rootReal == null) {
                emptyList()
            } else {
                modulesDir
                    .walkTopDown()
                    .filter { candidate ->
                        if (!candidate.isFile || candidate.extension != "pkl") {
                            return@filter false
                        }
                        val real =
                            try {
                                candidate.toPath().toRealPath()
                            } catch (error: Exception) {
                                return@filter false
                            }
                        real.startsWith(rootReal)
                    }.sortedBy { it.path }
                    .toList()
            }
        }

    /** The module the evaluation evaluates. */
    val rootModuleFile: File = File(modulesDir, rootModule)

    /** The approved variables, as the repository declares them. */
    val approved: List<ApprovedVariable> = PklPolicy.readAllowlist(allowlist.readText(), allowlist.path)

    /**
     * The values of the approved variables, as the build finds them.
     *
     * The environment first, the checkout's own file second, and the absence
     * of a value last — and the absence is an EMPTY value, so that a module
     * may declare an optional one.
     */
    val values: Map<String, String> =
        PklPolicy.collectValues(approved, approvedEnvironment, localValues)

    init {
        if (modules.isEmpty()) {
            throw PklPolicyException("$modulesDir: the configuration directory holds no Pkl module")
        }
        if (rootModuleFile !in modules) {
            throw PklPolicyException(
                "$rootModuleFile: the root module of the configuration is not in $modulesDir",
            )
        }
    }

    /** The evaluator, as it is run. */
    fun cli(): PklCli = cli

    /**
     * The rules, checked before anything runs.
     *
     * The value of an approved variable is checked the same way the
     * declarations are: the classification says what a variable is FOR; it
     * does not make a key-shaped value a public identifier.
     */
    fun check() {
        val secretValues = PklPolicy.findSecretValues(values)
        if (secretValues.isNotEmpty()) {
            throw PklPolicyException(secretValues.joinToString("\n"))
        }
        val secrets = modules.flatMap { PklPolicy.findSecretDeclarations(it) }
        if (secrets.isNotEmpty()) {
            throw PklPolicyException(secrets.joinToString("\n"))
        }
    }
}
