package com.singularity.todo.arch

import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtUserType
import java.util.concurrent.ConcurrentHashMap

/**
 * The reading of the Kotlin sources behind the overlay codec gates.
 *
 * ## What the rules are
 *
 * - a payload-bearing overlay hierarchy with no codec — the variant comes back
 *   by the name of its class, and comes back as no sheet;
 * - a production holder of such a hierarchy that does not pass its codec —
 *   the same outcome, one step further out;
 * - a payload-bearing hierarchy nobody holds — a hierarchy nothing restores;
 * - a holder call that names no hierarchy — the gate cannot check what codec
 *   such a call passes, so it refuses the call rather than skipping it.
 *
 * ## Why the syntax tree, and not the text
 *
 * The reading used to be a regular expression over the sources, and a regular
 * expression cannot tell a call from a mention. Two questions the rules ask
 * are exactly the ones a text scan answers wrongly:
 *
 * - *which codec does this holder really pass?* The text of the arguments
 *   names a codec; the argument that is really there may be a different one —
 *   a choice between two, a variable, a value from a function. The syntax tree
 *   holds the expression, so the gate reads the argument and finds out that it
 *   is not a reference it can check — and refuses the call rather than passing
 *   it.
 * - *which variants does this hierarchy have, and do they carry a payload?*
 *   The text of a class body is not a list of its fields; the syntax tree is.
 *
 * The compiler's own parser is already on the test classpath (see [KotlinPsi]),
 * so the reading costs a parse and no new dependency.
 *
 * ## Why the reading is a thing of its own
 *
 * The gate that uses this reads the production tree and reports the defects it
 * finds there. A rule that is only ever pointed at the tree cannot show that
 * it finds anything at all: a reading that matches nothing reports green,
 * and the tree is the one corpus the rule is allowed to see.
 *
 * So the reading takes the sources it is given. The gate hands it the
 * production sources; the fixtures hand it sources with a defect written into
 * them, and say that the defect is found.
 */
internal object OverlayCodecScan {
    /** One source the scan reads: the name it reports against, and its text. */
    data class Source(val file: String, val text: String)

    /** The production sources, read once. */
    val productionSources: List<Source> by lazy {
        SourceScan.productionFiles().map { Source(it.name, it.readText()) }
    }

    /**
     * The codec each hierarchy is served by, by the name of the codec.
     *
     * The declaration says both: the object that implements the codec, and the
     * hierarchy it serves. The name matters too — it is what the holder's call
     * has to name for the codec to be in use.
     */
    fun codecsByHierarchy(sources: List<Source>): Map<String, String> =
        registrations(sources).associate { it.hierarchy to it.codec }

    /**
     * The hierarchies served by more than one codec.
     *
     * A map of codecs keeps one codec per hierarchy and drops the rest, so the
     * duplication has to be reported on its own: two codecs for one hierarchy
     * means one of them is never used, and the holder that passes it is the
     * one that decides which.
     */
    fun duplicatedCodecs(sources: List<Source>): Map<String, List<String>> =
        registrations(sources)
            .groupBy({ it.hierarchy }, { it.codec })
            .filterValues { it.size > 1 }

    /**
     * The hierarchies the tree treats as overlays.
     *
     * A hierarchy is held when it is the type argument of the holder, and it is
     * a hierarchy when the sources declare it sealed. The holder's own type
     * parameter is not sealed, so it does not pass.
     *
     * A hierarchy with a codec is an overlay hierarchy even when nobody holds
     * it: the codec says the tree saved that hierarchy as an overlay, so a
     * hierarchy the codec serves but no holder holds is a defect the gate has
     * to be able to report. The candidates are therefore not taken from the
     * holder calls — a rule whose candidates are the things it is looking
     * for can never find one of them.
     */
    fun overlayHierarchies(sources: List<Source>): Set<String> = overlayHierarchies(tree(sources))

    /**
     * The overlay hierarchies whose variants carry a payload.
     *
     * A variant carries a payload when it is a class with fields. The fields are
     * the parameters of the primary constructor and the properties of the class
     * body — both are fields of the variant. A `data object` has no fields,
     * so the variant that comes back by the name of its class is the whole of
     * it — and needs no codec.
     */
    fun payloadCarryingHierarchies(sources: List<Source>): Set<String> = payloadCarryingHierarchies(tree(sources))

    /** The payload-bearing hierarchies that have no codec. */
    fun hierarchiesWithoutCodec(sources: List<Source>): Set<String> {
        val tree = tree(sources)
        val registered = tree.declarations.mapNotNull { it.codecFor }.toSet()
        return payloadCarryingHierarchies(tree).filterNot { it in registered }.toSet()
    }

    /** The payload-bearing hierarchies nobody holds. */
    fun hierarchiesWithoutHolder(sources: List<Source>): Set<String> {
        val tree = tree(sources)
        return payloadCarryingHierarchies(tree)
            .filter { hierarchy -> tree.holders.none { it.hierarchy == hierarchy } }
            .toSet()
    }

    /** The holders of a payload-bearing hierarchy that do not pass its codec. */
    fun holdersWithoutTheirCodec(sources: List<Source>): List<String> {
        val tree = tree(sources)
        val codecs =
            tree.declarations
                .mapNotNull { declaration ->
                    declaration.codecFor?.let { it to declaration.name }
                }.toMap()
        return payloadCarryingHierarchies(tree).flatMap { hierarchy ->
            val codec = codecs[hierarchy] ?: return@flatMap emptyList()
            tree.holders
                .filter { it.hierarchy == hierarchy && it.codec != codec }
                .map { hierarchy + " in " + it.file }
        }
    }

    /**
     * The holder calls that name no hierarchy.
     *
     * The declaration of the factory is not a call: it is a function, and the
     * syntax tree tells the two apart.
     */
    fun unnamedHolderCalls(sources: List<Source>): List<String> =
        tree(sources).holders.filter { it.hierarchy == null }.map { it.file }

    // ── the model ────────────────────────────────────────────────────────────────

    /** A codec declaration: the codec, and the hierarchy it serves. */
    private data class Registration(val codec: String, val hierarchy: String)

    /** A class or object the tree declares. */
    private data class Declaration(
        val name: String,
        val sealed: Boolean,
        val supertypes: Set<String>,
        val carriesPayload: Boolean,
        val codecFor: String?,
    )

    /** A call that creates a holder. */
    private data class HolderCall(val file: String, val hierarchy: String?, val codec: String?)

    /** What the sources say. */
    private class Tree(val declarations: List<Declaration>, val holders: List<HolderCall>, val heldTypes: Set<String>)

    /**
     * The reading of one set of sources, kept for the callers that ask again.
     *
     * The production tree is read once per test class, and the rules ask for
     * it one after another.
     */
    private val trees = ConcurrentHashMap<List<Source>, Tree>()

    private fun tree(sources: List<Source>): Tree = trees.computeIfAbsent(sources) { read(it) }

    /** The reading of the sources: what they declare, and what they call. */
    private fun read(sources: List<Source>): Tree {
        val declarations = mutableListOf<Declaration>()
        val holders = mutableListOf<HolderCall>()
        val heldTypes = mutableSetOf<String>()

        sources.forEach { source ->
            val file = KotlinPsi.file(source.file, source.text)
            declarations += declarationsIn(file)
            holders += holdersIn(file)
            heldTypes += holderTypesIn(file)
        }

        return Tree(declarations, holders, heldTypes)
    }

    /** Every class and object the file declares, nested ones included. */
    private fun declarationsIn(file: KtFile): List<Declaration> =
        PsiTreeUtil
            .collectElementsOfType(file, KtClassOrObject::class.java)
            .filter { it.name != null }
            .map { declaration ->
                Declaration(
                    name = declaration.name.orEmpty(),
                    sealed = declaration.hasModifier(KtTokens.SEALED_KEYWORD),
                    supertypes =
                        declaration.superTypeListEntries
                            .mapNotNull { it.typeReference?.text }
                            .map(
                                ::bareName,
                            ).toSet(),
                    carriesPayload = declaration.carriesPayload(),
                    codecFor = declaration.codecFor(),
                )
            }

    /** The hierarchy a codec serves, when the declaration is a codec at all. */
    private fun KtClassOrObject.codecFor(): String? {
        superTypeListEntries.forEach { entry ->
            val type = entry.typeReference?.typeElement as? KtUserType ?: return@forEach
            if (type.referencedName != CODEC_INTERFACE) return@forEach
            val argument =
                type.typeArgumentList
                    ?.arguments
                    ?.firstOrNull()
                    ?.typeReference ?: return null
            return bareName(argument.text)
        }
        return null
    }

    /**
     * Whether the class holds fields of its own.
     *
     * A parameter of the primary constructor is a field, and so is a property
     * of the class body: the variant that comes back by the name of its class
     * would come back without it. A property that is computed rather than
     * stored does not count — there is no field behind it — and a property of
     * a nested class is not a field of this one.
     */
    private fun KtClassOrObject.carriesPayload(): Boolean {
        if (primaryConstructorParameters.isNotEmpty()) return true
        return body
            ?.declarations
            .orEmpty()
            .filterIsInstance<KtProperty>()
            .any { it.isStored() }
    }

    /** Whether a property holds a value of its own. */
    private fun KtProperty.isStored(): Boolean =
        hasInitializer() || hasDelegate() || hasModifier(KtTokens.LATEINIT_KEYWORD)

    /** Every call that creates a holder. */
    private fun holdersIn(file: KtFile): List<HolderCall> =
        PsiTreeUtil
            .collectElementsOfType(file, KtCallExpression::class.java)
            .filter { it.calleeName() == HOLDER_FUNCTION }
            .map { call ->
                HolderCall(
                    file = file.name,
                    hierarchy =
                        call.typeArguments
                            ?.firstOrNull()
                            ?.typeReference
                            ?.text
                            ?.let(::bareName),
                    codec = call.codecArgument(),
                )
            }

    /**
     * The codec a holder call passes.
     *
     * The argument is named `codec`, or it is the first positional argument.
     * What it names is read from the expression: a reference names a codec, and
     * anything else — a choice between two codecs, a variable, a value from a
     * function — is not a reference the gate can check, and is reported as
     * none. The gate fails closed on a reading it cannot make.
     */
    private fun KtCallExpression.codecArgument(): String? {
        val argument =
            valueArguments.firstOrNull { it.getArgumentName()?.asName?.asString() == CODEC_ARGUMENT }
                ?: valueArguments.firstOrNull { it.getArgumentName() == null }
                ?: return null
        return referenceName(argument.getArgumentExpression())
    }

    /** The name an expression names, when it names one. */
    private fun referenceName(expression: KtExpression?): String? =
        when (expression) {
            null -> {
                null
            }

            is KtNameReferenceExpression -> {
                expression.getReferencedName()
            }

            is KtDotQualifiedExpression -> {
                (expression.selectorExpression as? KtNameReferenceExpression)
                    ?.getReferencedName()
            }

            else -> {
                null
            }
        }

    /** The name a call is made under. */
    private fun KtCallExpression.calleeName(): String? = referenceName(calleeExpression)

    /**
     * The hierarchies the file holds through the holder's own type.
     *
     * A holder is often passed around as an `OverlayState<X>`, and that type
     * says what it holds even when the call that made it is in another file.
     */
    private fun holderTypesIn(file: KtFile): Set<String> =
        PsiTreeUtil
            .collectElementsOfType(file, KtUserType::class.java)
            .filter { it.referencedName == HOLDER_TYPE }
            .mapNotNull {
                it.typeArgumentList
                    ?.arguments
                    ?.firstOrNull()
                    ?.typeReference
                    ?.text
            }.map(::bareName)
            .toSet()

    /** The codec declarations of the sources. */
    private fun registrations(sources: List<Source>): List<Registration> =
        tree(sources).declarations.mapNotNull { declaration ->
            declaration.codecFor?.let { Registration(codec = declaration.name, hierarchy = it) }
        }

    /** The overlay hierarchies of a reading. */
    private fun overlayHierarchies(tree: Tree): Set<String> {
        val sealed =
            tree.declarations
                .filter { it.sealed }
                .map { it.name }
                .toSet()
        val held = tree.holders.mapNotNull { it.hierarchy }.toSet() + tree.heldTypes
        val served = tree.declarations.mapNotNull { it.codecFor }.toSet()
        return (held + served).intersect(sealed)
    }

    /** The overlay hierarchies of a reading that carry a payload. */
    private fun payloadCarryingHierarchies(tree: Tree): Set<String> =
        overlayHierarchies(tree).filterTo(mutableSetOf()) { hierarchy ->
            tree.declarations.any { declaration ->
                hierarchy in declaration.supertypes && declaration.carriesPayload
            }
        }

    /** The name a type is written under, without its package or its arguments. */
    private fun bareName(text: String): String = text.substringBefore('<').substringAfterLast('.').trim()

    /** The interface a codec implements. */
    private const val CODEC_INTERFACE = "OverlayCodec"

    /** The factory that creates the holder. */
    private const val HOLDER_FUNCTION = "rememberOverlayState"

    /** The type of the holder. */
    private const val HOLDER_TYPE = "OverlayState"

    /** The name of the argument the codec is passed as. */
    private const val CODEC_ARGUMENT = "codec"
}
