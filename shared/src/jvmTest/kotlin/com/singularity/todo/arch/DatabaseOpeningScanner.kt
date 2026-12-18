package com.singularity.todo.arch

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassBody
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtContainerNodeForControlStructureBody
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtPrimaryConstructor
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtValueArgument
import org.jetbrains.kotlin.psi.KtWhenEntry
import org.jetbrains.kotlin.psi.KtWhenExpression

/**
 * The database openings of a Kotlin source file.
 *
 * ## What it reads
 *
 * The syntax tree - the compiler's own parser, shared with the other source-reading
 * gates ([KotlinPsi]). A name in a comment is not a call, and a call behind an alias
 * or behind a fully qualified name is a call.
 *
 * ## What counts as an opening
 *
 * A call of a seam that opens a database:
 *
 * - createSqlDriver - the driver the production code opens its databases on;
 * - buildInMemoryAppDatabase - the JVM seam that builds an in-memory database;
 * - AppDatabaseFactory.build - the production seam;
 * - Room.databaseBuilder and Room.inMemoryDatabaseBuilder - Room's builders.
 *
 * The seam is resolved, not guessed. A call counts only when the name is bound to
 * that seam: by an import, by an alias import, by a star import, by the file's own
 * package, or by a fully qualified name. The binding of an **object** is resolved
 * the same way, so an object imported under another name is still the object, and
 * a **member** of an opening object imported on its own is still the member.
 *
 * A local that holds an opening object is followed too: a val that holds
 * AppDatabaseFactory and then a call of build on it is an opening. The chain is
 * followed as well - a val that holds another val that holds the object is a val
 * that holds the object.
 *
 * The **initializer** of a local may be an expression and not only a name. The
 * shapes that are read are named in the code and are few: a name, a qualified
 * name, a conditional, a `when`, a block, a lambda, a call of `run` or of `with`,
 * and a qualified `let` that hands the receiver back. A shape that is not on the
 * list holds nothing this rule knows - the rule says so rather than guessing.
 *
 * A **receiver** opens as well. A call on an extension receiver of the opening type
 * - `this.build(...)` inside `fun AppDatabaseFactory.openForTest(...)` - is a call of
 * the seam, and so is the call that uses that receiver implicitly, without naming
 * it: `build(...)` in the same function.
 *
 * A **reference** that is handed away opens as well. The scanner cannot see whether
 * the receiver of `run(::createSqlDriver)` calls it, so a reference that leaves the
 * file - as an argument, as the value a function returns, or under a name somebody
 * uses - is an opening. A reference nobody uses is not, and a reference that merely
 * sits inside a lambda somebody else is handed does not leave the file either - unless
 * it is the **value** of that lambda, of a conditional or of a `when` inside it,
 * for those hand their value to whoever holds the lambda. A name
 * under which the reference sits is an alias: the reference leaves the file only when
 * that alias leaves it in turn, so a chain of aliases nobody uses holds nothing that
 * ever leaves — and a name that is only read and dropped lets nothing leave either:
 * a name that stands on its own in a block is read and dropped, in a block of a
 * function and in a block of a lambda alike - unless it is the value of a **lambda**,
 * for a lambda hands its last expression to whoever holds it.
 *
 * ## What shadows a seam
 *
 * A declaration of the same name shadows the seam **where it stands**, not
 * everywhere in the file. A function declared at the top level of the file
 * shadows the import for the whole file; a member of a class shadows it inside
 * that class; a local function shadows it inside the function it is declared in -
 * and inside that function only, not outside a lambda it is declared in. A
 * declaration inside an ordinary block - the body of an `if`, of a branch of a
 * `when`, of a `try` - is scoped to that block: it shadows the seam inside the
 * block and nowhere else, so a call of the seam after the block still reaches
 * the seam. A
 * property of the same name shadows it in the same way. A member of a class
 * shadows the seam inside that class and inside the inner classes that capture
 * its instance — a plain nested class does not capture it, so the member does not
 * shadow the seam there. A property of that name shadows the **import** of the
 * same name as well: a call whose receiver is the local is a call on the local,
 * and it opens only when the local holds the opening object. A name a property is bound
 * to is a use of that property only where the name resolves to it: a nearer
 * declaration of the same name is another name, and the property stays unused.

 * ## What else it reads
 *
 * Two questions the openings do not answer: whether the file manages a temporary
 * directory of its own, and whether it binds a seam that opens a database. The
 * fixture owns the directory of a database, so a file that binds the seam and
 * manages a directory beside it is mixing two owners.
 *
 * ## What it does not count
 *
 * An import that is never used, and a reference that is bound to a name nobody
 * uses. Neither opens anything *here* - and the rule says so rather than guessing.
 */
internal object DatabaseOpeningScanner {
    /** The top-level functions that open a database wherever they are called. */
    private val functionSeams =
        listOf(
            "com.singularity.todo.core.database.contract.createSqlDriver",
            "com.singularity.todo.core.database.buildInMemoryAppDatabase",
        )

    /** The members that open a database through the object that declares them. */
    private val memberSeams =
        listOf(
            "com.singularity.todo.core.database.AppDatabaseFactory.build",
            "androidx.room3.Room.databaseBuilder",
            "androidx.room3.Room.inMemoryDatabaseBuilder",
        )

    /** The calls that create or delete a temporary directory. */
    private val directoryCalls = setOf("createTempDirectory", "createTempFile", "deleteRecursively")

    /**
     * The operations on a temporary directory, by their qualified names.
     *
     * A name the file calls is read by its spelling - `createTempDirectory` is the
     * operation of that name wherever it comes from. An **alias** of an imported
     * operation is read by the name it is bound to, so an alias is an operation only
     * when it is an alias of one of these: a function of another library that happens
     * to have the same name is not a temporary directory of its own.
     */
    private val directorySeams =
        listOf(
            "java.nio.file.Files.createTempDirectory",
            "java.nio.file.Files.createTempFile",
            "kotlin.io.deleteRecursively",
            "kotlin.io.path.createTempDirectory",
            "kotlin.io.path.createTempFile",
            "kotlin.io.path.deleteRecursively",
        )

    /**
     * The openings of one source text, each named once.
     *
     * The names say what the file opens, so the gate can name the offence in its
     * failure message.
     */
    fun openingsIn(
        source: String,
        fileName: String = "Snippet.kt",
    ): List<String> {
        val file = KotlinPsi.file(fileName, source)
        val facts = Facts(file)
        val calls =
            PsiTreeUtil
                .collectElementsOfType(file, KtCallExpression::class.java)
                .mapNotNull { facts.openingIn(it) }
        return (calls + facts.escapedReferences()).distinct()
    }

    /**
     * Whether the file manages a temporary directory of its own.
     *
     * A directory that holds a database belongs to the fixture: a file that creates
     * or deletes one beside a database is a file that can leave it behind.
     */
    fun managesTemporaryDirectory(
        source: String,
        fileName: String = "Snippet.kt",
    ): Boolean {
        val file = KotlinPsi.file(fileName, source)
        val facts = Facts(file)
        return PsiTreeUtil
            .collectElementsOfType(file, KtCallExpression::class.java)
            .any { facts.managesDirectory(it) }
    }

    /**
     * Whether the file binds a seam that opens a database.
     *
     * The binding is what the file knows, not what it calls: an import, an alias
     * import, a star import, or the file's own package.
     */
    fun bindsDatabaseSeam(
        source: String,
        fileName: String = "Snippet.kt",
    ): Boolean {
        val file = KotlinPsi.file(fileName, source)
        return Facts(file).bindsSeam()
    }

    /** The receiver a call hangs on. */
    private sealed interface Receiver {
        /** The call names no receiver. */
        data object None : Receiver

        /** The call hangs on `this` - the extension receiver, or the class it stands in. */
        data object This : Receiver

        /** The call hangs on a name. */
        data class Named(val name: String) : Receiver
    }

    /** What this one file binds its names to. */
    private class Facts(private val file: KtFile) {
        /** The package of the file - a name it does not import is a name of it. */
        private val packageName = file.packageFqName.asString()

        /** The name a file binds to an imported declaration: the local name to the imported one. */
        private val bindings = mutableMapOf<String, String>()

        /** What a star import brings in: a package, or the members of an object. */
        private val starImports = mutableListOf<String>()

        /** The functions this file declares, each with the scopes it stands in. */
        private val declaredFunctions = declaredFunctions(file)

        /** The properties this file declares, each with the scopes it stands in. */
        private val declaredProperties = declaredProperties(file)

        /** The parameters this file declares, each with the scopes it stands in. */
        private val declaredParameters = declaredParameters(file)

        init {
            file.importDirectives.forEach { directive ->
                val imported = directive.importedFqName?.asString() ?: return@forEach
                if (directive.isAllUnder) {
                    starImports += imported
                } else {
                    val importedName = imported.substringAfterLast('.')
                    bindings[directive.aliasName ?: importedName] = imported
                }
            }
        }

        /** The opening this call makes, or null when it opens nothing. */
        fun openingIn(call: KtCallExpression): String? {
            val callee = (call.calleeExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return null
            return when (val receiver = receiverOf(call)) {
                Receiver.None -> unqualifiedOpening(call, callee) ?: implicitReceiverOpening(call, callee)
                Receiver.This -> thisOwner(call)?.let { owner -> memberOpening(owner, callee) }
                is Receiver.Named -> qualifiedOpening(call, receiver.name, callee)
            }
        }

        /** The seams a reference hands away to somebody else. */
        fun escapedReferences(): List<String> =
            PsiTreeUtil
                .collectElementsOfType(file, KtCallableReferenceExpression::class.java)
                .mapNotNull { reference ->
                    val seam = seamOf(reference) ?: return@mapNotNull null
                    if (escapes(reference)) seam else null
                }

        /** The seam a reference names, or null when it names none. */
        private fun seamOf(reference: KtCallableReferenceExpression): String? {
            val member = reference.callableReference.getReferencedName()
            val receiver = reference.receiverExpression ?: return seamOfName(reference, member)
            return seamOfMember(reference, receiver, member)
        }

        /** The seam a name in a reference names, or null when it names none. */
        private fun seamOfName(
            reference: KtCallableReferenceExpression,
            name: String,
        ): String? {
            if (isShadowed(reference, name)) return null
            val bound = bindings[name]
            if (bound != null) return if (bound in functionSeams || bound in memberSeams) bound else null
            val own = "$packageName.$name"
            if (own in functionSeams) return own
            return starImports
                .asSequence()
                .mapNotNull { star ->
                    functionSeams.firstOrNull { ownerOf(it) == star && memberOf(it) == name }
                        ?: memberSeams.firstOrNull { ownerOf(it) == star && memberOf(it) == name }
                }.firstOrNull()
        }

        /** The seam a qualified reference names, or null when it names none. */
        private fun seamOfMember(
            reference: KtCallableReferenceExpression,
            receiver: KtExpression,
            member: String,
        ): String? {
            val owner =
                if (receiver is KtThisExpression) {
                    thisOwner(reference)
                } else {
                    ownerOf(receiver.text.trim(), reference)
                } ?: return null
            return memberOpening(owner, member)
        }

        /**
         * Whether a reference leaves the file: as an argument, as the receiver of a
         * call, as the value a function returns, as the value of a block, or under a
         * name somebody uses.
         */
        private fun escapes(reference: KtCallableReferenceExpression): Boolean {
            if (isArgumentOf(reference)) return true
            if (isValueOfABlock(reference)) return true
            var element: PsiElement = reference
            var parent = reference.parent
            while (parent != null && parent !is KtFile) {
                if (leavesThrough(parent, element)) return true
                element = parent
                parent = parent.parent
            }
            return false
        }

        /**
         * Whether the reference is the argument of a call: it leaves the file.
         *
         * The argument has to be the reference itself. A reference that sits in the
         * body of a lambda somebody is handed does not leave the file - the lambda
         * is the argument, and the reference is a statement in it. Parentheses are
         * no barrier: the argument is the reference however many of them stand
         * around it.
         */
        private fun isArgumentOf(reference: KtCallableReferenceExpression): Boolean {
            var parent: PsiElement? = reference.parent
            while (parent is KtParenthesizedExpression) parent = parent.parent
            return parent is KtValueArgument
        }

        /** Whether a reference leaves the file through the element it stands in. */
        private fun leavesThrough(
            parent: PsiElement,
            element: PsiElement,
        ): Boolean =
            when (parent) {
                is KtValueArgument -> false
                is KtReturnExpression -> true
                is KtNamedFunction -> parent.bodyExpression === element && parent.bodyExpression !is KtBlockExpression
                is KtQualifiedExpression -> parent.receiverExpression === element
                is KtProperty -> propertyIsUsed(declarationOf(parent))
                else -> false
            }

        /**
         * Whether a property is used where it stands.
         *
         * A name that appears elsewhere in the file is not a use of this property: a
         * local of another scope, or of another declaration, is another name.
         */
        private fun propertyIsUsed(
            declaration: Declaration<KtProperty>,
            seen: Set<PsiElement> = emptySet(),
        ): Boolean {
            val name = declaration.declaration.name ?: return false
            if (declaration.declaration in seen) return false
            return PsiTreeUtil
                .collectElementsOfType(file, KtNameReferenceExpression::class.java)
                .any { reference ->
                    reference.getReferencedName() == name &&
                        visibleAt(declaration, reference) &&
                        nearestDeclaration(reference, name) === declaration.declaration &&
                        useEscapes(reference, declaration, seen)
                }
        }

        /**
         * Whether a use of the property lets the value it holds leave the file.
         *
         * A property whose initializer is nothing but the name is an alias: the
         * value it holds leaves the file only when that alias leaves it in turn. A
         * chain of aliases that nobody uses holds nothing that ever leaves, so the
         * reference it started from does not open anything either.
         *
         * A use that reads the name and drops the result - a name that stands on its
         * own in a block - lets nothing leave either: the value is read and thrown
         * away. Every other use is read as an escape: a call of it, an argument, a
         * returned value, a receiver, a name somebody hands on - the scanner cannot
         * tell them apart, and a gate that reports a shape it cannot judge is a gate
         * nobody keeps.
         */
        private fun useEscapes(
            reference: KtNameReferenceExpression,
            declaration: Declaration<KtProperty>,
            seen: Set<PsiElement>,
        ): Boolean {
            val alias = aliasOf(reference) ?: return !isDiscarded(reference)
            return propertyIsUsed(alias, seen + declaration.declaration)
        }

        /**
         * Whether the name stands on its own in a block, and its result is dropped.
         *
         * A name that stands on its own in a block is read and dropped - unless it
         * is the value of a **lambda**, for a lambda hands its last expression to
         * whoever holds it. A block-bodied function returns `Unit`, so its last
         * statement is dropped there too.
         */
        private fun isDiscarded(reference: KtNameReferenceExpression): Boolean {
            var parent: PsiElement? = reference.parent
            while (parent is KtParenthesizedExpression) {
                parent = parent.parent
            }
            if (parent !is KtBlockExpression) return false
            return !isValueOfABlock(reference)
        }

        /**
         * Whether the element is the value of the block it stands in.
         *
         * The value of a **lambda** is its last statement: whoever holds the
         * lambda receives it, so a name that is that value leaves the file - it is
         * read, but not dropped.
         *
         * The value of a lambda may be a **conditional** or a `when`: the value of
         * the expression is the value of the branch that is taken, so a name that
         * is the value of a branch is the value of the lambda - and it leaves the
         * file as well. The subject of a `when` is not such a value: it is the
         * value the branches are chosen by.
         *
         * A **block-bodied function** returns `Unit`, so its last statement is
         * dropped there as well: only an expression-bodied function and an
         * explicit `return` hand a value to the caller.
         */
        private fun isValueOfABlock(element: PsiElement): Boolean {
            val parent = element.parent
            return when {
                parent is KtParenthesizedExpression -> isValueOfABlock(parent)
                parent is KtContainerNodeForControlStructureBody -> isValueOfABlock(parent)
                parent is KtIfExpression -> isValueOfABlock(parent)
                parent is KtWhenEntry -> parent.parent?.let { isValueOfABlock(it) } ?: false
                parent is KtBlockExpression -> isTheValueOfTheBlock(element, parent)
                else -> false
            }
        }

        /**
         * Whether the element is the value of the block it stands in.
         *
         * The block has to hand its last statement on: a block that ends in another
         * statement drops the one before it. The block is the value of the lambda when
         * it is the body of one, and the value of a branch when it is the body of a
         * branch - and then the branch is the value of the lambda in its turn.
         */
        private fun isTheValueOfTheBlock(
            element: PsiElement,
            block: KtBlockExpression,
        ): Boolean {
            if (block.statements.lastOrNull() !== element) return false
            return when (block.parent) {
                is KtFunctionLiteral -> true
                is KtIfExpression, is KtWhenEntry, is KtContainerNodeForControlStructureBody -> isValueOfABlock(block)
                else -> false
            }
        }

        /** The property whose initializer is exactly this name, if there is one. */
        private fun aliasOf(reference: KtNameReferenceExpression): Declaration<KtProperty>? {
            var element: PsiElement = reference
            var parent: PsiElement? = reference.parent
            while (parent is KtParenthesizedExpression) {
                element = parent
                parent = parent.parent
            }
            val property = parent as? KtProperty ?: return null
            if (property.initializer !== element) return null
            return declarationOf(property)
        }

        /**
         * The declaration a name stands for where it is written: the nearest one
         * visible there.
         *
         * A declaration inside a scope is nearer than one outside it, and a local of
         * a function is nearer than a member of a class. The nearest declaration of a
         * name is the one the name means - so a nearer declaration of the same name
         * hides the farther one.
         */
        private fun nearestDeclaration(
            reference: KtNameReferenceExpression,
            name: String,
        ): PsiElement? {
            val candidates =
                declaredProperties.filter { it.declaration.name == name }.map { it.declaration } +
                    declaredFunctions.filter { it.declaration.name == name }.map { it.declaration } +
                    declaredParameters.filter { it.declaration.name == name }.map { it.declaration }
            return candidates
                .filter { candidate -> visibleAt(declarationOf(candidate), reference) }
                .maxByOrNull { candidate -> depthOf(candidate) }
        }

        /**
         * The nearest declaration of that name that is visible where the element
         * stands: a property, a parameter or a function.
         *
         * A declaration inside a scope is nearer than one outside it, and a local of
         * a function is nearer than a member of a class. The nearest declaration of a
         * name is the one the name means - so a nearer declaration of the same name
         * hides the farther one, and the import of that name is out of the way.
         */
        private fun nearestVisible(
            name: String,
            element: PsiElement,
        ): PsiElement? =
            (
                declaredProperties.filter { it.declaration.name == name }.map { it.declaration } +
                    declaredParameters.filter { it.declaration.name == name }.map { it.declaration } +
                    declaredFunctions.filter { it.declaration.name == name }.map { it.declaration }
            ).filter { candidate -> visibleAt(declarationOf(candidate), element) }
                .maxByOrNull { candidate -> depthOf(candidate) }

        /** How deep a declaration stands: the scopes that enclose it. */
        private fun depthOf(element: PsiElement): Int {
            val declaration = declarationOf(element)
            val parameter = if (element is KtParameter) 1 else 0
            return declaration.blocks.size + declaration.classes.size + parameter
        }

        /** A call of a name on its own: the seam it opens, if it opens one. */
        private fun unqualifiedOpening(
            call: KtCallExpression,
            name: String,
        ): String? {
            if (isShadowed(call, name)) return null
            val bound = bindings[name]
            if (bound != null) return if (bound in functionSeams || bound in memberSeams) bound else null
            val own = "$packageName.$name"
            if (own in functionSeams) return own
            return starImports
                .asSequence()
                .mapNotNull { star ->
                    functionSeams.firstOrNull { ownerOf(it) == star && memberOf(it) == name }
                        ?: memberSeams.firstOrNull { ownerOf(it) == star && memberOf(it) == name }
                }.firstOrNull()
        }

        /**
         * A call that names no receiver, inside a function whose **extension receiver**
         * is an opening object: the receiver is used implicitly, and the call opens.
         */
        private fun implicitReceiverOpening(
            call: KtCallExpression,
            callee: String,
        ): String? {
            if (isShadowed(call, callee)) return null
            val owner = extensionOwnerAt(call) ?: return null
            return memberOpening(owner, callee)
        }

        /** A call through a receiver: the seam it opens, if it opens one. */
        private fun qualifiedOpening(
            call: KtCallExpression,
            receiver: String,
            callee: String,
        ): String? {
            if ('.' in receiver) {
                // A fully qualified name names the seam in full, and needs no import to be one.
                val full = "$receiver.$callee"
                return if (full in functionSeams || full in memberSeams) full else null
            }
            val owner = ownerOf(receiver, call) ?: return null
            return memberOpening(owner, callee)
        }

        /** The member of an opening object a call names, if it is one. */
        private fun memberOpening(
            owner: String,
            callee: String,
        ): String? = memberSeams.firstOrNull { ownerOf(it) == owner && memberOf(it) == callee }

        /** The object a receiver stands for, or null when it stands for nothing known. */
        private fun ownerOf(
            receiver: String,
            element: PsiElement,
        ): String? {
            val local = nearestVisible(receiver, element)
            if (local != null) {
                // A local of that name shadows the import of the same name where
                // it stands: the receiver is the local, so the call is a call on
                // the local - and it opens only if the local holds the object.
                return when (local) {
                    is KtProperty -> ownerHeldBy(declarationOf(local), mutableSetOf())
                    is KtParameter -> ownerOfParameter(local)
                    else -> null
                }
            }
            val candidates =
                listOfNotNull(
                    receiver.takeIf { '.' in it },
                    bindings[receiver],
                    "$packageName.$receiver",
                ) + starImports.map { "$it.$receiver" }
            return candidates.firstOrNull { candidate -> memberSeams.any { ownerOf(it) == candidate } }
        }

        /** The object a parameter holds, when its type is the opening object. */
        private fun ownerOfParameter(parameter: KtParameter): String? =
            parameter.typeReference?.text?.let { type -> ownerOfType(type) }

        /**
         * The object a property holds, when its initializer names one.
         *
         * A property may hold the opening object through another property: an alias
         * of a local that holds it is a local that holds it. The chain is followed,
         * and a cycle in it ends the walk.
         */
        private fun ownerHeldBy(
            declaration: Declaration<KtProperty>,
            visited: MutableSet<KtProperty>,
        ): String? {
            val property = declaration.declaration
            if (!visited.add(property)) return null
            val initializer = initializerOf(property) ?: return null
            return ownerOfExpression(initializer, visited)
        }

        /**
         * The object an expression holds, or null when it holds none this rule knows.
         *
         * The set of expressions is **small and named**, on purpose. A rule that
         * guesses cannot be kept, and the shapes below are the ones a reader can
         * hold in their head:
         *
         * - a name, and a qualified name that names the object itself;
         * - a conditional and a `when`, whose branches must **all** hold the same
         *   object - a conditional that holds the object in one branch and
         *   something else in the other holds nothing this rule knows;
         * - a block and a lambda, whose **last** expression is their value;
         * - a call of `run` or `with`, whose lambda hands the value back - the
         *   two calls whose result is what the lambda returns. A call that hands
         *   its **receiver** back - `let`, `apply`, `also` - does not, so the
         *   value of the lambda is not the value of the call;
         * - a qualified `let` whose lambda hands the receiver back - the object
         *   itself, named on the left of the dot.
         *
         * This is not an analysis of what an expression evaluates to: a shape
         * that is not on the list holds nothing this rule knows, and the rule
         * says so rather than guessing.
         */
        private fun ownerOfExpression(
            expression: KtExpression,
            visited: MutableSet<KtProperty>,
        ): String? =
            when (val unwrapped = unwrap(expression)) {
                is KtNameReferenceExpression -> ownerOfName(unwrapped, visited)
                is KtDotQualifiedExpression -> ownerOfQualified(unwrapped, visited)
                is KtIfExpression -> ownerOfBranches(listOfNotNull(unwrapped.then, unwrapped.`else`), visited)
                is KtWhenExpression -> ownerOfBranches(whenBodies(unwrapped), visited)
                is KtBlockExpression -> lastExpression(unwrapped)?.let { ownerOfExpression(it, visited) }
                is KtLambdaExpression -> lastExpression(unwrapped)?.let { ownerOfExpression(it, visited) }
                is KtCallExpression -> ownerOfCall(unwrapped, visited)
                else -> null
            }

        /**
         * The object every branch of a conditional or of a `when` holds, or null.
         *
         * All the branches must hold **the same** object. A branch that holds
         * something else - or something this rule cannot judge - makes the whole
         * expression unknown, because the value of the expression is not decided.
         */
        private fun ownerOfBranches(
            branches: List<KtExpression>,
            visited: MutableSet<KtProperty>,
        ): String? {
            if (branches.isEmpty()) return null
            val owners = branches.map { ownerOfExpression(it, visited) }.toSet()
            return owners.singleOrNull()
        }

        /** The bodies of the branches of a `when`, the `else` branch among them. */
        private fun whenBodies(expression: KtWhenExpression): List<KtExpression> =
            expression.entries.mapNotNull { it.expression }

        /**
         * The object a call of `run` or of `with` holds, or null.
         *
         * The result of those two calls is what their lambda returns, so the value
         * of the lambda is the value of the call. A call that returns its **receiver**
         * instead is not one of them, and its lambda says nothing about the value of
         * the call.
         */
        private fun ownerOfCall(
            call: KtCallExpression,
            visited: MutableSet<KtProperty>,
        ): String? {
            val callee = call.calleeExpression?.text ?: return null
            if (callee != "run" && callee != "with") return null
            val lambda = call.lambdaArguments.singleOrNull()?.getLambdaExpression() ?: return null
            return lastExpression(lambda)?.let { ownerOfExpression(it, visited) }
        }

        /**
         * The object a qualified expression holds, or null.
         *
         * A fully qualified name of the object is the object. A qualified `let`
         * whose lambda hands the receiver back holds the receiver - and the receiver
         * is the object only when the name on the left of the dot resolves to it.
         */
        private fun ownerOfQualified(
            expression: KtDotQualifiedExpression,
            visited: MutableSet<KtProperty>,
        ): String? {
            val fullyQualified = expression.text.takeIf { full -> memberSeams.any { ownerOf(it) == full } }
            val receiver = receiverOfALet(expression)
            val owner = receiver?.let { ownerOfName(it, visited) }
            return fullyQualified ?: owner
        }

        /**
         * The receiver of a qualified `let` whose lambda hands the receiver back.
         *
         * A `let` hands the **receiver** to its lambda, so the value of the call is
         * the receiver - and not the value of the lambda. The receiver is the object
         * only when the lambda hands it back, which is what `let { it }` does.
         */
        private fun receiverOfALet(expression: KtDotQualifiedExpression): KtNameReferenceExpression? {
            val selector = expression.selectorExpression as? KtCallExpression
            val isALet = selector?.calleeExpression?.text == "let"
            val lambda =
                selector
                    ?.takeIf { isALet }
                    ?.lambdaArguments
                    ?.singleOrNull()
                    ?.getLambdaExpression()
            val body = lambda?.let { lastExpression(it) }
            val handsTheReceiverBack = body is KtNameReferenceExpression && body.getReferencedName() == "it"
            val receiver = unwrap(expression.receiverExpression) as? KtNameReferenceExpression
            return if (handsTheReceiverBack) receiver else null
        }

        /**
         * The value of a block or of a lambda: its **last** expression.
         *
         * A lambda hands its last expression to whoever holds it, and a block is
         * the body of a function or of a lambda.
         */
        private fun lastExpression(expression: KtExpression?): KtExpression? =
            when (expression) {
                null -> null
                is KtLambdaExpression -> lastExpression(expression.bodyExpression)
                is KtBlockExpression -> expression.statements.lastOrNull()
                else -> expression
            }

        /**
         * The object a name in an initializer stands for, or null when it stands for
         * none this rule knows.
         *
         * The **declaration** comes first: a local of that name shadows the import
         * of the same name, so an initializer that names the local names the local -
         * and the local is what the property holds. A name that no declaration
         * shadows is the import it is bound to, the name of the file's own package,
         * or a name a **star import** brings in.
         */
        private fun ownerOfName(
            reference: KtNameReferenceExpression,
            visited: MutableSet<KtProperty>,
        ): String? {
            val name = reference.getReferencedName()
            val nearest = nearestDeclaration(reference, name)
            if (nearest != null) {
                return when (nearest) {
                    is KtProperty -> ownerHeldBy(declarationOf(nearest), visited)
                    is KtParameter -> ownerOfParameter(nearest)
                    else -> null
                }
            }
            return bindings[name]?.takeIf { bound -> memberSeams.any { ownerOf(it) == bound } }
                ?: "$packageName.$name".takeIf { own -> memberSeams.any { ownerOf(it) == own } }
                ?: starImports
                    .asSequence()
                    .mapNotNull { star ->
                        "$star.$name".takeIf { own -> memberSeams.any { ownerOf(it) == own } }
                    }.firstOrNull()
        }

        /**
         * The expression a property starts with, without the parentheses around it.
         *
         * A parenthesized initializer holds the same object as an unparenthesized
         * one - `val factory = (AppDatabaseFactory)` holds the factory - so the
         * parentheses are no barrier to the resolution.
         */
        private fun initializerOf(property: KtProperty): KtExpression? {
            var initializer: KtExpression? = property.initializer
            while (initializer is KtParenthesizedExpression) initializer = initializer.expression
            return initializer
        }

        /** Whether a declaration of the same name shadows the seam where the call stands. */
        private fun isShadowed(
            element: PsiElement,
            name: String,
        ): Boolean = nearestVisible(name, element) != null

        /**
         * Whether a declaration is visible where the element stands.
         *
         * A local is visible from its own text onwards: a variable does not shadow a
         * name above it, so a call of the seam above the declaration of a local of the
         * same name is still a call of the seam.
         */
        private fun visibleAt(
            declaration: Declaration<*>,
            element: PsiElement,
        ): Boolean {
            if (!isVisible(declaration, scopesAt(element))) return false
            if (declaration.blocks.isEmpty()) return true
            return declaration.declaration.textOffset < element.textOffset
        }

        /** Whether a call manages a temporary directory. */
        fun managesDirectory(call: KtCallExpression): Boolean {
            val callee = (call.calleeExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return false
            if (!isDirectoryOperation(callee)) return false
            return !isShadowed(call, callee)
        }

        /**
         * Whether a name is an operation on a temporary directory.
         *
         * The name is the one the file calls, and an **alias** of an imported
         * operation is the operation it aliases: the resolution of the seams is
         * done through the imports, and the operations on a directory are resolved
         * the same way - otherwise the directory part of the rule would be weaker
         * than the opening part of it.
         */
        private fun isDirectoryOperation(callee: String): Boolean {
            val bound = bindings[callee]
            if (bound != null) return bound in directorySeams
            return callee in directoryCalls
        }

        /**
         * Whether the file binds a seam that opens a database.
         *
         * A binding is an import, an alias import, a star import, or the file's own
         * package: the seam is known to the file whether or not the file calls it.
         */
        fun bindsSeam(): Boolean {
            if (bindings.values.any { it in functionSeams || it in memberSeams }) return true
            val owners = (functionSeams + memberSeams).map { ownerOf(it) }.toSet()
            return owners.contains(packageName) || starImports.any { owners.contains(it) }
        }

        /**
         * Whether a declaration is visible where the call stands.
         *
         * A declaration at the top level of the file is visible everywhere in it; a
         * declaration inside a class is visible inside that class; a declaration inside
         * a function is visible inside that function - and inside the lambdas of it,
         * but not outside them.
         */
        private fun isVisible(
            declaration: Declaration<*>,
            scopes: Scopes,
        ): Boolean =
            when {
                declaration.blocks.isNotEmpty() -> scopes.blocks.endsWith(declaration.blocks)
                declaration.classes.isNotEmpty() -> visibleInClasses(declaration.classes.first(), scopes)
                else -> true
            }

        /**
         * Whether a member of a class is visible where the element stands.
         *
         * A member of a class is visible inside that class, and inside the inner
         * classes that capture its instance. A plain nested class does **not**
         * capture the instance of the class it is nested in, so a member of that
         * class is not visible there: the name means something else there, and the
         * seam the name shadows is the seam the call reaches.
         */
        private fun visibleInClasses(
            owner: KtClassOrObject,
            scopes: Scopes,
        ): Boolean {
            val index = scopes.classes.indexOfFirst { it === owner }
            if (index < 0) return false
            if (index == 0) return true
            return scopes.classes.take(index).all { capturesInstance(it) }
        }

        /** Whether a class carries the instance of the class it stands in. */
        private fun capturesInstance(element: KtClassOrObject): Boolean =
            when (element) {
                is KtObjectDeclaration -> false
                is KtClass -> element.isInner() || !isMemberOfClass(element)
                else -> true
            }

        /** Whether the class is a member of another class, and not a local class. */
        private fun isMemberOfClass(element: KtClassOrObject): Boolean {
            val body = element.parent as? KtClassBody ?: return false
            return body.parent is KtClassOrObject
        }

        /** The classes and the blocks that enclose the element, innermost first. */
        private fun scopesAt(element: PsiElement): Scopes {
            val classes = mutableListOf<KtClassOrObject>()
            val blocks = mutableListOf<PsiElement>()
            var parent = element.parent
            while (parent != null && parent !is KtFile) {
                when (parent) {
                    is KtClassOrObject -> classes += parent
                    is KtNamedFunction, is KtLambdaExpression, is KtBlockExpression -> blocks += parent
                }
                parent = parent.parent
            }
            return Scopes(classes, blocks)
        }

        /** The receiver a call hangs on. */
        private fun receiverOf(call: KtCallExpression): Receiver {
            val qualified = call.parent as? KtQualifiedExpression ?: return Receiver.None
            if (qualified.selectorExpression !== call) return Receiver.None
            return when (val receiver = unwrap(qualified.receiverExpression)) {
                is KtNameReferenceExpression -> Receiver.Named(receiver.getReferencedName())
                is KtDotQualifiedExpression -> Receiver.Named(receiver.text.trim())
                is KtThisExpression -> Receiver.This
                else -> Receiver.None
            }
        }

        /**
         * The expression without the parentheses around it.
         *
         * Parentheses are no barrier to the receiver: `(factory).build(...)` is a
         * call on the factory, and the factory is the same object the call would
         * reach without them.
         */
        private fun unwrap(expression: KtExpression): KtExpression {
            var unwrapped = expression
            while (unwrapped is KtParenthesizedExpression) {
                val inner = unwrapped.expression ?: break
                unwrapped = inner
            }
            return unwrapped
        }

        /**
         * The opening object an extension receiver names, or null when it names none.
         *
         * The receiver of the function the call stands in is the `this` of that
         * function - and the implicit receiver of the calls inside it.
         */
        private fun extensionOwnerAt(call: PsiElement): String? {
            var parent = call.parent
            while (parent != null && parent !is KtFile) {
                if (parent is KtNamedFunction) {
                    val receiver = parent.receiverTypeReference
                    if (receiver != null) return ownerOfType(receiver.text)
                }
                parent = parent.parent
            }
            return null
        }

        /** The opening object a `this` stands for, or null when it stands for none. */
        private fun thisOwner(call: PsiElement): String? {
            extensionOwnerAt(call)?.let { return it }
            var parent = call.parent
            while (parent != null && parent !is KtFile) {
                if (parent is KtClassOrObject) {
                    val name = parent.name ?: return null
                    val own = "$packageName.$name"
                    return if (memberSeams.any { ownerOf(it) == own }) own else null
                }
                parent = parent.parent
            }
            return null
        }

        /** The opening object a type names, or null when it names none. */
        private fun ownerOfType(type: String): String? {
            val named = type.substringBefore('?').trim()
            val name = named.substringAfterLast('.')
            val candidates =
                listOfNotNull(
                    named.takeIf { '.' in it },
                    bindings[name],
                    "$packageName.$name",
                ) + starImports.map { "$it.$name" }
            return candidates.firstOrNull { candidate -> memberSeams.any { ownerOf(it) == candidate } }
        }
    }

    /** The classes and the blocks that enclose a declaration, innermost first. */
    private class Declaration<T : PsiElement>(
        val declaration: T,
        val classes: List<KtClassOrObject>,
        val blocks: List<PsiElement>,
    )

    /** The classes and the blocks that enclose a call, innermost first. */
    private class Scopes(val classes: List<KtClassOrObject>, val blocks: List<PsiElement>)

    /** The functions of the file, each with the scopes it stands in. */
    private fun declaredFunctions(file: KtFile): List<Declaration<KtNamedFunction>> =
        PsiTreeUtil
            .collectElementsOfType(file, KtNamedFunction::class.java)
            .map { function -> declarationOf(function) }

    /** The properties of the file, each with the scopes it stands in. */
    private fun declaredProperties(file: KtFile): List<Declaration<KtProperty>> =
        PsiTreeUtil
            .collectElementsOfType(file, KtProperty::class.java)
            .map { property -> declarationOf(property) }

    /**
     * The parameters of the functions and of the lambdas of the file, each with the
     * scopes it stands in.
     *
     * A parameter of a constructor is left out: it is visible in the class body and
     * nowhere else, and the scanner cannot tell those places apart - so it does not
     * let it shadow anything, and errs towards reporting a call it cannot resolve.
     * A parameter of a constructor that is a **property** - one declared with `val`
     * or with `var` - is a different thing: it is a property of the class, it is
     * visible in the whole class, and it shadows an import of the same name there.
     */
    private fun declaredParameters(file: KtFile): List<Declaration<KtParameter>> =
        PsiTreeUtil
            .collectElementsOfType(file, KtParameter::class.java)
            .filter { parameter ->
                val owner = parameter.parent?.parent
                val isParameterOfAFunction = owner is KtNamedFunction || owner is KtFunctionLiteral
                val isPropertyOfAClass = owner is KtPrimaryConstructor && parameter.hasValOrVar()
                isParameterOfAFunction || isPropertyOfAClass
            }.map { parameter -> declarationOf(parameter) }

    /** The scopes a declaration stands in. */
    private fun <T : PsiElement> declarationOf(element: T): Declaration<T> {
        val classes = mutableListOf<KtClassOrObject>()
        val blocks = mutableListOf<PsiElement>()
        var parent = element.parent
        while (parent != null && parent !is KtFile) {
            when (parent) {
                is KtClassOrObject -> classes += parent
                is KtNamedFunction, is KtLambdaExpression, is KtBlockExpression -> blocks += parent
            }
            parent = parent.parent
        }
        return Declaration(element, classes, blocks)
    }

    /** Whether the list ends with exactly these scopes. */
    private fun List<PsiElement>.endsWith(scopes: List<PsiElement>): Boolean =
        size >= scopes.size && scopes.indices.all { index -> this[size - scopes.size + index] === scopes[index] }

    /** The object a member of it belongs to: everything before the member's name. */
    private fun ownerOf(qualified: String): String = qualified.substringBeforeLast('.')

    /** The name of the member itself. */
    private fun memberOf(qualified: String): String = qualified.substringAfterLast('.')
}
