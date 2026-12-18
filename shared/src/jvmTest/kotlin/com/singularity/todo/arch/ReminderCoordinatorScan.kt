package com.singularity.todo.arch

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

/**
 * The reading of the Kotlin sources behind the reminder-coordinator gate.
 *
 * ## What the rule is
 *
 * A `ReminderMutationCoordinator.mutate { ... }` block may not contain another one.
 * The coordinator holds a non-reentrant `Mutex` and, on the Desktop, a cross-process
 * lock file; a nested `mutate` waits for a lock the enclosing block is holding, and the
 * enclosing block waits for the nested one to finish. That is a deadlock, not a slow
 * path - and both locks are held by the same process, so nothing else can break it.
 *
 * ## Why the syntax tree, and not the text
 *
 * The rule has to tell three things apart, and a regular expression gets all three
 * wrong in the same way:
 *
 * - a *call* from a *mention* - the word `mutate` in a KDoc is not a call, and a
 *   comment that quotes a nested block is not a nested block;
 * - a *coordinator* call from any other `mutate` - `MviViewModel.mutate { ... }` is a
 *   different method with a different contract, and flagging it would be noise;
 * - a *nested* call from a *sibling* one - two blocks in two functions do not nest,
 *   and the difference is the whole point of the rule.
 *
 * The compiler's own parser is already on the test classpath (see [KotlinPsi]), so the
 * reading costs a parse and no new dependency.
 *
 * ## Why the reading is a thing of its own
 *
 * The gate that uses this reads the production tree and reports the defects it finds
 * there. A rule that is only ever pointed at the tree cannot show that it finds anything
 * at all: a reading that matches nothing reports green.
 *
 * So the reading takes the sources it is given. The gate hands it the production
 * sources; the fixtures hand it sources with a defect written into them, and say that
 * the defect is found.
 */
internal object ReminderCoordinatorScan {
    /** One source the scan reads: the name it reports against, and its text. */
    data class Source(val file: String, val text: String)

    /** The type the coordinator is known by. */
    const val COORDINATOR_TYPE = "ReminderMutationCoordinator"

    /** The method the coordinator exposes. */
    const val MUTATE = "mutate"

    /**
     * The names the sources bind to a coordinator.
     *
     * Read out of the declarations rather than assumed: a property or a parameter whose
     * type is the coordinator is a coordinator, whatever the author called it. A file
     * that renames its dependency is still checked.
     */
    fun coordinatorNames(sources: List<Source>): Set<String> {
        val names = mutableSetOf<String>()
        sources.forEach { source ->
            val file = KotlinPsi.file(source.file, source.text)
            file.collectDescendantsOfType<KtProperty>().forEach { property ->
                if (property.typeReference?.typeName() == COORDINATOR_TYPE) {
                    property.name?.let { names += it }
                }
            }
            file.collectDescendantsOfType<KtParameter>().forEach { parameter ->
                if (parameter.typeReference?.typeName() == COORDINATOR_TYPE) {
                    parameter.name?.let { names += it }
                }
            }
        }
        return names
    }

    /**
     * The coordinator `mutate` calls that are nested inside another one.
     *
     * Each finding names the file, the inner call and the outer one, so a report is
     * actionable without re-reading the file.
     */
    fun nestedMutateCalls(sources: List<Source>): List<String> {
        val names = coordinatorNames(sources)
        val findings = mutableListOf<String>()
        sources.forEach { source ->
            val file = KotlinPsi.file(source.file, source.text)
            coordinatorMutateCalls(file, names).forEach { call ->
                val outer = enclosingCoordinatorMutate(call, names) ?: return@forEach
                findings +=
                    "${source.file}: '${call.text.abbreviate()}' is nested inside " +
                    "'${outer.text.abbreviate()}'"
            }
        }
        return findings
    }

    /** The coordinator `mutate` calls of one file. */
    private fun coordinatorMutateCalls(
        file: KtFile,
        names: Set<String>,
    ): List<KtCallExpression> =
        file
            .collectDescendantsOfType<KtCallExpression>()
            .filter { call ->
                call.calleeExpression?.text == MUTATE && receiverName(call)?.isCoordinator(names) == true
            }

    /**
     * The coordinator `mutate` call that encloses [call], if there is one.
     *
     * Every lambda between the call and the root is asked who owns it; a lambda owned by
     * a coordinator `mutate` means the call is inside one. Asking only the *nearest*
     * lambda would miss a call that sits inside a lambda of another function which is
     * itself inside the coordinator block.
     */
    private fun enclosingCoordinatorMutate(
        call: KtCallExpression,
        names: Set<String>,
    ): KtCallExpression? {
        var element: PsiElement? = call.parent
        while (element != null) {
            if (element is KtLambdaExpression) {
                val owner = ownerCall(element)
                if (owner != null && owner !== call && isCoordinatorMutate(owner, names)) return owner
            }
            element = element.parent
        }
        return null
    }

    /** The call whose argument the lambda is. */
    private fun ownerCall(lambda: KtLambdaExpression): KtCallExpression? {
        var element: PsiElement? = lambda.parent
        while (element != null) {
            if (element is KtCallExpression) return element
            if (element is KtLambdaExpression) return null
            element = element.parent
        }
        return null
    }

    /** Whether the call is a `mutate` on a coordinator. */
    private fun isCoordinatorMutate(
        call: KtCallExpression,
        names: Set<String>,
    ): Boolean = call.calleeExpression?.text == MUTATE && receiverName(call)?.isCoordinator(names) == true

    /**
     * The name the call is made on.
     *
     * `coordinator.mutate { }` is a qualified expression whose selector is the call, so
     * the receiver is the qualified expression's own receiver. An unqualified `mutate { }`
     * - the MVI one - has no receiver at all and is not a coordinator call.
     */
    private fun receiverName(call: KtCallExpression): String? {
        val qualified =
            when (val parent = call.parent) {
                is KtDotQualifiedExpression -> parent
                is KtSafeQualifiedExpression -> parent
                else -> null
            } ?: return null
        if (qualified.selectorExpression != call) return null
        return qualified.receiverExpression.text
            .trim()
            .substringAfterLast('.')
            .trim()
    }

    /**
     * Whether the name is the coordinator's.
     *
     * Two ways, and the second is a safety net rather than a rule: the name is declared
     * with the coordinator's type somewhere in the sources, or it says what it is. The
     * second catches a collaborator that is declared in another file - the dependency
     * graph of this project spans files - and errs towards reporting rather than towards
     * silence, because a missed nesting is a deadlock at run time.
     */
    private fun String.isCoordinator(names: Set<String>): Boolean =
        this in names || contains("coordinator", ignoreCase = true)

    /** The type a reference names, without its package, nullability or arguments. */
    private fun KtTypeReference.typeName(): String? =
        typeElement
            ?.text
            ?.substringBefore('<')
            ?.substringAfterLast('.')
            ?.removeSuffix("?")

    /** A call, short enough to be read in a report. */
    private fun String.abbreviate(): String = replace(Regex("\\s+"), " ").take(60)
}
