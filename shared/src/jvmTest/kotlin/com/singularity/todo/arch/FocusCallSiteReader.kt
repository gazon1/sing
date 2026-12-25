package com.singularity.todo.arch

import java.io.File

/** What a production file asks of the focus system. */
internal data class CallSites(val autofocus: Int, val requests: Int, val clears: Int)

/**
 * Reading the focus calls out of the production sources.
 *
 * The reader is separate from the tests that use it, because the tests come in two kinds:
 * the one that compares the ADR's inventory with the code, and the one that proves what the
 * scan reads at all. Both read the code the same way — a rule that one of them does not
 * exercise is not a rule the scan uses.
 *
 * The roots are a parameter everywhere, so that a tree of the gate's own making — the
 * fixtures that stand for a shell's production sources — is walked by the same rule the
 * product's sources are walked by, or the control proves nothing.
 */
internal object FocusCallSiteReader {
    /**
     * The helper that *is* the policy.
     *
     * It asks for the focus, so a scan finds it — but it is the implementation of the policy,
     * not a call site of it, and it has no row in the inventory for that reason.
     */
    const val POLICY_HELPER = "core/ui/focus/PrimaryInputFocus.kt"

    /**
     * The focus calls the files under [roots] make, keyed by path relative to their root.
     */
    fun callSites(roots: List<File>): Map<String, CallSites> =
        SourceScan
            .sourcesUnder(roots)
            .map { relativePath(it.file, roots) to it.text }
            .filter { (path, _) -> path != POLICY_HELPER }
            .mapNotNull { (path, text) ->
                val sites = callSitesIn(text)
                if (sites.autofocus == 0 && sites.requests == 0 && sites.clears == 0) null else path to sites
            }.toMap()

    /**
     * The autofocus call: the policy helper, asked for the focus.
     *
     * The name and the parenthesis are what make it a call — the spacing between them is
     * Kotlin's, not the code's, and `RequestPrimaryInputFocus (requester)` is the same call.
     */
    private val AUTOFOCUS_CALL = Regex("""\bRequestPrimaryInputFocus\s*\(""")

    /**
     * The focus request: `focusManager.requestFocus()` and every spelling of it.
     *
     * A receiver is required, so that a declaration of a `requestFocus` is not read as a
     * call to it.
     */
    private val REQUEST_CALL = Regex("""\.\s*requestFocus\s*\(""")

    /**
     * The hand-back: `focusManager.clearFocus()`, with or without arguments.
     *
     * A receiver is required, for the same reason as the request's.
     */
    private val CLEAR_CALL = Regex("""\.\s*clearFocus\s*\(""")

    /**
     * The focus calls a source makes: a request, a user action and a hand-back apart.
     *
     * The calls are found by their name and their parenthesis, not by one exact spelling:
     * `clearFocus(force = true)`, `clearFocus(true)` and `clearFocus ()` are the same call
     * site, and a gate that counts only one of them counts only the code that happens to be
     * written that way.
     *
     * The text is read as code: the comments and the literal contents are blanked out first,
     * so a call quoted in a KDoc or in a string is not a call the code makes.
     */
    fun callSitesIn(text: String): CallSites {
        val code = KotlinText.stripCode(text)
        return CallSites(
            autofocus = countCalls(code, AUTOFOCUS_CALL),
            requests = countCalls(code, REQUEST_CALL),
            clears = countCalls(code, CLEAR_CALL),
        )
    }

    /** How many times [call] matches in [code]. */
    fun countCalls(
        code: String,
        call: Regex,
    ): Int = call.findAll(code).count()

    /** The path of [file] relative to the `com/singularity/todo` package root. */
    fun relativePath(
        file: File,
        roots: List<File> = SourceScan.productionRoots(),
    ): String {
        val path = file.path.replace(File.separatorChar, '/')
        val root =
            roots.firstOrNull {
                path.startsWith(it.path.replace(File.separatorChar, '/'))
            } ?: error("the file $path is not under any production root")
        return path.removePrefix(root.path.replace(File.separatorChar, '/')).removePrefix("/")
    }

    /**
     * A fixture tree that stands for a source set of a shell.
     *
     * The fixtures live outside the Kotlin source path, so they never compile: a tree that
     * exists to be read has to stay out of the build, or the control becomes a real failing
     * test. They are read by the same rule the product's sources are read by, which is the
     * whole point of a control.
     */
    fun fixtureRoot(path: String): File =
        File(
            System.getProperty("jvmTestFixtures.root")
                ?: error(
                    "jvmTestFixtures.root system property is not set — " +
                        "see the jvmTest task config in shared/build.gradle.kts",
                ),
            path,
        )
}
