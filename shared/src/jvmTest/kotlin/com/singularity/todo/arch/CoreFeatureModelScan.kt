package com.singularity.todo.arch

import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtFunctionType
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtNullableType
import org.jetbrains.kotlin.psi.KtPrimaryConstructor
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtSecondaryConstructor
import org.jetbrains.kotlin.psi.KtTypeAlias
import org.jetbrains.kotlin.psi.KtTypeParameterListOwner
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtUserType

/*
 * The scan that finds the published declarations of a core package naming a feature
 * model — the machinery behind [CoreDeclaresNoFeatureModelsTest].
 *
 * ## Why the syntax tree and not the text
 *
 * The question the rule answers is "which *type* does this declaration publish", and
 * the answer is not in the text of the file: `Task` in a comment is not a type, `Task`
 * behind an import alias is a type under another name, and `Task` in a function body is
 * nobody's business. The Kotlin PSI already knows the difference between a name in a
 * signature and a name in a body, and it knows the difference between an import, an
 * aliased import and a star import — so the types are *resolved* rather than matched.
 *
 * ## What is published
 *
 * Everything the outside world can see: a function's receiver, parameters, return type
 * and type-parameter bounds, a property's type, a class's supertypes and constructor
 * parameters, and a typealias's target and the bounds of its own type parameters. A
 * `private` declaration is nobody's business;
 * `internal` is — a core package that hands a `Task` to the rest of the module is
 * already speaking the feature's vocabulary. A mention in a body is not an API. A
 * private *constructor* is a private declaration too: nobody outside the class can
 * call it, so its parameters publish nothing — except the properties it declares,
 * which the outside world reads all the same.
 * The constructor of an enum class is private the same way, whether or not the source
 * writes the word.
 *
 * ## What the scan keeps, and what it lets go
 *
 * The scan reads the whole core tree, so it must not *keep* it: the syntax trees of
 * hundreds of files are what a memory-limited test worker dies on. Every tree is read,
 * answered and dropped inside an environment of its own — what stays is the answer: the
 * names a file imports, the packages it stars, the aliases of the tree, and the
 * published types of each file, all of them plain text.
 */

/** A model whose vocabulary belongs to a feature. */
internal data class FeatureModel(val fqn: String, val simpleName: String) {
    /** The package the model lives in — what a star import brings in. */
    val packageName: String = fqn.substringBeforeLast('.')
}

/** The models the rule knows about. */
internal object FeatureModels {
    val ALL: List<FeatureModel> =
        listOf(
            FeatureModel("com.singularity.todo.feature.tasks.domain.model.Task", "Task"),
            FeatureModel("com.singularity.todo.feature.notes.Note", "Note"),
            FeatureModel("com.singularity.todo.feature.projects.domain.model.Project", "Project"),
            FeatureModel("com.singularity.todo.feature.tags.Tag", "Tag"),
        )
}

/** A source file: the path it is known by, and the text of the file. */
internal data class CoreSource(val path: String, val text: String)

/** A declaration that publishes a feature model. */
internal data class CoreFeatureModelOffender(
    val path: String,
    val signature: String,
    val model: String,
    val type: String,
) {
    /** The line the failure message shows. */
    fun report(): String = "$path: $signature: $type [$model]"
}

/** A name a type reference holds: the qualifier before it, and the name itself. */
internal data class TypeName(val qualifier: String?, val reference: String)

/**
 * What one file brings into scope: the names it imports, the packages it stars, and the
 * typealiases it declares beside itself.
 *
 * An aliased import binds a *different* name to the model's name —
 * `import ...model.Task as WorkItem` — and a star import binds a whole package. Both
 * put the model in scope, and a scope that read only the plain imports would miss
 * both.
 */
internal class CoreScope(
    val packageName: String,
    /** The names this file imports, and what each of them stands for. */
    val exact: Map<String, String>,
    /** The packages this file stars. */
    val wildcards: Set<String>,
) {
    /** The typealiases declared in this file's own package. */
    val packageAliases: MutableMap<String, CoreAlias> = mutableMapOf()

    companion object {
        /** The scope of a file: its package, its imports and its star imports. */
        fun of(file: KtFile): CoreScope {
            val exact =
                buildMap {
                    file.importDirectives.forEach { directive ->
                        if (directive.isAllUnder) return@forEach
                        val fqn = directive.importedFqName?.asString() ?: return@forEach
                        val alias = directive.aliasName
                        if (alias != null) {
                            put(alias, fqn)
                        } else {
                            put(fqn.substringAfterLast('.'), fqn)
                        }
                    }
                }
            val wildcards =
                file.importDirectives
                    .filter { it.isAllUnder }
                    .mapNotNull { it.importedFqName?.asString() }
                    .toSet()
            return CoreScope(file.packageFqName.asString(), exact, wildcards)
        }
    }
}

/** A typealias, and the scope its own target is read in. */
internal class CoreAlias(val name: String, val packageName: String, val scope: CoreScope, val target: List<TypeName>)

/** A published type, the declaration that publishes it, and the names it holds. */
internal class PublishedSlot(
    val signature: String,
    /** The type as it was written, for the failure message. */
    val text: String,
    /** The names the type holds — the outer one and every one nested in it. */
    val types: List<TypeName>,
)

/**
 * The scan itself: given the sources of a core package, which declarations publish a
 * feature model?
 *
 * The typealiases of the whole tree are indexed alongside the sources, because a core
 * package can publish a feature model *through* an alias — `typealias CoreTask = Task`
 * in core, and `fun find(): CoreTask` in another core file — and an alias resolves in
 * the scope of the file that declares it, not in the scope of the file that uses it.
 */
internal class CoreFeatureModelScan(private val offendersByPath: Map<String, List<CoreFeatureModelOffender>>) {
    /** The declarations of [source] that publish a feature model. */
    fun offendersIn(source: CoreSource): List<CoreFeatureModelOffender> = offendersByPath[source.path].orEmpty()

    /** Every declaration of the tree that publishes a feature model. */
    fun offenders(): List<CoreFeatureModelOffender> = offendersByPath.values.flatten()
}

/** The model a name stands for in [scope], or null when it stands for none. */
private fun modelOf(
    scope: CoreScope,
    type: TypeName,
    depth: Int,
    aliasesByFqn: Map<String, CoreAlias>,
): FeatureModel? =
    when {
        type.qualifier != null -> qualifiedModel(scope, type, aliasesByFqn)
        scope.exact.containsKey(type.reference) -> importedModel(scope, type, depth, aliasesByFqn)
        else -> starredModel(scope, type, depth, aliasesByFqn)
    }

/**
 * A name written out in full: `com.singularity.todo.feature.tasks.domain.model.Task`.
 *
 * The qualifier may also be a name the file gave to a package
 * (`import com.singularity.todo.feature.tasks.domain.model as m`, and then
 * `m.Task`) — the name in the scope says what the qualifier stands for.
 */
private fun qualifiedModel(
    scope: CoreScope,
    type: TypeName,
    aliasesByFqn: Map<String, CoreAlias>,
): FeatureModel? {
    val qualifier = type.qualifier ?: return null
    val written = "$qualifier.${type.reference}"
    val direct = FeatureModels.ALL.firstOrNull { it.fqn == written || it.fqn.endsWith(".$written") }
    if (direct != null) return direct
    val imported = scope.exact[qualifier] ?: return null
    val full = "$imported.${type.reference}"
    return FeatureModels.ALL.firstOrNull { it.fqn == full }
        ?: aliasesByFqn[full]?.let { modelOfAlias(it, 0, aliasesByFqn) }
}

/** A name the file imports by name — possibly under an alias. */
private fun importedModel(
    scope: CoreScope,
    type: TypeName,
    depth: Int,
    aliasesByFqn: Map<String, CoreAlias>,
): FeatureModel? {
    val fqn = scope.exact.getValue(type.reference)
    val direct = FeatureModels.ALL.firstOrNull { it.fqn == fqn }
    return direct ?: aliasesByFqn[fqn]?.let { modelOfAlias(it, depth, aliasesByFqn) }
}

/** A name the file reaches through a star import, or through an alias beside it. */
private fun starredModel(
    scope: CoreScope,
    type: TypeName,
    depth: Int,
    aliasesByFqn: Map<String, CoreAlias>,
): FeatureModel? {
    val direct =
        FeatureModels.ALL.firstOrNull {
            it.simpleName == type.reference && it.packageName in scope.wildcards
        }
    if (direct != null) return direct
    val alias =
        scope.wildcards.mapNotNull { aliasesByFqn["$it.${type.reference}"] }.firstOrNull()
            ?: scope.packageAliases[type.reference]
    return alias?.let { modelOfAlias(it, depth, aliasesByFqn) }
}

/** The model a typealias stands for, read in the scope of the file declaring it. */
private fun modelOfAlias(
    alias: CoreAlias,
    depth: Int,
    aliasesByFqn: Map<String, CoreAlias>,
): FeatureModel? {
    if (depth >= MAX_ALIAS_DEPTH) return null
    return alias.target.firstNotNullOfOrNull { modelOf(alias.scope, it, depth + 1, aliasesByFqn) }
}

/** How deep an alias may point at another alias before the scan gives up. */
private const val MAX_ALIAS_DEPTH = 4

/**
 * The scan over [sources], with the typealiases of [aliasSources] indexed beside them.
 *
 * The aliases are indexed across the whole tree rather than per file: a typealias is
 * visible to another file through an import, and a core file that publishes such an
 * alias publishes the model behind it.
 *
 * Every file is read once, inside an environment of its own, and only its *answer* —
 * the names it brings into scope, the aliases it declares and the types it publishes —
 * is kept. The syntax trees are let go as the scan goes on.
 */
internal fun coreFeatureModelScan(
    sources: List<CoreSource>,
    aliasSources: List<CoreSource>,
): CoreFeatureModelScan {
    val sourcePaths = sources.map { it.path }.toSet()
    val scopeByPath = mutableMapOf<String, CoreScope>()
    val slotsByPath = mutableMapOf<String, List<PublishedSlot>>()
    val aliases = mutableListOf<CoreAlias>()

    KotlinPsi.inOwnEnvironment { factory ->
        (sources + aliasSources)
            .distinctBy { it.path }
            .forEach { source ->
                val file = factory.createFile(fileNameOf(source.path), source.text)
                val scope = CoreScope.of(file)
                scopeByPath[source.path] = scope
                if (source.path in sourcePaths) {
                    slotsByPath[source.path] = publishedSlots(file)
                }
                aliases += typeAliasesOf(file, scope)
            }
    }

    val aliasesByFqn = aliases.associate { alias -> alias.packageName + "." + alias.name to alias }
    aliases.forEach { alias ->
        scopeByPath.values
            .filter { it.packageName == alias.packageName }
            .forEach { it.packageAliases[alias.name] = alias }
    }

    val offendersByPath =
        slotsByPath.mapValues { (path, slots) ->
            val scope = scopeByPath.getValue(path)
            slots
                .flatMap { slot ->
                    slot.types.mapNotNull { type ->
                        modelOf(scope, type, 0, aliasesByFqn)?.let { model ->
                            CoreFeatureModelOffender(
                                path = path,
                                signature = slot.signature,
                                model = model.simpleName,
                                type = slot.text,
                            )
                        }
                    }
                }.distinct()
        }
    return CoreFeatureModelScan(offendersByPath)
}

/** The name a file is parsed under: the last part of its path. */
private fun fileNameOf(path: String): String = path.substringAfterLast('/')

/** The typealiases of a file, nested ones included. */
private fun typeAliasesOf(
    file: KtFile,
    scope: CoreScope,
): List<CoreAlias> {
    val found = mutableListOf<KtTypeAlias>()

    fun visit(declaration: KtDeclaration) {
        if (declaration is KtTypeAlias) found += declaration
        if (declaration is KtClassOrObject) declaration.declarations.forEach { visit(it) }
    }

    file.declarations.forEach { visit(it) }
    return found.mapNotNull { declaration ->
        // A typealias without a name is not a name anything can refer to.
        val name = declaration.name ?: return@mapNotNull null
        val target = declaration.getTypeReference() ?: return@mapNotNull null
        CoreAlias(name, scope.packageName, scope, typeNames(target))
    }
}

/** The published types of a file, each with the signature of the declaration it is in. */
private fun publishedSlots(file: KtFile): List<PublishedSlot> {
    val slots = mutableListOf<PublishedSlot>()
    file.declarations.forEach { collect(it, null, false, slots) }
    return slots
}

/**
 * The published types of one declaration, and the declarations nested in it.
 *
 * The body of a function is *not* walked: a local `val tasks: List<Task>` is the
 * implementation's own business, and the rule says so.
 */
private fun collect(
    declaration: KtDeclaration,
    owner: String?,
    hidden: Boolean,
    slots: MutableList<PublishedSlot>,
) {
    val isHidden = hidden || declaration.hasModifier(KtTokens.PRIVATE_KEYWORD)
    when (declaration) {
        is KtClassOrObject -> collectClass(declaration, owner, isHidden, slots)
        is KtSecondaryConstructor -> collectSecondaryConstructor(declaration, owner, isHidden, slots)
        is KtNamedFunction -> collectFunction(declaration, owner, isHidden, slots)
        is KtProperty -> collectProperty(declaration, owner, isHidden, slots)
        is KtTypeAlias -> collectTypeAlias(declaration, owner, isHidden, slots)
        else -> Unit
    }
}

/** A class publishes its supertypes, its constructor parameters and its type bounds. */
private fun collectClass(
    declaration: KtClassOrObject,
    owner: String?,
    hidden: Boolean,
    slots: MutableList<PublishedSlot>,
) {
    val name = declaration.name ?: "<anonymous>"
    val signature = qualified(owner, name)
    val primary = declaration.primaryConstructor
    val constructorTypes =
        primary
            ?.valueParameters
            ?.mapNotNull { it.typeReference }
            .orEmpty()
    if (!hidden) {
        declaration.getSuperTypeList()?.entries?.forEach { entry ->
            entry.typeReference?.let { slots += slot(signature, it) }
        }
        val constructorSignature = "$signature(" + constructorTypes.joinToString(", ") { it.text } + ")"
        if (primary != null && isPrivateConstructor(declaration, primary)) {
            // A private constructor is nobody's business: nobody outside the class can
            // call it, so its parameters publish nothing. The *properties* it declares
            // are a different matter — a 'val' parameter of a private constructor is a
            // member of the class, and the outside world reads it.
            primary.valueParameters
                .filter { it.hasValOrVar() && !it.hasModifier(KtTokens.PRIVATE_KEYWORD) }
                .forEach { parameter ->
                    parameter.typeReference?.let { slots += slot("$signature.${parameter.name}", it) }
                }
        } else {
            constructorTypes.forEach { slots += slot(constructorSignature, it) }
        }
        boundsOf(declaration).forEach { bound -> slots += slot(signature, bound) }
    }
    declaration.declarations.forEach { member -> collect(member, name, hidden, slots) }
}

/**
 * A constructor nobody outside the class can call.
 *
 * Two of them are private, and one of them says so. The constructor that writes the
 * word ('private constructor') says it in the source. The constructor of an enum class
 * says it in the language: an enum is built by its entries, so nobody outside can
 * call the constructor — whether or not the source writes the word. A constructor that
 * writes a modifier of its own ('internal constructor') is published.
 */
private fun isPrivateConstructor(
    declaration: KtClassOrObject,
    constructor: KtPrimaryConstructor,
): Boolean =
    constructor.hasModifier(KtTokens.PRIVATE_KEYWORD) ||
        (constructor.modifierList == null && declaration is KtClass && declaration.isEnum())

/** A secondary constructor publishes the types it takes. */
private fun collectSecondaryConstructor(
    declaration: KtSecondaryConstructor,
    owner: String?,
    hidden: Boolean,
    slots: MutableList<PublishedSlot>,
) {
    // A private secondary constructor is nobody's business, just as a private primary
    // one is — and a secondary constructor declares no properties, so there is
    // nothing left to publish when it is private.
    if (hidden || declaration.hasModifier(KtTokens.PRIVATE_KEYWORD)) return
    val types = declaration.valueParameters.mapNotNull { it.typeReference }
    val signature = (owner ?: "<anonymous>") + ".secondary(" + types.joinToString(", ") { it.text } + ")"
    types.forEach { slots += slot(signature, it) }
}

/** A function publishes its receiver, its parameters, its result and its type bounds. */
private fun collectFunction(
    declaration: KtNamedFunction,
    owner: String?,
    hidden: Boolean,
    slots: MutableList<PublishedSlot>,
) {
    if (hidden) return
    val types = declaration.valueParameters.mapNotNull { it.typeReference }
    val prefix = listOfNotNull(owner, declaration.receiverTypeReference?.text).joinToString(".")
    val name = declaration.name ?: "<anonymous>"
    val signature =
        prefix + (if (prefix.isEmpty()) "" else ".") + name + "(" + types.joinToString(", ") { it.text } + ")"
    declaration.receiverTypeReference?.let { slots += slot(signature, it) }
    types.forEach { slots += slot(signature, it) }
    declaration.typeReference?.let { slots += slot(signature, it) }
    boundsOf(declaration).forEach { bound -> slots += slot(signature, bound) }
}

/**
 * The bounds a declaration publishes: the inline ones (`fun <T : Task>`) and the ones
 * a `where` clause states (`fun <T> use(value: T) where T : Task`).
 *
 * The two say the same thing in two spellings, and a rule that read only the first
 * would leave the second as a door.
 */
private fun boundsOf(declaration: KtTypeParameterListOwner): List<KtTypeReference> =
    declaration.typeParameters.mapNotNull { it.extendsBound } +
        declaration.typeConstraints.mapNotNull { it.boundTypeReference }

/** A property publishes its type, and — when it extends one — the type it extends. */
private fun collectProperty(
    declaration: KtProperty,
    owner: String?,
    hidden: Boolean,
    slots: MutableList<PublishedSlot>,
) {
    if (hidden) return
    val prefix = listOfNotNull(owner, declaration.receiverTypeReference?.text).joinToString(".")
    val name = declaration.name ?: "<anonymous>"
    val signature = prefix + (if (prefix.isEmpty()) "" else ".") + name
    declaration.receiverTypeReference?.let { slots += slot(signature, it) }
    declaration.typeReference?.let { slots += slot(signature, it) }
    boundsOf(declaration).forEach { bound -> slots += slot(signature, bound) }
}

/**
 * A typealias publishes the type it stands for — and the bounds of its own type
 * parameters.
 *
 * 'typealias Bounded<T : Task> = T' names the model only in the bound: the target
 * is a type parameter, and the bound is where the model sits.
 */
private fun collectTypeAlias(
    declaration: KtTypeAlias,
    owner: String?,
    hidden: Boolean,
    slots: MutableList<PublishedSlot>,
) {
    if (hidden) return
    val signature = qualified(owner, declaration.name ?: "<anonymous>")
    declaration.getTypeReference()?.let { slots += slot(signature, it) }
    boundsOf(declaration).forEach { bound -> slots += slot(signature, bound) }
}

/** A published slot: the signature it belongs to, and the names its type holds. */
private fun slot(
    signature: String,
    reference: KtTypeReference,
): PublishedSlot = PublishedSlot(signature, reference.text, typeNames(reference))

/** The name of a declaration, qualified by the declaration that holds it. */
private fun qualified(
    owner: String?,
    name: String,
): String = if (owner == null) name else owner + "." + name

/**
 * The user types a type reference names — the outer one and every one nested in it.
 *
 * The model sits *inside* the generic, one level down (`Flow<List<IndexedRecord<Task>>>`),
 * and a rule that stopped at the outermost name would pass the very declaration that
 * started the change.
 */
private fun typeNames(reference: KtTypeReference): List<TypeName> {
    val found = mutableListOf<TypeName>()

    fun walk(element: KtElement?) {
        when (element) {
            is KtUserType -> {
                // A user type without a name is not a name anything can refer to.
                element.referenceExpression?.text?.let { name ->
                    found += TypeName(element.qualifier?.text, name)
                }
                walk(element.qualifier)
                element.typeArguments.forEach { projection -> walk(projection.typeReference?.typeElement) }
            }

            is KtNullableType -> {
                walk(element.innerType)
            }

            is KtFunctionType -> {
                walk(element.receiverTypeReference?.typeElement)
                element.parameters.forEach { parameter -> walk(parameter.typeReference?.typeElement) }
                walk(element.returnTypeReference?.typeElement)
            }

            else -> {
                // A type element the walk does not know: nothing to read in it.
            }
        }
    }

    walk(reference.typeElement)
    return found
}
