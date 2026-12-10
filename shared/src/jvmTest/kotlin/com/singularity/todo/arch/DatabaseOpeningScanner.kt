package com.singularity.todo.arch

import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction

/**
 * The database openings of a Kotlin source file.
 *
 * ## What it reads
 *
 * The syntax tree — the compiler's own parser, shared with the other source-reading
 * gates ([KotlinPsi]). A name in a comment is not a call, and a call behind an alias
 * or behind a fully qualified name is a call.
 *
 * ## What counts as an opening
 *
 * A call of a seam that opens a database:
 *
 * - `createSqlDriver` — the driver the production code opens its databases on;
 * - `buildInMemoryAppDatabase` — the JVM seam that builds an in-memory database;
 * - `AppDatabaseFactory.build(…)` — the production seam;
 * - `Room.databaseBuilder(…)` and `Room.inMemoryDatabaseBuilder(…)` — Room's builders.
 *
 * The seam is resolved, not guessed. A call counts only when the name is bound to
 * that seam: by an import, by an alias import, by a star import, by the file's own
 * package, or by a fully qualified name. A file that declares a function of the same
 * name has a helper, and a call of a helper opens nothing.
 *
 * ## What it does not count
 *
 * A reference that nobody calls. `::createSqlDriver` handed to another function, or
 * an import that is never used, opens nothing *here* — whether the receiver of the
 * reference calls it is not visible in this file. A local variable that holds the
 * factory and calls it through the variable is a call the file makes, but the
 * variable is not a name this scanner can resolve; the rule says so rather than
 * guessing.
 */
internal object DatabaseOpeningScanner {
    /** A top-level function that opens a database. */
    private data class FunctionSeam(val pkg: String, val name: String)

    /** An object whose member opens a database. */
    private data class MemberSeam(val pkg: String, val owner: String, val member: String)

    /** The functions that open a database wherever they are called. */
    private val functionSeams =
        listOf(
            FunctionSeam("com.singularity.todo.core.database.contract", "createSqlDriver"),
            FunctionSeam("com.singularity.todo.core.database", "buildInMemoryAppDatabase"),
        )

    /** The members that open a database through the object that declares them. */
    private val memberSeams =
        listOf(
            MemberSeam("com.singularity.todo.core.database", "AppDatabaseFactory", "build"),
            MemberSeam("androidx.room3", "Room", "databaseBuilder"),
            MemberSeam("androidx.room3", "Room", "inMemoryDatabaseBuilder"),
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
        /** What an imported name stands for: the package and the name it was imported under. */
        private data class Binding(val pkg: String, val importedName: String)

        /** The package of the file — a name it does not import is a name of it. */
        private val packageName = file.packageFqName.asString()

        /** The package every imported name of this file is bound to. */
        private val bindings = mutableMapOf<String, Binding>()

        /** The packages a star import brings in. */
        private val starPackages = mutableSetOf<String>()

        /** The functions this file declares — a helper of the same name is not the seam. */
        private val declaredFunctions =
            PsiTreeUtil
                .collectElementsOfType(file, KtNamedFunction::class.java)
                .mapNotNull { it.name }
                .toSet()

        init {
            file.importDirectives.forEach { directive ->
                val imported = directive.importedFqName?.asString() ?: return@forEach
                if (directive.isAllUnder) {
                    starPackages += imported
                } else {
                    val importedName = imported.substringAfterLast('.')
                    val name = directive.aliasName ?: importedName
                    bindings[name] = Binding(imported.substringBeforeLast('.', ""), importedName)
                }
            }
        }

        /** The opening this call makes, or null when it opens nothing. */
        fun openingIn(call: KtCallExpression): String? {
            val callee = (call.calleeExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return null
            val receiver = receiverNameOf(call)
            return if (receiver == null) {
                unqualifiedOpening(callee)
            } else {
                qualifiedOpening(receiver, callee)
            }
        }

        /** A call of a name on its own: the seam it opens, if it opens one. */
        private fun unqualifiedOpening(name: String): String? {
            if (name in declaredFunctions) return null
            val binding = bindings[name]
            if (binding != null) {
                val seam = functionSeams.firstOrNull { it.name == binding.importedName && it.pkg == binding.pkg }
                return seam?.let { "${it.pkg}.${it.name}" }
            }
            val packages = (listOf(packageName) + starPackages).distinct()
            val seam = functionSeams.firstOrNull { it.name == name && it.pkg in packages } ?: return null
            return "${seam.pkg}.${seam.name}"
        }

        /** A call through a receiver: the seam it opens, if it opens one. */
        private fun qualifiedOpening(
            receiver: String,
            callee: String,
        ): String? {
            if ('.' in receiver) {
                // A fully qualified name: `androidx.room3.Room.databaseBuilder(…)`
                // names the seam in full, and needs no import to be one.
                val full = "$receiver.$callee"
                val seam =
                    functionSeams.firstOrNull { "${it.pkg}.${it.name}" == full }
                        ?: memberSeams.firstOrNull { "${it.pkg}.${it.owner}.${it.member}" == full }
                return seam?.let { full }
            }
            val owner = resolveOwner(receiver) ?: return null
            val seam =
                memberSeams.firstOrNull {
                    it.pkg == owner.first && it.owner == owner.second && it.member == callee
                }
            return seam?.let { "${it.pkg}.${it.owner}.${it.member}" }
        }

        /** The package and the name a receiver stands for, or null when it stands for nothing known. */
        private fun resolveOwner(receiver: String): Pair<String, String>? {
            bindings[receiver]?.let { return it.pkg to receiver }
            memberSeams
                .firstOrNull { it.pkg == packageName && it.owner == receiver }
                ?.let { return packageName to receiver }
            return null
        }

        /** The name of the receiver a call hangs on, or null when it hangs on none. */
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
}
