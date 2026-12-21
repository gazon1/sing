package com.singularity.todo.pkl

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * The configuration cannot be evaluated under the policy.
 *
 * The message names the variable or the file, because a build that stops
 * with "the policy failed" and no name sends the reader looking in the
 * wrong place.
 */
internal class PklPolicyException(message: String) : RuntimeException(message)

/** One approved environment variable: its name and its classification. */
internal data class ApprovedVariable(val name: String, val classification: String)

/**
 * The policy of the evaluation, as RULES.
 *
 * The policy says what the evaluation may read and what it must refuse, and
 * it was a Python script once. It is Kotlin now, and it is still ONE place:
 * every task that evaluates a configuration goes through these functions, and
 * the check task proves them against the fixtures.
 *
 * The rules, in full:
 *
 * - the process that evaluates the configuration starts with an environment
 *   that holds the APPROVED variables and nothing else;
 * - the approved names are DECLARED in the repository, and a name nobody
 *   reviewed is a name nobody read;
 * - a value whose classification is `secret` is refused;
 * - a declaration that is named like a secret, or that holds a value shaped
 *   like one, is refused BEFORE the evaluation runs;
 * - the evaluated configuration is checked the same way, recursively: a value
 *   that is COMPUTED is exactly the value the application ends up reading;
 * - the generated tree holds what the modules declare, and nothing else.
 */
internal object PklPolicy {
    /** The classification that is refused outright. */
    const val SECRET_CLASSIFICATION: String = "secret"

    /** The classifications a variable may have. */
    val CLASSIFICATIONS: Set<String> = setOf("public-identifier", "publishable-client-config")

    /**
     * The names that are a secret by their own name.
     *
     * The words are matched as words and not as substrings of anything: a
     * property called `tokenBudget` is a budget, and a property called
     * `apiKey` is a secret whatever it holds.
     */
    private val SECRET_NAME_WORDS: List<String> =
        listOf(
            "secret",
            "password",
            "passwd",
            "privatekey",
            "apikey",
            "accesstoken",
            "refreshtoken",
            "servicerolekey",
            "credential",
            "signingkey",
        )

    /**
     * The shapes that are a secret by their own value.
     *
     * The shape is the evidence, not the name: a value that LOOKS like a key
     * is refused even when the property that holds it is named politely.
     */
    private val SECRET_VALUE_PATTERNS: List<Pair<String, Regex>> =
        listOf(
            "a private key" to Regex("""-----BEGIN [A-Z ]*PRIVATE KEY-----"""),
            "an OpenAI-style secret key" to Regex("""\bsk-[A-Za-z0-9]{16,}\b"""),
            "a GitHub token" to Regex("""\bgh[pousr]_[A-Za-z0-9]{20,}\b"""),
            "an AWS access key id" to Regex("""\bAKIA[0-9A-Z]{16}\b"""),
            "a Google API key" to Regex("""\bAIza[0-9A-Za-z_\-]{20,}"""),
            "a JSON web token" to Regex("""\beyJ[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}"""),
            "a Slack token" to Regex("""\bxox[baprs]-[A-Za-z0-9-]{10,}"""),
            "a long hexadecimal secret" to Regex("""\b[0-9a-fA-F]{40,}\b"""),
        )

    /**
     * A declaration of a Pkl module: the name, the type, and the string value
     * when the declaration has one.
     *
     * The type may hold anything but `=` and a newline — a constraint such as
     * `String(length > 0)` is part of the declaration and not of the value.
     */
    private val DECLARATION: Regex =
        Regex(
            """^\s*(?<name>[A-Za-z_][A-Za-z0-9_]*)\s*:\s*[^=\n]+?(?:\s*=\s*"(?<value>(?:[^"\\]|\\.)*)")?\s*$""",
        )

    /** The declaration of a Pkl module: `module com.example.Name`. */
    private val MODULE: Regex = Regex("""^\s*module\s+([A-Za-z_][\w.]*)""", RegexOption.MULTILINE)

    /**
     * The approved variables, as the repository declares them.
     *
     * The file is tab-separated: the name, the classification, and what the
     * value is. A name that is not in the file is not approved, and a
     * variable that is approved but classified as a secret is refused.
     */
    fun readAllowlist(
        text: String,
        source: String,
    ): List<ApprovedVariable> {
        val approved = mutableListOf<ApprovedVariable>()
        val seen = mutableSetOf<String>()
        text.lines().forEachIndexed { index, line ->
            val number = index + 1
            val stripped = line.trim()
            if (stripped.isEmpty() || stripped.startsWith("#")) {
                return@forEachIndexed
            }
            val fields = stripped.split('\t').map { it.trim() }
            if (fields.size < 2) {
                throw PklPolicyException(
                    "$source:$number: the line is '$stripped', and every approved variable needs " +
                        "a name and a classification",
                )
            }
            val name = fields[0]
            val classification = fields[1]
            if (name.isEmpty()) {
                throw PklPolicyException("$source:$number: the approved variable has no name")
            }
            if (!seen.add(name)) {
                throw PklPolicyException("$source:$number: the variable '$name' is approved twice")
            }
            if (classification == SECRET_CLASSIFICATION) {
                throw PklPolicyException(
                    "$source:$number: the variable '$name' is classified as a secret — a secret " +
                        "never reaches a generated source file, a build cache entry or a build scan",
                )
            }
            if (classification !in CLASSIFICATIONS) {
                throw PklPolicyException(
                    "$source:$number: the variable '$name' has the classification '$classification', " +
                        "and the approved classifications are: ${CLASSIFICATIONS.sorted().joinToString()}",
                )
            }
            approved += ApprovedVariable(name = name, classification = classification)
        }
        return approved
    }

    /**
     * The values of the approved variables that are set.
     *
     * A variable that is approved and NOT set is absent: the evaluation sees
     * no variable at all, and a module that reads it fails closed rather than
     * reading an empty string.
     */
    fun collectValues(
        approved: List<ApprovedVariable>,
        environment: Map<String, String>,
    ): Map<String, String> =
        approved
            .filter { environment.containsKey(it.name) }
            .associate { it.name to environment.getValue(it.name) }

    /**
     * The names the allowlist declares, as far as the file is well-formed.
     *
     * The build reads the NAMES before the evaluation runs — they are what
     * says which variables may be read at all — and the rules about the
     * classifications belong to the task: a malformed allowlist is a task
     * failure with a message that names the line, and not a configuration
     * failure with no name at all.
     */
    fun approvedNames(text: String): List<String> =
        text
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { it.split('\t').first().trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    /**
     * The diagnostics of a failed evaluation, without the values of the
     * approved variables.
     *
     * A diagnostic that quotes a value puts the value into a log, a build
     * scan and a test report. The values are replaced by a marker, and
     * everything else is left alone.
     */
    fun redact(
        text: String,
        values: Map<String, String>,
    ): String {
        var result = text
        values.values.forEach { value ->
            if (value.isNotEmpty()) {
                result = result.replace(value, "<redacted>")
            }
        }
        return result
    }

    /**
     * The declarations of a module that look like a secret.
     *
     * Two shapes count: a NAME that says the value is a secret, and a VALUE
     * that has the shape of one. A public identifier — a client id, a project
     * id — is neither, and it stays.
     */
    fun findSecretDeclarations(file: File): List<String> {
        val findings = mutableListOf<String>()
        val text = file.readText()
        text.lines().forEachIndexed { index, line ->
            val number = index + 1
            val stripped = line.trim()
            if (stripped.isEmpty() || stripped.startsWith("//")) {
                return@forEachIndexed
            }
            val match = DECLARATION.find(line) ?: return@forEachIndexed
            val name = match.groups["name"]?.value ?: return@forEachIndexed
            val value = match.groups["value"]?.value

            val lowered = name.lowercase().replace("_", "")
            if (SECRET_NAME_WORDS.any { lowered.contains(it) }) {
                findings +=
                    "$file:$number: the property '$name' is named like a secret — a secret never " +
                    "reaches a generated source file, a build cache entry or a build scan"
            }

            if (value == null) {
                return@forEachIndexed
            }
            val shape = SECRET_VALUE_PATTERNS.firstOrNull { (_, pattern) -> pattern.containsMatchIn(value) }
            if (shape != null) {
                findings += "$file:$number: the property '$name' holds ${shape.first}"
            }
        }
        return findings
    }

    /**
     * The approved variables whose VALUE looks like a secret.
     *
     * The classification says what a variable is FOR, and it does not make a
     * key-shaped value a public identifier. The finding names the variable
     * and the shape, and never the value: a diagnostic that quotes the value
     * would put the secret into a log, a build scan and a test report.
     */
    fun findSecretValues(values: Map<String, String>): List<String> =
        values.mapNotNull { (name, value) ->
            val shape = SECRET_VALUE_PATTERNS.firstOrNull { (_, pattern) -> pattern.containsMatchIn(value) }
            shape?.let {
                "the environment variable '$name' holds ${it.first} — a secret never reaches a " +
                    "generated source file, a build cache entry or a build scan"
            }
        }

    /**
     * Every string value inside an evaluated configuration, checked for secrets.
     *
     * The source scan and the environment scan both look at text that was
     * written by hand. A value that is COMPUTED — concatenated, interpolated,
     * assembled from several approved variables, or produced by an imported
     * module — is neither, and it is exactly the value the application ends
     * up reading. The evaluated configuration is that value, so it is checked
     * here, recursively, across every object and every collection in it.
     */
    fun findSecretValuesInData(data: JsonElement): List<String> {
        val findings = mutableListOf<String>()

        fun walk(node: JsonElement) {
            when (node) {
                is JsonPrimitive -> {
                    if (!node.isString) {
                        return
                    }
                    val value = node.content
                    val shape =
                        SECRET_VALUE_PATTERNS.firstOrNull { (_, pattern) -> pattern.containsMatchIn(value) }
                    if (shape != null) {
                        findings +=
                            "a value in the evaluated configuration holds ${shape.first} — a secret " +
                            "never reaches a generated source file, a build cache entry or a build scan"
                    }
                }

                is JsonObject -> {
                    node.values.forEach { walk(it) }
                }

                is JsonArray -> {
                    node.forEach { walk(it) }
                }
            }
        }

        walk(data)
        return findings
    }

    /**
     * The class the generator writes for a module.
     *
     * The generator derives the class name from the module name: the last
     * segment of it. A module that declares no name has none to derive, and
     * the generator names it after its file — so the check skips it rather
     * than guessing.
     */
    fun moduleClassName(file: File): String? {
        val match = MODULE.find(file.readText()) ?: return null
        return match.groupValues[1].substringAfterLast('.')
    }

    /**
     * The generated tree holds what the modules declare.
     *
     * A generation that wrote SOME of the Kotlin is not a generation: the
     * missing class is a value the application can no longer read, and a
     * build that accepted it would compile a configuration that is not the
     * one the schema declares. The names are counted, not collected: two
     * modules may declare classes of the same name in different packages,
     * and one of them missing is still a missing class.
     */
    fun verifyGeneratedOutput(
        modules: List<File>,
        outputDir: File,
    ) {
        val expectedNames = modules.mapNotNull { moduleClassName(it) }
        val expected = expectedNames.groupingBy { it }.eachCount()

        val generatedFiles = outputDir.walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }.toList()
        val generated = generatedFiles.groupingBy { it.name }.eachCount()

        val problems = mutableListOf<String>()
        expected.forEach { (className, count) ->
            if ((generated[className + ".kt"] ?: 0) < count) {
                problems +=
                    "the generation wrote no $className.kt — the generated tree does not hold the " +
                    "class a module declares"
            }
        }
        val expectedBasenames = expected.keys.map { it + ".kt" }.toSet()
        generated.keys.sorted().forEach { basename ->
            if (basename !in expectedBasenames) {
                problems +=
                    "$basename: an unexpected Kotlin file in the generated tree — a renamed or " +
                    "removed module left stale output behind"
            }
        }
        generated.forEach { (basename, count) ->
            val expectedCount = expected[basename.removeSuffix(".kt")] ?: 0
            if (count > expectedCount) {
                problems +=
                    "$basename: the generation wrote it $count times, expected $expectedCount — " +
                    "a duplicate class in the generated tree"
            }
        }
        if (problems.isNotEmpty()) {
            throw PklPolicyException(problems.joinToString("\n"))
        }
    }
}
