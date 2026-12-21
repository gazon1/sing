package com.singularity.todo.arch

import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtStringTemplateExpression

/**
 * Finds the calls that read or change the `user.home` system property.
 *
 * The guard reads the SYNTAX TREE, not the text, for the same reason the Koin guard
 * does: a comment that names the property is not a call to it, and a string that
 * contains it is not a call either. What is forbidden is a CALL — `System.getProperty`
 * is a read, `System.setProperty` and `System.clearProperty` are writes, and only a
 * write changes what the rest of the JVM sees.
 *
 * A property read through a constant (`val home = "user.home"`) is not detected: the
 * argument is not a literal then, and a syntax tree cannot see through it. That is a
 * deliberate limit of this scan, not an oversight — the call is still a call to
 * `System.getProperty`, and the guard reports the file.
 */
internal object UserHomeAccessScanner {
    /** The property the guard is about. */
    const val PROPERTY = "user.home"

    /** What a call does to the property. */
    enum class Access {
        /** `System.getProperty("user.home")` — reads the global. */
        READ,

        /** `System.setProperty("user.home", …)` / `System.clearProperty("user.home")` — writes it. */
        WRITE,
    }

    /** The accesses of one source text, in the order they appear. */
    fun accessesIn(
        source: String,
        fileName: String = "Snippet.kt",
    ): List<Access> {
        val file = KotlinPsi.file(fileName, source)
        return PsiTreeUtil
            .collectElementsOfType(file, KtCallExpression::class.java)
            .filter { isOnSystem(it) }
            .mapNotNull { accessOf(it) }
    }

    /** The access a call performs, or null when the call is not about the property. */
    fun accessOf(call: KtCallExpression): Access? {
        val name = call.calleeExpression?.text ?: return null
        val access =
            when (name) {
                "getProperty" -> Access.READ
                "setProperty", "clearProperty" -> Access.WRITE
                else -> return null
            }
        if (!readsTheProperty(call)) return null
        return access
    }

    /** Whether the call's first argument is the literal `"user.home"`. */
    private fun readsTheProperty(call: KtCallExpression): Boolean {
        val argument = call.valueArguments.firstOrNull()?.getArgumentExpression() ?: return false
        val literal = argument as? KtStringTemplateExpression ?: return false
        return literal.entries.size == 1 && literal.entries.first().text == PROPERTY
    }

    /** Whether the call is made on `System` — `System`, `java.lang.System` or an import of it. */
    private fun isOnSystem(call: KtCallExpression): Boolean {
        val qualified = call.parent as? KtDotQualifiedExpression ?: return false
        if (qualified.selectorExpression != call) return false
        return receiverName(qualified.receiverExpression) in SYSTEM_RECEIVERS
    }

    /** The name of a receiver expression — a call contributes its callee. */
    private fun receiverName(expression: KtExpression?): String? =
        when (expression) {
            null -> null
            is KtNameReferenceExpression -> expression.getReferencedName()
            is KtDotQualifiedExpression -> expression.selectorExpression?.text
            is KtCallExpression -> expression.calleeExpression?.text
            else -> null
        }

    /** The receivers that name the JVM's system class. */
    private val SYSTEM_RECEIVERS = setOf("System", "java.lang.System")
}
