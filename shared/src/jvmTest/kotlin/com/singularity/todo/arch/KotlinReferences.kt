package com.singularity.todo.arch

import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

/**
 * The names a Kotlin file *uses*, read from the syntax tree.
 *
 * ## Why the syntax tree and not the text
 *
 * A gate that watches for a package has to tell a use from a mention. A KDoc that
 * names a package is not a use of it; a URL in a string is not a use of it either —
 * but a scanner that removes comments with a regular expression gets that wrong: a
 * double slash inside a URL looks like the start of a comment, the rest of the line
 * is dropped, and whatever follows it on the next line — a fully qualified use —
 * is never seen.
 *
 * The compiler's own parser answers the question the compiler asks: a string is a
 * string, a comment is a comment, and a qualified name is a qualified name —
 * whatever it is spelled with and however it is broken across lines.
 *
 * The compiler is already on the test classpath (see [KotlinPsi]), so this costs
 * nothing but the parsing — and it costs the gate a scanner of its own.
 */
internal object KotlinReferences {
    /**
     * The imports, the qualified names and the identifiers [source] uses.
     *
     * One parse, three answers: a gate that watches a package and a gate that
     * watches a name ask the same tree different questions, and parsing the file
     * three times for three questions is a waste the arch suite pays on every file.
     *
     * @param source the text of the file.
     * @param name the name the file goes by in the tree.
     */
    fun of(
        source: String,
        name: String = SOURCE_NAME,
    ): References {
        val file = KotlinPsi.file(name, source)

        // The package a file declares is not a use of anything — it is where the
        // file says it lives. A rule that matched a package name in it would read
        // every file of a package as a user of that package.
        val packageDirective = file.packageDirective
        val inPackage = { node: KtElement ->
            packageDirective != null && node.textRange.startOffset in packageDirective.textRange
        }

        // An import names what the file reaches for. The alias it may carry does
        // not change that: `import a.b.C as D` reaches for `a.b.C`.
        val importDirectives = file.collectDescendantsOfType<KtImportDirective>()

        // The path an import names. A star import has no name of its own, and the
        // path is read from the directive's own text — the only text in an import
        // directive is the path and the alias.
        val importedPath = { directive: KtImportDirective ->
            normalise(
                directive.importedFqName?.asString()
                    ?: directive.text
                        .removePrefix("import")
                        .substringBefore(" as ")
                        .trim(),
            )
        }

        val imports = importDirectives.map(importedPath)

        // The aliases the imports carry: the name the file calls the function by,
        // and the function it reaches for. An alias renames the call, not the
        // function — so a gate that resolves an alias resolves it to the imported
        // name, and a call behind an alias is a call to that name.
        val aliases =
            importDirectives
                .mapNotNull { directive ->
                    val alias = directive.aliasName ?: return@mapNotNull null
                    alias to importedPath(directive)
                }.toMap()

        val qualified = LinkedHashSet<String>()
        // A name inside an import directive is not a use of it — the directive
        // itself is the use, and it is collected as an import below. Reading the
        // directive's own path as a qualified name would report it twice: once
        // as the import, once as a name written in full.
        val inImport = { node: KtElement ->
            importDirectives.any { directive ->
                node.textRange.startOffset in directive.textRange
            }
        }
        // A type written in full: `val state: com.example.Type`.
        file
            .collectDescendantsOfType<KtUserType>()
            .filterNot { inPackage(it) || inImport(it) }
            .forEach { qualified += normalise(it.text) }
        // A name written in full: `com.example.Type()` — the qualified expression
        // the compiler reads it as, whatever the line breaks are.
        file
            .collectDescendantsOfType<KtDotQualifiedExpression>()
            .filterNot { inPackage(it) || inImport(it) }
            .forEach { qualified += normalise(it.text) }

        val identifiers = mutableSetOf<String>()
        // A declaration names the identifier it declares.
        file.collectDescendantsOfType<KtNamedDeclaration>().forEach { declaration ->
            declaration.name?.let { identifiers += it }
        }
        // A reference names the identifier it refers to.
        file.collectDescendantsOfType<KtNameReferenceExpression>().forEach { reference ->
            identifiers += reference.getReferencedName()
        }

        // The calls the file makes. A call is not a mention: a KDoc that names a
        // function is not a call to it, and a string that holds the name is not a
        // call either. A gate that counts the *calls* of a function has to count
        // calls — a gate that counted the names would count the documentation of
        // the function as a second use of it, and would miss the call written in
        // full, which needs no import to be a call.
        val calls =
            file.collectDescendantsOfType<KtCallExpression>().mapNotNull { call ->
                call.calleeExpression?.let { callee -> calleePath(callee, aliases) }
            }

        return References(
            packageName =
                file.packageDirective
                    ?.fqName
                    ?.asString()
                    .orEmpty(),
            imports = imports,
            qualifiedNames = qualified.toList(),
            identifiers = identifiers,
            calls = calls,
        )
    }

    /**
     * The path of a call's callee: the name it is called by, or the name written
     * in full.
     *
     * `rememberAppEntryDecorators()` is called by its name; the same function
     * written in full is called by the whole path. Both are calls, and a gate
     * that counts calls has to see both.
     *
     * A call behind an import alias is a call to the function the import names:
     * `createStoreDecorator()` reaches for `a.b.rememberViewModelStoreNavEntryDecorator`,
     * and the alias renames the call, not the function. A gate that reads the name
     * the call is written under would miss the call entirely — and the count of
     * the calls would be a count of the aliases.
     */
    private fun calleePath(
        callee: KtExpression,
        aliases: Map<String, String>,
    ): String? =
        when (callee) {
            is KtNameReferenceExpression -> aliases[callee.getReferencedName()] ?: callee.getReferencedName()

            is KtDotQualifiedExpression -> normalise(callee.text)

            // A call through a safe-qualified expression (`a?.b()`) and any other
            // shape the parser produces: the text is the name, and the last
            // segment of it is the function's name.
            else -> normalise(callee.text)
        }

    /**
     * The name as the compiler reads it: backticks removed, whitespace removed.
     *
     * Kotlin lets an identifier be written in backticks, and a package segment is
     * an identifier: an escaped segment names the same package as a plain one. A
     * qualified expression may also carry the line breaks a qualified expression
     * may carry, and those are not part of the name.
     */
    private fun normalise(text: String): String =
        text
            .replace("`", "")
            .filter { !it.isWhitespace() }

    /** The name the parser gives a file that has no name of its own. */
    private const val SOURCE_NAME = "Source.kt"
}

/**
 * The names one file uses.
 *
 * @param imports the names the file imports — the package path, without the alias.
 * @param qualifiedNames the qualified names the file uses — a package named in
 *   full, whatever it is spelled with.
 * @param identifiers the identifiers the file declares or refers to.
 */
internal data class References(
    val packageName: String,
    val imports: List<String>,
    val qualifiedNames: List<String>,
    val identifiers: Set<String>,
    /**
     * The calls the file makes — the path of each call's callee.
     *
     * A call written in full (`a.b.c()`) carries its whole path, so a gate that
     * reads the calls can tell a call by its name from a call written in full
     * without an import. A call behind an import alias carries the path of the
     * function the import names, so the alias does not make the call invisible.
     */
    val calls: List<String> = emptyList(),
)
