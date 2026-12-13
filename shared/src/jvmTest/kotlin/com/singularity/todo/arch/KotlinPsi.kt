package com.singularity.todo.arch

import org.jetbrains.kotlin.K1Deprecation
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtPsiFactory

/**
 * The Kotlin syntax tree, parsed by the compiler's own parser.
 *
 * ## Why a syntax tree and not the text
 *
 * A gate that reads the *text* of a source file cannot tell a call from a
 * mention: a comment that names a function is not a call to it, and a call
 * whose argument is chosen by a condition is not the argument the text names.
 * The syntax tree answers both — a call is a call, and an argument is the
 * expression that is really there.
 *
 * The compiler is already on the test classpath (Konsist brings it, and the
 * `jvmTest` source set declares it because the Koin guard names PSI types),
 * so this costs nothing but the parsing.
 *
 * The environment is bootstrapped the way Konsist bootstraps its own, because
 * both need a Kotlin project to parse with. The extension storage setter is
 * called reflectively: it is not visible to Kotlin source outside the compiler
 * module.
 */
@OptIn(K1Deprecation::class, CompilerConfiguration.Internals::class, ExperimentalCompilerApi::class)
internal object KotlinPsi {
    private val project by lazy {
        val configuration =
            CompilerConfiguration().apply {
                setExtensionsStorageIfSupported()
            }
        KotlinCoreEnvironment
            .createForProduction(
                Disposer.newDisposable("kotlin-psi"),
                configuration,
                EnvironmentConfigFiles.JVM_CONFIG_FILES,
            ).project
    }

    private val psiFactory by lazy { KtPsiFactory(project, false) }

    /** The syntax tree of [text], as a file named [name]. */
    fun file(
        name: String,
        text: String,
    ): KtFile = psiFactory.createFile(name, text)

    /**
     * Parses inside an environment of its own, and lets that environment go afterwards.
     *
     * A scan that reads hundreds of files cannot keep their syntax trees: the trees are
     * what a memory-limited test worker dies on. An environment of its own is disposed
     * at the end of the block, and the trees go with it.
     */
    fun <T> inOwnEnvironment(block: (KtPsiFactory) -> T): T {
        val disposable = Disposer.newDisposable("kotlin-psi-scan")
        try {
            val configuration =
                CompilerConfiguration().apply {
                    setExtensionsStorageIfSupported()
                }
            val project =
                KotlinCoreEnvironment
                    .createForProduction(
                        disposable,
                        configuration,
                        EnvironmentConfigFiles.JVM_CONFIG_FILES,
                    ).project
            return block(KtPsiFactory(project, false))
        } finally {
            Disposer.dispose(disposable)
        }
    }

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
}
