package com.singularity.todo.arch

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.psi.KtAnonymousInitializer
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCatchClause
import org.jetbrains.kotlin.psi.KtClassBody
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtDestructuringDeclaration
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtTypeParameter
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

        // The packages the file reaches for with a star. A star import names a
        // package, not a symbol — every member of the package comes with it —
        // so the import list alone cannot say which of those members the file
        // then uses. A gate that watches the app's own navigation types needs
        // both halves: the package, and the names the file uses out of it.
        val starImports =
            importDirectives
                .filter { directive -> directive.isAllUnder }
                .map { directive ->
                    normalise(directive.text)
                        .removePrefix("import")
                        .substringBefore(".*")
                }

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

        // The uses the file makes *without a qualifier of its own* — the names a
        // star import can supply — and, for each of them, whether a declaration
        // visible at that use shadows an import of the same name.
        val unqualifiedUses = unqualifiedUsesOf(file, inImport)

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
            starImports = starImports,
            unqualifiedUses = unqualifiedUses,
        )
    }

    /**
     * The uses the file makes without a qualifier of its own — the names a star
     * import can supply.
     *
     * A name written in full is not one: it carries its own path, and the path
     * is what the import list and the qualified names already carry. Nor is the
     * last segment of a qualified expression (`a.b` is a use of `a`, and reaches
     * for `b` through it). A use carries whether a declaration visible where it
     * stands shadows an import of the same name: a file that declares `Nav3State`
     * of its own uses its own, and a gate that read the use as a use of the
     * imported symbol would refuse a file that breaks no rule at all.
     */
    private fun unqualifiedUsesOf(
        file: KtFile,
        inImport: (KtElement) -> Boolean,
    ): List<UnqualifiedUse> =
        file
            .collectDescendantsOfType<KtNameReferenceExpression>()
            .filterNot { reference -> inImport(reference) }
            .filterNot { reference -> isQualified(reference) }
            .map { reference ->
                UnqualifiedUse(
                    name = reference.getReferencedName(),
                    shadowedByDeclaration = shadowsImportAt(reference),
                )
            }

    /**
     * Does a declaration visible where this use stands shadow an import of the
     * same name?
     *
     * A declaration shadows an import only where the declaration is visible: a
     * class declared inside a function is visible inside that function and
     * nowhere else. Subtracting the file's declared names from the file's uses
     * would say otherwise — it would let a declaration in one function hide a
     * use in another, which is the difference between a shadow and a hiding
     * place.
     *
     * The scopes a use stands in are the ones that enclose it: the file, the
     * class body, the block, and the parameter or type parameter it belongs to.
     */
    private fun shadowsImportAt(reference: KtNameReferenceExpression): Boolean {
        val name = reference.getReferencedName()
        val offset = reference.textRange.startOffset

        var scope: PsiElement? = reference.parent
        while (scope != null) {
            if (declares(scope, name, offset)) return true
            scope = scope.parent
        }

        return false
    }

    /**
     * Does this scope declare [name]?
     *
     * The file holds its top-level declarations, a class body holds its members,
     * a block holds the declarations made in it, and a function or a class holds
     * the parameters that name things inside it. A lambda, a loop and a catch
     * clause name their parameters too — beside their bodies, not inside them,
     * so their bodies have to be asked about them on their own.
     *
     * Visibility is not only lexical: a declaration of a block is visible from
     * the point it is made to the end of the block, not above it. So the block
     * reads its declarations up to the point of the use ([offset]) — a use that
     * stands above the declaration still reaches for the import.
     */
    private fun declares(
        scope: PsiElement,
        name: String,
        offset: Int,
    ): Boolean =
        when (scope) {
            is KtFile -> scope.declarations.declaresNameAt(name, offset)
            is KtClassBody -> scope.declarations.declaresNameAt(name, offset)
            is KtBlockExpression -> scope.declaresInBlock(name, offset)
            is KtNamedFunction -> scope.valueParameters.declaresName(name)
            is KtFunctionLiteral -> scope.declaresInLambda(name, offset)
            is KtForExpression -> scope.declaresInLoop(name, offset)
            is KtCatchClause -> scope.declaresInCatch(name, offset)
            is KtParameter -> scope.name == name
            is KtTypeParameter -> scope.name == name
            is KtClassOrObject -> scope.declaresInConstructor(name, offset)
            else -> false
        }

    /**
     * Does this block declare [name] where the use at [offset] stands?
     *
     * A declaration of a block is visible from the point it is made to the end
     * of the block — a use above it stands before the declaration and reaches
     * for the import.
     */
    private fun KtBlockExpression.declaresInBlock(
        name: String,
        offset: Int,
    ): Boolean =
        statements
            .filterIsInstance<KtDeclaration>()
            .filter { declaration -> declaration.textRange.startOffset < offset }
            .declaresNameAt(name, offset)

    /**
     * Does this lambda declare [name] where the use at [offset] stands?
     *
     * A lambda names its parameters, and they are visible in the lambda's body
     * and nowhere else. The parameters are not ancestors of the use — they sit
     * beside the body — so the body has to be asked about them on its own.
     */
    private fun KtFunctionLiteral.declaresInLambda(
        name: String,
        offset: Int,
    ): Boolean =
        bodyExpression?.textRange?.containsOffset(offset) == true &&
            valueParameters.declaresName(name)

    /**
     * Does this loop declare [name] where the use at [offset] stands?
     *
     * The parameter of a `for` loop is visible in the loop's body. It is not an
     * ancestor of the use — it sits beside the body — so the body has to be
     * asked about it on its own. A destructuring loop names its entries the
     * same way.
     */
    private fun KtForExpression.declaresInLoop(
        name: String,
        offset: Int,
    ): Boolean =
        body?.textRange?.containsOffset(offset) == true &&
            (loopParameter?.name == name || destructuringDeclaration?.declaresName(name) == true)

    /**
     * Does this catch clause declare [name] where the use at [offset] stands?
     *
     * The parameter of a catch clause is visible in the clause's body. It is
     * not an ancestor of the use — it sits beside the body — so the body has to
     * be asked about it on its own.
     */
    private fun KtCatchClause.declaresInCatch(
        name: String,
        offset: Int,
    ): Boolean = catchBody?.textRange?.containsOffset(offset) == true && catchParameter?.name == name

    /**
     * Does this class declare [name] through its constructor where the use at
     * [offset] stands?
     *
     * A constructor parameter is visible in the constructor's own scope; a
     * `val`/`var` one is a property of the class and is visible in the whole
     * class. A plain one is neither — a member function does not see it.
     */
    private fun KtClassOrObject.declaresInConstructor(
        name: String,
        offset: Int,
    ): Boolean =
        primaryConstructorParameters.any { parameter ->
            parameter.name == name &&
                (parameter.hasValOrVar() || constructorScopeHolds(offset))
        }

    /**
     * Does this class's constructor scope hold the point [offset]?
     *
     * The constructor's scope is where the class is built: the init blocks and
     * the property initializers. A plain constructor parameter is visible there
     * and nowhere else in the class.
     */
    private fun KtClassOrObject.constructorScopeHolds(offset: Int): Boolean =
        body
            ?.declarations
            .orEmpty()
            .any { declaration ->
                when (declaration) {
                    is KtAnonymousInitializer -> declaration.textRange.containsOffset(offset)
                    is KtProperty -> declaration.initializer?.textRange?.containsOffset(offset) == true
                    else -> false
                }
            }

    /**
     * The names this statement declares, if it declares any.
     *
     * A declaration names itself; a destructuring names the entries it breaks
     * the value into.
     */
    private fun KtDeclaration.declaresName(name: String): Boolean =
        when (this) {
            is KtNamedDeclaration -> this.name == name
            is KtDestructuringDeclaration -> entries.any { entry -> entry.name == name }
            else -> false
        }

    /** Does any of these declarations carry [name]? */
    private fun Iterable<KtDeclaration>.declaresName(name: String): Boolean =
        any { declaration -> declaration.declaresName(name) }

    /**
     * Does any of these declarations carry [name] and shadow an import of that
     * name where the use at [offset] stands?
     *
     * A declaration is not in reach inside its own initializer: the name it
     * declares is not yet in scope there, and the initializer resolves outward
     * — to the import, if there is one. So `val rememberAppNavBackStack =
     * rememberAppNavBackStack(start)` calls the *imported* function, and a gate
     * that reads the declaration as a shadow there calls the file clean.
     */
    private fun Iterable<KtDeclaration>.declaresNameAt(
        name: String,
        offset: Int,
    ): Boolean =
        any { declaration ->
            declaration.declaresName(name) && !declaration.ownInitializerHolds(offset)
        }

    /**
     * Does this declaration's own initializer hold the point [offset]?
     *
     * The initializer of a property — or the expression it delegates to — is
     * written before the name it declares is in reach, so a use inside it
     * reaches outward. The body of a function is not an initializer: a local
     * function sees its own name, and a recursive call resolves to it.
     */
    private fun KtDeclaration.ownInitializerHolds(offset: Int): Boolean =
        when (this) {
            is KtProperty -> builtFrom()?.textRange?.containsOffset(offset) == true
            is KtDestructuringDeclaration -> initializer?.textRange?.containsOffset(offset) == true
            else -> false
        }

    /**
     * The expression a property is built from — its initializer, or the
     * expression it delegates to.
     */
    private fun KtProperty.builtFrom(): KtExpression? = initializer ?: delegateExpression

    /**
     * Is this name written with a qualifier of its own?
     *
     * A qualified type (`a.b.C`) carries its path in the type: the name of the
     * type is the last segment of that path, not a reference to an imported
     * symbol. The selector of a qualified expression (`a.b`) is the same — the
     * expression names `a` and reaches for `b` through it.
     */
    private fun isQualified(reference: KtNameReferenceExpression): Boolean {
        val parent = reference.parent as? KtElement
        if (parent is KtDotQualifiedExpression && parent.selectorExpression == reference) return true

        var current: KtElement? = parent
        while (current != null) {
            if (current is KtUserType && current.qualifier != null) return true
            current = current.parent as? KtElement
        }

        return false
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
    /**
     * The packages the file reaches for with a star import.
     *
     * A star import names a package, not a symbol, so a gate that watches the
     * app's own navigation types cannot read the use of one out of the import
     * list — it has to look at the names the file uses out of the package.
     */
    val starImports: List<String> = emptyList(),
    /**
     * The uses the file makes without a qualifier of its own — the names a star
     * import can supply.
     *
     * A name written in full is not among them: it carries its own path. A
     * mention in a comment or in a string is not among them either — the parser
     * reads a comment as a comment and a string as a string. Each use carries
     * whether a declaration visible where it stands shadows an import of the
     * same name.
     */
    val unqualifiedUses: List<UnqualifiedUse> = emptyList(),
)

/**
 * One use of a name the file does not qualify.
 *
 *
 * `shadowedByDeclaration` says whether a declaration of that name is visible
 * where the use stands: a declaration shadows an import of the same name — but
 * only where the declaration is visible, which is why the answer belongs to the
 * use and not to the file. A declaration in one function says nothing about a
 * use in another.
 */
internal data class UnqualifiedUse(val name: String, val shadowedByDeclaration: Boolean)
