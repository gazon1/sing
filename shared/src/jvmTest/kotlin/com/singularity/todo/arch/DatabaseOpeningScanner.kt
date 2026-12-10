package com.singularity.todo.arch

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty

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
 * AppDatabaseFactory and then a call of build on it is an opening.
 *
 * ## What shadows a seam
 *
 * A declaration of the same name shadows the seam **where it stands**, not
 * everywhere in the file. A function declared at the top level of the file
 * shadows the import for the whole file; a member of a class shadows it inside
 * that class; a local function shadows it inside the function it is declared in.
 * A helper of the same name in a nested class does not shadow the seam in an
 * unrelated scope, and the seam there is still an opening.
 *
 * ## What it does not count
 *
 * A reference that nobody calls. A callable reference to the seam, handed to
 * another function, or an import that is never used, opens nothing *here* - whether
 * the receiver of the reference calls it is not visible in this file. The rule
 * says so rather than guessing.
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
        return PsiTreeUtil
            .collectElementsOfType(file, KtCallExpression::class.java)
            .mapNotNull { facts.openingIn(it) }
            .distinct()
    }

    /** What this one file binds its names to. */
    private class Facts(file: KtFile) {
        /** The package of the file - a name it does not import is a name of it. */
        private val packageName = file.packageFqName.asString()

        /** The name a file binds to an imported declaration: the local name to the imported one. */
        private val bindings = mutableMapOf<String, String>()

        /** What a star import brings in: a package, or the members of an object. */
        private val starImports = mutableListOf<String>()

        /** The functions this file declares, each with the scope it stands in. */
        private val declaredFunctions = declaredFunctions(file)

        /** The properties this file declares, each with the scope it stands in. */
        private val declaredProperties = declaredProperties(file)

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
            val receiver = receiverNameOf(call)
            return if (receiver == null) {
                unqualifiedOpening(call, callee)
            } else {
                qualifiedOpening(call, receiver, callee)
            }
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
            return memberSeams.firstOrNull { ownerOf(it) == owner && memberOf(it) == callee }
        }

        /** The object a receiver stands for, or null when it stands for nothing known. */
        private fun ownerOf(
            receiver: String,
            call: KtCallExpression,
        ): String? {
            bindings[receiver]?.let { bound ->
                if (memberSeams.any { ownerOf(it) == bound }) return bound
            }
            val own = "$packageName.$receiver"
            if (memberSeams.any { ownerOf(it) == own }) return own
            starImports.forEach { star ->
                val candidate = "$star.$receiver"
                if (memberSeams.any { ownerOf(it) == candidate }) return candidate
            }
            return holderOf(receiver, call)
        }

        /** The object a local holds, or null when it holds none this rule knows. */
        private fun holderOf(
            name: String,
            call: KtCallExpression,
        ): String? {
            val scopes = scopesAt(call)
            declaredProperties.forEach { (property, home, host) ->
                if (property.name != name) return@forEach
                if (!isVisible(home, host, scopes)) return@forEach
                ownerHeldBy(property)?.let { return it }
            }
            return null
        }

        /** The object a property holds, when its initializer names one. */
        private fun ownerHeldBy(property: KtProperty): String? {
            val initializer = property.initializer ?: return null
            return when (initializer) {
                is KtNameReferenceExpression -> {
                    val name = initializer.getReferencedName()
                    bindings[name]?.takeIf { bound -> memberSeams.any { ownerOf(it) == bound } }
                        ?: "$packageName.$name".takeIf { own -> memberSeams.any { ownerOf(it) == own } }
                }

                is KtDotQualifiedExpression -> {
                    initializer.text.takeIf { full -> memberSeams.any { ownerOf(it) == full } }
                }

                else -> {
                    null
                }
            }
        }

        /** Whether a declaration of the same name shadows the seam where the call stands. */
        private fun isShadowed(
            call: KtCallExpression,
            name: String,
        ): Boolean {
            val scopes = scopesAt(call)
            return declaredFunctions.any { (declared, home, host) ->
                declared.name == name && isVisible(home, host, scopes)
            }
        }

        /**
         * Whether a declaration is visible where the call stands.
         *
         * A declaration at the top level of the file is visible everywhere in it; a
         * declaration inside a class or inside a function is visible only where that
         * class or function encloses the call.
         */
        private fun isVisible(
            home: KtClassOrObject?,
            host: KtNamedFunction?,
            scopes: List<Any>,
        ): Boolean =
            when {
                home == null && host == null -> true
                home != null -> scopes.any { it === home }
                else -> scopes.any { it === host }
            }

        /** The classes and the functions that enclose the call, innermost first. */
        private fun scopesAt(call: KtCallExpression): List<Any> {
            val scopes = mutableListOf<Any>()
            var parent = call.parent
            while (parent != null && parent !is KtFile) {
                if (parent is KtClassOrObject || parent is KtNamedFunction) scopes += parent
                parent = parent.parent
            }
            return scopes
        }

        /** The name the receiver a call hangs on has, or null when it hangs on none. */
        private fun receiverNameOf(call: KtCallExpression): String? {
            val qualified = call.parent as? KtDotQualifiedExpression ?: return null
            if (qualified.selectorExpression !== call) return null
            return when (val receiver = qualified.receiverExpression) {
                is KtNameReferenceExpression -> receiver.getReferencedName()
                is KtDotQualifiedExpression -> receiver.text.trim()
                else -> null
            }
        }
    }

    /** A declaration, the class it stands in, and the function it stands in. */
    private typealias Declaration<T> = Triple<T, KtClassOrObject?, KtNamedFunction?>

    /** The functions of the file, each with the class and the function it stands in. */
    private fun declaredFunctions(file: KtFile): List<Declaration<KtNamedFunction>> =
        PsiTreeUtil
            .collectElementsOfType(file, KtNamedFunction::class.java)
            .map { function -> Triple(function, classAround(function), functionAround(function)) }

    /** The properties of the file, each with the class and the function it stands in. */
    private fun declaredProperties(file: KtFile): List<Declaration<KtProperty>> =
        PsiTreeUtil
            .collectElementsOfType(file, KtProperty::class.java)
            .map { property -> Triple(property, classAround(property), functionAround(property)) }

    /** The class a declaration stands in, or null when it stands in none. */
    private fun classAround(declaration: PsiElement): KtClassOrObject? {
        var parent = declaration.parent
        while (parent != null) {
            if (parent is KtClassOrObject) return parent
            parent = parent.parent
        }
        return null
    }

    /** The function a declaration stands in, or null when it stands in none. */
    private fun functionAround(declaration: PsiElement): KtNamedFunction? {
        var parent = declaration.parent
        while (parent != null) {
            if (parent is KtNamedFunction) return parent
            if (parent is KtClassOrObject) return null
            parent = parent.parent
        }
        return null
    }

    /** The object a member of it belongs to: everything before the member's name. */
    private fun ownerOf(qualified: String): String = qualified.substringBeforeLast('.')

    /** The name of the member itself. */
    private fun memberOf(qualified: String): String = qualified.substringAfterLast('.')
}
