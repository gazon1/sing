package com.singularity.todo.pkl

import java.io.File

/**
 * The value channel: the evaluated Pkl configuration, as the Kotlin the
 * application reads.
 *
 * The channel is deliberately narrow, and it is three steps:
 *
 *  1. the build evaluates the Pkl module and writes the result as JSON;
 *  2. the official generator writes the types of the same modules;
 *  3. this channel reads the two and writes ONE Kotlin file — the values, as
 *     constants, and one instance of the generated type.
 *
 * The schema is read from the GENERATED types, not from the Pkl source: the
 * generator is what decides what a Pkl property becomes in Kotlin — the
 * name, the type, the nullability — so reading its output is what keeps the
 * values and the types from drifting apart.
 */
internal object PklValues {
    /** The suffix of the value object of a configuration. */
    private const val VALUES_SUFFIX = "Values"

    /**
     * The scalars the channel carries, and the Kotlin type each one becomes.
     *
     * The Pkl types are String, Int and Boolean; the Kotlin types are what the
     * official generator writes for them (Int becomes Long).
     */
    private val SCALARS: Map<String, String> = mapOf("String" to "String", "Long" to "Long", "Boolean" to "Boolean")

    /** A class declaration in the generated Kotlin: `data class Name(`. */
    private val CLASS: Regex = Regex("""\b(?:data\s+class|class)\s+([A-Za-z_]\w*)\s*\(""")

    /** A property in a generated constructor: `val name: Type`. */
    private val PROPERTY: Regex = Regex("""^\s*val\s+([A-Za-z_]\w*)\s*:\s*([^,]+?)\s*$""", RegexOption.MULTILINE)

    /** The package of the generated file. */
    private val PACKAGE: Regex = Regex("""^package\s+([\w.]+)""", RegexOption.MULTILINE)

    /** One property of a generated class: its name and its Kotlin type. */
    private data class Property(val name: String, val type: String) {
        val nullable: Boolean get() = type.endsWith("?")

        /** The Kotlin type of the value, when the property carries a scalar. */
        val scalar: String? get() = SCALARS[type.removeSuffix("?")]
    }

    /** One generated class: its properties and the classes nested in it. */
    private class Klass {
        lateinit var name: String
        var path: String = ""
        val properties: MutableList<Property> = mutableListOf()
        val nested: MutableMap<String, Klass> = mutableMapOf()
    }

    /** The generated schema: the package, the root class and every class. */
    private class Schema(val packageName: String, val root: Klass, val classes: Map<String, Klass>)

    /**
     * One generated constant: its type, its value, and where it came from.
     *
     * The path is kept because the NAME of a constant is derived from the path
     * of the property that holds the value — and two different paths can want
     * the same name.
     */
    private class Constant(val type: String, val literal: String, val path: String, val value: Any?)

    /** The rendered values: the package they live in, the Kotlin, and its name. */
    internal data class RenderedValues(val packageName: String, val source: String, val objectName: String)

    /**
     * The Kotlin file that carries the evaluated configuration.
     *
     * The rendering happens BEFORE anything is published, so a rendering that
     * fails leaves the previous output alone.
     */
    fun render(
        typesDir: File,
        evaluatedFile: File,
        rootClass: String,
    ): RenderedValues {
        val files =
            if (typesDir.isDirectory) {
                typesDir
                    .walkTopDown()
                    .filter { it.isFile && it.name.endsWith(".kt") }
                    .sortedBy { it.path }
                    .toList()
            } else {
                listOf(typesDir)
            }
        if (files.isEmpty()) {
            throw PklPolicyException("the generated types hold no Kotlin file — the generator wrote nothing")
        }
        val schema = buildSchema(files.map { it to it.readText() }, rootClass)
        val values = PklJson.readObject(evaluatedFile)
        val constants = mutableMapOf<String, Constant>()
        val instance = renderInstance(values, schema.root, emptyList(), schema.root.name, constants, schema, 8)
        // The value API is named after the ROOT CLASS of the configuration:
        // `AppConfig` gives `AppConfigValues`, and a configuration of another
        // name gives its own. A channel that always wrote `AppConfigValues`
        // would be a channel of ONE configuration, and the plugin is not.
        val objectName = rootClass + VALUES_SUFFIX
        return RenderedValues(
            packageName = schema.packageName,
            source = renderFile(schema, instance, constants, objectName),
            objectName = objectName,
        )
    }

    /**
     * Write the rendered Kotlin into [outputDir], and nothing else.
     *
     * The new tree is built in a staging directory on the same filesystem,
     * fully written and closed, and only then replaces the old directory. A
     * write that fails leaves no partial Kotlin behind, and stale files from
     * a previous generation cannot survive the replacement. The replacement
     * itself is the transaction of [PklFiles]: a publication that fails
     * leaves the tree of the build before it alone.
     */
    fun publish(
        rendered: RenderedValues,
        outputDir: File,
    ) {
        val packageName = rendered.packageName
        val parent = outputDir.parentFile ?: throw PklPolicyException("${outputDir.path}: the output has no parent")
        parent.mkdirs()
        // The staging is NEXT TO the place the result belongs to: the same
        // filesystem, so that publishing it is a rename and not a copy.
        val staging = PklFiles.stagingOf(outputDir)
        staging.deleteRecursively()
        val packageDir = File(staging, packageName.replace('.', File.separatorChar))
        packageDir.mkdirs()
        val stagedFile = File(packageDir, rendered.objectName + ".kt")
        try {
            stagedFile.writeText(rendered.source)
        } catch (error: Exception) {
            staging.deleteRecursively()
            throw PklPolicyException("${stagedFile.path}: the Kotlin cannot be written — ${error.message}")
        }
        if (!stagedFile.isFile) {
            staging.deleteRecursively()
            throw PklPolicyException("${stagedFile.path}: the Kotlin was not written — the channel published nothing")
        }
        PklFiles.publish(staging, outputDir)
        val published = File(outputDir, packageName.replace('.', File.separatorChar) + "/${rendered.objectName}.kt")
        if (!published.isFile) {
            throw PklPolicyException("${published.path}: the Kotlin was not published — the channel published nothing")
        }
    }

    /** The schema of the generated types: every class, and the root one. */
    private fun buildSchema(
        files: List<Pair<File, String>>,
        rootClass: String,
    ): Schema {
        var packageName: String? = null
        val classes = mutableMapOf<String, Klass>()
        files.forEach { (path, text) ->
            val (filePackage, fileClasses) = parseTypes(text)
            if (packageName == null) {
                packageName = filePackage
            } else if (filePackage != packageName) {
                throw PklPolicyException(
                    "${path.path}: the generated types declare the package '$filePackage', and the " +
                        "other generated types declare '$packageName' — one configuration, one package",
                )
            }
            fileClasses.forEach { klass ->
                if (classes.containsKey(klass.name)) {
                    throw PklPolicyException(
                        "the generated types declare the class '${klass.name}' twice — the channel " +
                            "cannot tell the two apart",
                    )
                }
                classes[klass.name] = klass
            }
        }
        val root =
            classes[rootClass]
                ?: throw PklPolicyException(
                    "the generated types declare no class '$rootClass' — the classes they declare are: " +
                        (
                            classes.keys
                                .sorted()
                                .joinToString()
                                .ifEmpty { "none" }
                        ),
                )
        return Schema(packageName = packageName!!, root = root, classes = classes)
    }

    /**
     * The package and the classes of one generated file.
     *
     * The generated file declares one class at the top level — the module
     * class — and the classes the module declares inside it.
     */
    private fun parseTypes(text: String): Pair<String, List<Klass>> {
        val packageMatch =
            PACKAGE.find(text)
                ?: throw PklPolicyException("the generated types declare no package")

        val classes = mutableListOf<Triple<Klass, Int, Int>>()
        CLASS.findAll(text).forEach { match ->
            val openParen = match.range.last
            val closeParen = matching(text, openParen, '(', ')')
            if (closeParen < 0) {
                throw PklPolicyException("the generated types hold an unbalanced class '${match.groupValues[1]}'")
            }
            val klass = Klass()
            klass.name = match.groupValues[1]
            klass.path = klass.name
            klass.properties += propertiesOf(text.substring(openParen + 1, closeParen), klass.name)
            var bodyStart = closeParen + 1
            while (bodyStart < text.length && text[bodyStart].isWhitespace()) {
                bodyStart++
            }
            var bodyEnd = bodyStart
            if (bodyStart < text.length && text[bodyStart] == '{') {
                val closing = matching(text, bodyStart, '{', '}')
                if (closing < 0) {
                    throw PklPolicyException("the generated types hold an unbalanced class '${klass.name}'")
                }
                bodyEnd = closing
            }
            classes += Triple(klass, match.range.first, bodyEnd)
        }

        if (classes.isEmpty()) {
            throw PklPolicyException("the generated types declare no class")
        }

        // Attach every class to the one that contains it.
        classes.forEach { (klass, start, _) ->
            val owner =
                classes
                    .firstOrNull { (other, otherStart, otherEnd) ->
                        other !== klass && otherStart < start && start < otherEnd
                    }?.first
            if (owner != null) {
                owner.nested[klass.name] = klass
                klass.path = "${owner.path}.${klass.name}"
            }
        }

        return packageMatch.groupValues[1] to classes.map { it.first }
    }

    /** The properties of a generated constructor. */
    private fun propertiesOf(
        params: String,
        owner: String,
    ): List<Property> =
        splitTopLevel(params).map { part ->
            val match =
                PROPERTY.matchEntire(part)
                    ?: throw PklPolicyException(
                        "$owner: the generated constructor holds '$part', which is not a property — the " +
                            "value channel reads the generated types, and this one is not one it can read",
                    )
            Property(name = match.groupValues[1], type = match.groupValues[2])
        }

    /**
     * The index of the character that closes the one at [start].
     *
     * The generated Kotlin nests both parentheses and braces, so the scanner
     * counts. An unbalanced file is a broken generator.
     */
    private fun matching(
        text: String,
        start: Int,
        opener: Char,
        closer: Char,
    ): Int {
        var depth = 0
        for (index in start until text.length) {
            val char = text[index]
            if (char == opener) {
                depth++
            } else if (char == closer) {
                depth--
                if (depth == 0) {
                    return index
                }
            }
        }
        return -1
    }

    /** Split [text] on commas, ignoring the separators inside brackets. */
    private fun splitTopLevel(text: String): List<String> {
        val parts = mutableListOf<String>()
        val current = StringBuilder()
        var depth = 0
        text.forEach { char ->
            if (char == '<' || char == '(' || char == '[') {
                depth++
            } else if (char == '>' || char == ')' || char == ']') {
                depth--
            }
            if (char == ',' && depth == 0) {
                parts += current.toString()
                current.setLength(0)
                return@forEach
            }
            current.append(char)
        }
        parts += current.toString()
        return parts.map { it.trim() }.filter { it.isNotEmpty() }
    }

    /**
     * The name of the constant that carries the value at [path].
     *
     * The path is the property path in the Pkl module (llm.defaultModelId),
     * and the name is that path in upper snake case: LLM_DEFAULT_MODEL_ID.
     */
    private fun constantName(path: List<String>): String {
        val words = mutableListOf<String>()
        path.forEach { segment ->
            Regex("""[A-Z]+(?![a-z])|[A-Z][a-z0-9]*|[a-z0-9]+""").findAll(segment).forEach { match ->
                words += match.value.uppercase()
            }
        }
        return words.joinToString("_")
    }

    /** The Kotlin literal that carries [value]. */
    internal fun literal(value: Any?): String =
        when (value) {
            null -> {
                "null"
            }

            is Boolean -> {
                if (value) "true" else "false"
            }

            is Int -> {
                value.toString()
            }

            is Long -> {
                value.toString()
            }

            is String -> {
                buildString {
                    append('"')
                    for (char in value) {
                        val code = char.code
                        when {
                            char == '\\' -> {
                                append("\\\\")
                            }

                            char == '"' -> {
                                append("\\\"")
                            }

                            char == '$' -> {
                                append("\\$")
                            }

                            char == '\n' -> {
                                append("\\n")
                            }

                            char == '\r' -> {
                                append("\\r")
                            }

                            char == '\t' -> {
                                append("\\t")
                            }

                            char == '\b' -> {
                                append("\\b")
                            }

                            code == 0x0C -> {
                                append("\\u000C")
                            }

                            code < 0x20 || code == 0x7F || code in 0x80..0x9F -> {
                                append("\\u")
                                append(code.toString(16).uppercase().padStart(4, '0'))
                            }

                            // Kotlin source treats these as line terminators in some contexts;
                            // emit them as escapes so the generated source stays a single-line literal.
                            code == 0x2028 || code == 0x2029 -> {
                                append("\\u")
                                append(code.toString(16).uppercase().padStart(4, '0'))
                            }

                            // Preserve unpaired surrogates exactly (they are valid String chars).
                            // Emit as a Kotlin unicode escape (not raw char) so the source stays
                            // valid UTF-8 and the generated .kt file is portable.
                            char.isSurrogate() -> {
                                append("\\u")
                                append(code.toString(16).uppercase().padStart(4, '0'))
                            }

                            else -> {
                                append(char)
                            }
                        }
                    }
                    append('"')
                }
            }

            else -> {
                throw PklPolicyException("the evaluated value '$value' is not a value the channel can carry")
            }
        }

    /**
     * The value of [property] in the evaluated [values].
     *
     * A nullable property that the evaluation left out is absent, and absent
     * is null: the Pkl module has no value for it, and the application must
     * see that rather than a default invented here.
     */
    private fun valueOf(
        values: Map<String, Any?>,
        property: Property,
        owner: String,
    ): Any? {
        if (!values.containsKey(property.name)) {
            if (property.nullable) {
                return null
            }
            throw PklPolicyException(
                "$owner.${property.name}: the evaluated module has no value for it, and the property " +
                    "is not nullable — the channel refuses to invent one",
            )
        }
        return values[property.name]
    }

    /** The Kotlin expression that builds an instance of [klass]. */
    private fun renderInstance(
        values: Map<String, Any?>,
        klass: Klass,
        path: List<String>,
        reference: String,
        constants: MutableMap<String, Constant>,
        schema: Schema,
        indent: Int,
    ): String {
        val arguments = mutableListOf<String>()
        klass.properties.forEach { property ->
            val value = valueOf(values, property, klass.path)
            val scalar = property.scalar
            if (scalar == null) {
                val nested = schema.classes[property.type.removeSuffix("?")]
                if (nested == null) {
                    throw PklPolicyException(
                        "${klass.path}.${property.name}: the type '${property.type}' is not a value the " +
                            "channel carries — the channel carries scalars and nested objects",
                    )
                }
                if (value == null) {
                    if (!property.nullable) {
                        throw PklPolicyException(
                            "${(path + property.name).joinToString(".")}: the evaluated module holds no " +
                                "object for it — the property is not nullable, and the channel refuses to " +
                                "invent one",
                        )
                    }
                    arguments += "${property.name} = null"
                    return@forEach
                }
                @Suppress("UNCHECKED_CAST")
                val nestedValues = value as? Map<String, Any?>
                if (nestedValues == null) {
                    throw PklPolicyException(
                        "${(path + property.name).joinToString(".")}: the evaluated value is not an " +
                            "object, and the property holds one — the channel refuses to turn a value of " +
                            "another shape into an empty object",
                    )
                }
                arguments +=
                    "${property.name} = " +
                    renderInstance(
                        nestedValues,
                        nested,
                        path + property.name,
                        nested.path,
                        constants,
                        schema,
                        indent + 4,
                    )
                return@forEach
            }
            val name = constantName(path + property.name)
            val propertyPath = (path + property.name).joinToString(".")
            val existing = constants[name]
            if (existing != null) {
                // The same property under the same name and with the same value
                // is the same constant — that is not a collision. Two DIFFERENT
                // paths that want one name are: one of the two values would be
                // lost without a word about it.
                if (existing.path != propertyPath || existing.value != value) {
                    throw PklPolicyException(
                        "$name: the properties ${existing.path} and $propertyPath both want the constant " +
                            "$name — two properties under one name would lose one of the two values, and " +
                            "the channel refuses to fix it with a suffix",
                    )
                }
            } else {
                val rendered =
                    try {
                        literal(value)
                    } catch (error: PklPolicyException) {
                        // The path of the property is what the reader needs:
                        // "the evaluated value is not a value the channel can
                        // carry" alone sends them looking for a value that
                        // is somewhere else.
                        throw PklPolicyException("$propertyPath: ${error.message}")
                    }
                constants[name] = Constant(type = property.type, literal = rendered, path = propertyPath, value = value)
            }
            arguments += "${property.name} = $name"
        }
        val body = arguments.joinToString(",\n") { "${" ".repeat(indent + 4)}$it" }
        return "$reference(\n$body,\n${" ".repeat(indent)})"
    }

    /** The Kotlin file that carries the evaluated configuration. */
    private fun renderFile(
        schema: Schema,
        instance: String,
        constants: MutableMap<String, Constant>,
        objectName: String,
    ): String {
        val lines = mutableListOf<String>()
        lines += "package ${schema.packageName}"
        lines += ""
        lines += "/**"
        lines += " * The application configuration, evaluated from the Pkl modules at build time."
        lines += " *"
        lines += " * Generated by the Pkl codegen plugin — do not edit it. The Pkl modules are the only"
        lines += " * source of these values, and a hand-written copy of one would be a second source of"
        lines += " * truth."
        lines += " */"
        lines += "public object $objectName {"
        constants.entries.sortedBy { it.key }.forEach { (name, constant) ->
            // A nullable property cannot be a `const val` — Kotlin allows only
            // primitive types and `String` there — so an optional value is an
            // ordinary `val`.
            val keyword = if (constant.type.endsWith("?")) "val" else "const val"
            lines += "    public $keyword $name: ${constant.type} = ${constant.literal}"
        }
        lines += ""
        lines += "    /** The configuration, as the generated types describe it. */"
        lines += "    public val config: ${schema.root.name} ="
        lines += "        $instance"
        lines += "}"
        return lines.joinToString("\n") + "\n"
    }
}
