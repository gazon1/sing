package com.singularity.todo.arch

import org.jetbrains.kotlin.K1Deprecation
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPsiFactory
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import java.io.File

/**
 * Finds the process-global Koin entry points in a Kotlin source file.
 *
 * The guard reads the SYNTAX TREE, not the text. That is the whole point: a string,
 * a comment or a URL that mentions a forbidden name is not a call to it, and a call
 * hidden behind a fully qualified name or an alias import is.
 *
 * Two shapes are offences:
 *
 * - an IMPORT of a forbidden name — the alias form included, because
 *   `import org.koin.core.context.startKoin as sk` reaches the same global context;
 * - a FULLY QUALIFIED reference under `org.koin.` to a forbidden name — the shape
 *   that needs no import at all.
 *
 * An unqualified call needs the import, so the import rule covers it.
 *
 * The PSI environment is bootstrapped the way Konsist bootstraps its own, because
 * both need a Kotlin project to parse with. The extension storage setter is called
 * reflectively: it is not visible to Kotlin source outside the compiler module.
 */
@OptIn(K1Deprecation::class, CompilerConfiguration.Internals::class, ExperimentalCompilerApi::class)
internal object KoinGlobalCallScanner {
    /** The names the process-global Koin context is reached through. */
    private val FORBIDDEN_NAMES =
        setOf(
            "startKoin",
            "stopKoin",
            "loadKoinModules",
            "GlobalContext",
            "KoinPlatformTools",
        )

    /** The package the global context lives under — a qualified reference there is Koin's. */
    private const val KOIN_PACKAGE_PREFIX = "org.koin."

    /** The package whose star import brings the global entry points in with it. */
    private const val KOIN_CONTEXT_PACKAGE = "org.koin.core.context"

    private val project by lazy {
        val configuration =
            CompilerConfiguration().apply {
                setExtensionsStorageIfSupported()
            }
        KotlinCoreEnvironment
            .createForProduction(
                Disposer.newDisposable("koin-global-guard"),
                configuration,
                EnvironmentConfigFiles.JVM_CONFIG_FILES,
            ).project
    }

    private val psiFactory by lazy { KtPsiFactory(project, false) }

    /**
     * Kotlin 2.4 wants an extension storage in the compiler configuration; the setter
     * is internal to the compiler module, so it is reached reflectively.
     */
    private fun CompilerConfiguration.setExtensionsStorageIfSupported() {
        val setter =
            runCatching {
                Class
                    .forName("org.jetbrains.kotlin.cli.FrontendConfigurationKeysKt")
                    .getMethod(
                        "setExtensionsStorage",
                        CompilerConfiguration::class.java,
                        CompilerPluginRegistrar.ExtensionStorage::class.java,
                    )
            }.getOrNull() ?: return

        setter.invoke(null, this, CompilerPluginRegistrar.ExtensionStorage())
    }

    /** The offences of one source file. */
    fun offencesIn(file: File): List<String> = offencesIn(file.readText(), file.name)

    /** The offences of one source text. */
    fun offencesIn(
        source: String,
        fileName: String = "Snippet.kt",
    ): List<String> {
        val ktFile = psiFactory.createFile(fileName, source)
        return (importedGlobalNames(ktFile) + qualifiedGlobalCalls(ktFile)).distinct()
    }

    /** The forbidden names this file imports — the alias form counts as well. */
    private fun importedGlobalNames(file: KtFile): List<String> =
        file.importDirectives.mapNotNull { directive ->
            val imported = directive.importedFqName?.asString() ?: return@mapNotNull null
            val importedPath = imported.removeSuffix(".*")
            val name = importedPath.substringAfterLast('.')
            if (name in FORBIDDEN_NAMES || importedPath == KOIN_CONTEXT_PACKAGE) {
                "imports $imported"
            } else {
                null
            }
        }

    /**
     * The forbidden names this file reaches through a fully qualified reference.
     *
     * Only the OUTERMOST qualified expression counts, and never one that belongs to
     * an import — an import directive holds the same qualified text the import rule
     * already reports, and a nested qualifier is part of its enclosing one.
     */
    private fun qualifiedGlobalCalls(file: KtFile): List<String> =
        PsiTreeUtil
            .collectElementsOfType(file, KtDotQualifiedExpression::class.java)
            .filter { it.parent !is KtDotQualifiedExpression }
            .filter { PsiTreeUtil.getParentOfType(it, KtImportDirective::class.java) == null }
            .mapNotNull { expression -> dottedNameOf(expression) }
            .filter { it.startsWith(KOIN_PACKAGE_PREFIX) }
            .filter { name -> name.split('.').any { it in FORBIDDEN_NAMES } }
            .map { "calls $it" }

    /**
     * The dotted name of an expression — the receivers and the callee only, never the
     * arguments. A call argument is a string or an expression of its own, so it must
     * not become part of the name.
     */
    private fun dottedNameOf(expression: KtQualifiedExpression): String? {
        val selector = expression.selectorExpression ?: return null
        val selectorName = simpleNameOf(selector) ?: return null
        val receiverName = receiverNameOf(expression.receiverExpression) ?: return null
        return "$receiverName.$selectorName"
    }

    /** The name of the receiver a qualified expression hangs on. */
    private fun receiverNameOf(receiver: KtExpression?): String? =
        when (receiver) {
            null -> null
            is KtQualifiedExpression -> dottedNameOf(receiver)
            else -> simpleNameOf(receiver)
        }

    /** The name of an expression that names something — a call contributes its callee. */
    private fun simpleNameOf(expression: KtExpression): String? =
        when (expression) {
            is KtNameReferenceExpression -> expression.getReferencedName()
            is KtCallExpression -> expression.calleeExpression?.let { simpleNameOf(it) }
            is KtQualifiedExpression -> dottedNameOf(expression)
            else -> null
        }
}
