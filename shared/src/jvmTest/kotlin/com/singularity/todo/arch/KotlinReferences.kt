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

        // The symbols the file imports *by name*, and the name each of them is
        // called by in the file. An alias renames the call, not the function, so
        // the name the file writes is the alias and the symbol it reaches for is
        // the imported path.
        //
        // These imports have priority over a star import in Kotlin's own
        // resolution: `import a.b.*` and `import c.d.Nav3State` side by side make
        // `Nav3State` the one from `c.d`. A gate that watches what a name reaches
        // for has to know which import owns the name, or it reads a forbidden
        // symbol into a use that never touched it.
        val explicitImports =
            importDirectives
                .filterNot { directive -> directive.isAllUnder }
                .map { directive ->
                    val fqName = importedPath(directive)
                    ImportedSymbol(
                        fqName = fqName,
                        shortName = directive.aliasName ?: fqName.substringAfterLast('.'),
                        alias = directive.aliasName,
                    )
                }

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
        val unqualifiedUses = unqualifiedUsesOf(file, inImport, explicitImports)

        // The calls the file makes. A call is not a mention: a KDoc that names a
        // function is not a call to it, and a string that holds the name is not a
        // call either. A gate that counts the *calls* of a function has to count
        // calls — a gate that counted the names would count the documentation of
        // the function as a second use of it, and would miss the call written in
        // full, which needs no import to be a call.
        val filePackage =
            file.packageDirective
                ?.fqName
                ?.asString()
                .orEmpty()

        val calls =
            file
                .collectDescendantsOfType<KtCallExpression>()
                .map { call -> callOf(call, explicitImports, starImports, filePackage) }

        return References(
            packageName = filePackage,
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
        explicitImports: List<ImportedSymbol>,
    ): List<UnqualifiedUse> =
        file
            .collectDescendantsOfType<KtNameReferenceExpression>()
            .filterNot { reference -> inImport(reference) }
            .filterNot { reference -> isQualified(reference) }
            .map { reference ->
                val name = reference.getReferencedName()
                UnqualifiedUse(
                    name = name,
                    shadowedByDeclaration = shadowsImportAt(reference),
                    // The explicit import that owns the name, if one does: in
                    // Kotlin it wins over a star import, so a file that imports
                    // another symbol of the same short name uses *that* one and
                    // never reaches for the member of the star-imported package.
                    explicitImport =
                        explicitImports
                            .firstOrNull { symbol -> symbol.shortName == name }
                            ?.fqName,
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
     * The call a callee expression makes, and the symbols it can reach.
     *
     * A call is not a name: the name is what the file writes, and the symbol is
     * what the file reaches for. `rememberAppEntryDecorators()` is written by
     * its name; the same function written in full is written by the whole path.
     * A call behind an import alias is written by the alias and reaches for the
     * function the import names.
     *
     * The candidates are the symbols the call *can* be a call to — a gate that
     * counts the calls of one symbol must not count a call of another symbol
     * that happens to carry the same short name. Kotlin's own rules decide which
     * candidate is the one:
     *
     * - a declaration visible where the call stands wins over any import;
     * - an explicit import wins over a star import and over the file's own
     *   package;
     * - the file's own package wins over a star import;
     * - a star import brings every member of the package it names, so every one
     *   of them is a candidate.
     *
     * A call written in full names its symbol outright: there is nothing to
     * resolve, and the path it carries is the symbol it reaches for.
     */
    private fun callOf(
        call: KtCallExpression,
        explicitImports: List<ImportedSymbol>,
        starImports: List<String>,
        filePackage: String,
    ): Call {
        val callee = call.calleeExpression

        // A call written in full names its symbol outright: there is nothing to
        // resolve, and the path it carries is the symbol it reaches for. The
        // parser puts the call in two shapes — as the callee of a qualified
        // expression, or as the selector of one — and both are read here.
        val path = writtenPath(call)
        if (path != null) return Call(name = path, candidates = listOf(path))

        // A call that stands in a qualified expression and does not spell a path
        // is a call on a value — `foo().bar()` — and what it calls is not known
        // to the reading. It is not a call of any imported symbol, so it reaches
        // for none.
        if (call.parent is KtDotQualifiedExpression) {
            val name = normalise(callee?.text.orEmpty())
            return Call(name = name, candidates = emptyList())
        }

        return when (callee) {
            is KtNameReferenceExpression -> {
                shortCall(callee, explicitImports, starImports, filePackage)
            }

            // A call through a safe-qualified expression (`a?.b()`) and any other
            // shape the parser produces: the text names what is called, and it
            // is all the reading knows about it.
            else -> {
                Call(
                    name = normalise(callee?.text.orEmpty()),
                    candidates = listOf(normalise(callee?.text.orEmpty())),
                )
            }
        }
    }

    /**
     * The path a call is written by, if it is written by a path at all.
     *
     * A call written in full is `a.b.c()` — the path is the qualified expression
     * the call stands in. The parser puts such a call in two shapes: as the
     * callee of a qualified expression, or as the selector of one. Both are read
     * here, and both are read from the tree rather than from the text: the path
     * is the chain of names the expression is built of.
     */
    private fun writtenPath(call: KtCallExpression): String? {
        val selector = call.parent as? KtDotQualifiedExpression
        if (selector != null && selector.selectorExpression == call) {
            return pathOf(selector)
        }

        val callee = call.calleeExpression
        return when (callee) {
            is KtDotQualifiedExpression -> pathOf(callee)
            else -> null
        }
    }

    /**
     * The path a qualified expression is built of.
     *
     * The path is the chain of names: `a.b.c` is the path `a.b.c`, and it is
     * read from the tree so that a safe-qualified expression (`a?.b`) — which
     * is a call on a value, not a call of a package member — is not read as a
     * path at all.
     */
    private fun pathOf(expression: KtExpression): String? =
        when (expression) {
            is KtNameReferenceExpression -> {
                expression.getReferencedName()
            }

            is KtDotQualifiedExpression -> {
                val receiver = pathOf(expression.receiverExpression)
                val selector =
                    when (val selected = expression.selectorExpression) {
                        is KtNameReferenceExpression -> {
                            selected.getReferencedName()
                        }

                        is KtCallExpression -> {
                            (selected.calleeExpression as? KtNameReferenceExpression)
                                ?.getReferencedName()
                        }

                        else -> {
                            null
                        }
                    }
                if (receiver == null || selector == null) null else "$receiver.$selector"
            }

            else -> {
                null
            }
        }

    /**
     * The call a bare name makes, and the symbols it can reach.
     *
     * The name the file writes says nothing about the symbol behind it: the same
     * name may be an import, a member of the file's own package, or a member of
     * a package the file reaches with a star. The candidates say which of them
     * the name can stand for.
     */
    private fun shortCall(
        reference: KtNameReferenceExpression,
        explicitImports: List<ImportedSymbol>,
        starImports: List<String>,
        filePackage: String,
    ): Call {
        val name = reference.getReferencedName()

        val candidates =
            when {
                // A declaration visible where the call stands is the file's own,
                // and it hides every import of that name.
                shadowsImportAt(reference) -> {
                    emptyList()
                }

                else -> {
                    val explicit = explicitImports.firstOrNull { symbol -> symbol.shortName == name }
                    if (explicit != null) {
                        listOf(explicit.fqName)
                    } else {
                        starImports.map { packageName -> "$packageName.$name" } +
                            listOfNotNull(
                                filePackage.takeIf { it.isNotEmpty() }?.let { packageName ->
                                    "$packageName.$name"
                                },
                            )
                    }
                }
            }

        return Call(name = name, candidates = candidates)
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
     * The calls the file makes — each call and the symbols it can reach.
     *
     * A call written in full (`a.b.c()`) carries its whole path, so a gate that
     * reads the calls can tell a call by its name from a call written in full
     * without an import. A call behind an import alias carries the path of the
     * function the import names, so the alias does not make the call invisible.
     * A call by a bare name carries the symbols that name can stand for, so a
     * gate that counts the calls of one symbol does not count a call of another
     * symbol that carries the same short name.
     */
    val calls: List<Call> = emptyList(),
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
 * One symbol the file imports by name.
 *
 * @param fqName the path the symbol is reached for.
 * @param shortName the name the file calls it by — the alias, when the import
 *   carries one.
 * @param alias the alias of the import, if it has one.
 */
internal data class ImportedSymbol(val fqName: String, val shortName: String, val alias: String? = null)

/**
 * One call the file makes.
 *
 * @param name the name the call is written under.
 * @param candidates the fully qualified names the call can be a call to — the
 *   symbols the written name can stand for.
 */
internal data class Call(val name: String, val candidates: List<String>)

/**
 * One use of a name the file does not qualify.
 *
 *
 * `shadowedByDeclaration` says whether a declaration of that name is visible
 * where the use stands: a declaration shadows an import of the same name — but
 * only where the declaration is visible, which is why the answer belongs to the
 * use and not to the file. A declaration in one function says nothing about a
 * use in another.
 *
 * `explicitImport` is the path of the explicit import that owns the name, if
 * one does. In Kotlin an explicit import wins over a star import, so the name
 * stands for that symbol and never reaches for the member of the
 * star-imported package that carries the same short name.
 */
internal data class UnqualifiedUse(
    val name: String,
    val shadowedByDeclaration: Boolean,
    val explicitImport: String? = null,
)
