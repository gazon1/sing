package com.singularity.todo.pkl

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.inject.Inject

/**
 * The tasks of a configuration, as CACHEABLE tasks.
 *
 * The evaluation is a pure function of the Pkl modules, of the tool jar, of
 * the approved environment variables and of the JVM the tools run with — so
 * the task says so, and a build cache entry can restore the generated Kotlin
 * instead of running the evaluation again.
 *
 * Every value that can change the result is an INPUT, and nothing else is:
 * the modules, the allowlist, the approved values, the tools and the identity
 * of the JVM. The path of the JVM is NOT an input — a path is a property of
 * the machine and not of the result — and the identity is: a build that ran
 * with another JVM must not reuse the result of the build before it.
 */
internal abstract class PklEvaluationBase : DefaultTask() {
    /** The configuration modules the evaluation reads. */
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val pklModules: DirectoryProperty

    /** The file that declares the approved environment variables. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val allowlist: RegularFileProperty

    /** The root module of the configuration, relative to the modules. */
    @get:Input
    abstract val rootModule: Property<String>

    /** The Pkl tools: the jar the evaluation runs with. */
    @get:Classpath
    abstract val pklTools: ConfigurableFileCollection

    /**
     * The values of the approved variables: the only environment the
     * evaluation may read, and the only environment that is an input of it.
     */
    @get:Input
    abstract val approvedEnvironment: MapProperty<String, String>

    /**
     * The values of the checkout's own `local.properties`: the fallback of
     * the environment, and an input of the evaluation like the environment
     * itself.
     *
     * Only the keys the allowlist names are here: the file holds the keys of
     * the whole checkout, and a value that no approved variable names is not
     * configuration.
     */
    @get:Input
    abstract val localValues: MapProperty<String, String>

    /**
     * The identity of the JVM the Pkl tools run with: its vendor and its
     * version, and not the path it happens to live at.
     *
     * The path is a property of the machine, and a build cache entry that
     * carries it does not travel. The identity travels, and a build that ran
     * with another JVM invalidates the result of the build before it.
     */
    @get:Input
    abstract val javaToolchain: Property<String>

    /** The executable of that JVM. It is not an input: the identity is. */
    @get:Internal
    abstract val javaExecutable: Property<String>

    /** The process that runs the Pkl tools. */
    @get:Inject
    abstract val execOperations: ExecOperations

    /** The evaluation, with its rules. */
    protected fun evaluation(): PklEvaluation =
        try {
            PklEvaluation(
                modulesDir = pklModules.get().asFile,
                rootModule = rootModule.get(),
                allowlist = allowlist.get().asFile,
                approvedEnvironment = approvedEnvironment.get(),
                localValues = localValues.get(),
                cli = PklCli(execOperations, javaExecutable.get(), pklTools.asPath),
            )
        } catch (error: PklPolicyException) {
            // The rules refused the configuration before anything ran. The
            // message names the variable or the file, and it is the whole of
            // the diagnostic: a stack trace of the plugin would bury it.
            throw GradleException(error.message ?: "the configuration is not allowed")
        }
}

/**
 * The official Pkl Kotlin code generator, as a CACHEABLE task.
 *
 * The generator writes the TYPES of the configuration: a Pkl module becomes
 * a Kotlin data class whose constructor takes the properties.
 */
@CacheableTask
internal abstract class PklCodegenTask : PklEvaluationBase() {
    /** The generated Kotlin: the shape of the configuration. */
    @get:OutputDirectory
    abstract val generatedTypes: DirectoryProperty

    /**
     * The generation.
     *
     * The generation happens in a staging directory and is PUBLISHED after it
     * is complete: a generation that failed leaves no Kotlin behind that could
     * be mistaken for a complete one, and the tree that was there before is
     * not replaced by a half-written one.
     */
    @TaskAction
    fun generate() {
        val evaluation = evaluation()
        evaluation.check()

        val target = generatedTypes.get().asFile
        // The staging is NEXT TO the place the result belongs to: the same
        // filesystem, so that publishing it is a rename and not a copy.
        val staging = PklFiles.stagingOf(target)
        staging.deleteRecursively()
        staging.mkdirs()

        val outcome = evaluation.cli().codegen(evaluation.modules, evaluation.modulesDir, staging, evaluation.values)
        if (outcome.exitCode != 0) {
            staging.deleteRecursively()
            throw GradleException(
                "the Pkl code generator failed — the diagnostics above name the module and the property\n" +
                    PklPolicy.redact(outcome.diagnostics, evaluation.values),
            )
        }

        // The Kotlin code generator writes a Java-mapper properties file next
        // to the Kotlin, and its content carries the time of the run — two
        // clean builds would differ, and a reproducible output is the point of
        // a generated source. Nothing here uses the Java mapper, so the file
        // is removed and the generated Kotlin is the whole artifact. The
        // removal is checked: a cleanup that fails leaves a file whose content
        // is the time of the run inside the generated tree.
        val resources = File(staging, "resources")
        if (resources.isDirectory && !resources.deleteRecursively()) {
            staging.deleteRecursively()
            throw GradleException(
                "${resources.path}: the generated resources directory could not be removed — the " +
                    "generated tree would carry a file whose content is the time of the run, and the " +
                    "output would not be reproducible",
            )
        }

        PklPolicy.verifyGeneratedOutput(evaluation.modules, staging)
        PklFiles.publish(staging, target)
    }
}

/**
 * The evaluation of the configuration module, as JSON.
 *
 * The official generator writes TYPES: a Pkl module becomes a Kotlin data
 * class whose constructor takes the properties, and the values the module
 * declares are materialized nowhere. The evaluation is what produces the
 * values, and JSON is what carries them from the evaluator to the value
 * channel.
 */
@CacheableTask
internal abstract class PklEvaluationTask : PklEvaluationBase() {
    /** The evaluated module: the VALUES of the configuration. */
    @get:OutputFile
    abstract val evaluatedModule: RegularFileProperty

    /**
     * The evaluation.
     *
     * The JSON is written to a staging file and published after it is
     * checked: a configuration that holds a secret never reaches the output,
     * the diagnostics or the build cache, and a failed evaluation leaves the
     * output of the build before it alone.
     */
    @TaskAction
    fun evaluate() {
        val evaluation = evaluation()
        evaluation.check()

        val target = evaluatedModule.get().asFile
        // The staging is NEXT TO the place the result belongs to: the same
        // filesystem, so that publishing it is a rename and not a copy.
        val staging = PklFiles.stagingOf(target)
        staging.parentFile?.mkdirs()
        staging.delete()

        val outcome =
            evaluation
                .cli()
                .evaluate(evaluation.rootModuleFile, evaluation.modulesDir, staging, evaluation.values)
        if (outcome.exitCode != 0) {
            staging.delete()
            throw GradleException(
                "the evaluation failed — the diagnostics above name the module and the property\n" +
                    PklPolicy.redact(outcome.diagnostics, evaluation.values),
            )
        }

        val findings = PklPolicy.findSecretValuesInData(PklJson.parse(staging))
        if (findings.isNotEmpty()) {
            staging.delete()
            throw GradleException(findings.joinToString("\n"))
        }

        PklFiles.publish(staging, target)
    }
}

/**
 * The values of the evaluated configuration, as Kotlin.
 *
 * The channel reads the generated types and the evaluated values and writes
 * one Kotlin file: the values as constants, and one instance of the generated
 * type. It is a pure function of the two, and it writes nothing else.
 */
@CacheableTask
internal abstract class PklValuesTask : DefaultTask() {
    /** The generated types: the shape of the configuration. */
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val typesDir: DirectoryProperty

    /** The evaluated module: the values of the configuration. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val evaluatedFile: RegularFileProperty

    /** The name of the generated class of the root module. */
    @get:Input
    abstract val rootClass: Property<String>

    /** The Kotlin the channel writes. */
    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    /**
     * The channel runs.
     *
     * The paths are absolute, and the paths are NOT an input: the declared
     * inputs are the types, the evaluated module and the root class, all of
     * them read with relative path sensitivity, so a build cache entry stays
     * portable between checkouts. What the channel writes does not name a
     * path either — the output is the same file wherever the checkout is.
     */
    @TaskAction
    fun generate() {
        val rendered =
            try {
                PklValues.render(
                    typesDir = typesDir.get().asFile,
                    evaluatedFile = evaluatedFile.get().asFile,
                    rootClass = rootClass.get(),
                )
            } catch (error: PklPolicyException) {
                throw GradleException(error.message ?: "the values cannot be carried")
            }
        PklValues.publish(rendered, outputDir.get().asFile)
    }
}

/**
 * The policy of the evaluation, proven.
 *
 * The evaluation reads the outside world, and the rules about WHAT it may
 * read live in the plugin. A rule nobody runs is a rule nobody has: this
 * task runs the policy against fixtures that must succeed and fixtures that
 * must fail, and it fails the build when one of them behaves differently than
 * the policy says.
 *
 * The task is not cacheable: it is a check and not a product, and a check
 * that a build cache can restore is a check that stops running.
 */
internal abstract class PklPolicyCheckTask : DefaultTask() {
    /** The Pkl tools: the jar the fixtures are evaluated with. */
    @get:Classpath
    abstract val pklTools: ConfigurableFileCollection

    /** The fixtures: the modules the policy is judged by. */
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val fixtures: DirectoryProperty

    /** The identity of the JVM the Pkl tools run with. */
    @get:Input
    abstract val javaToolchain: Property<String>

    /** The executable of that JVM. It is not an input: the identity is. */
    @get:Internal
    abstract val javaExecutable: Property<String>

    /** The process that runs the Pkl tools. */
    @get:Inject
    abstract val execOperations: ExecOperations

    /** The check runs. */
    @TaskAction
    fun check() {
        val failures =
            PklPolicyCheck.run(
                fixtures = fixtures.get().asFile,
                cli = PklCli(execOperations, javaExecutable.get(), pklTools.asPath),
                workspace = temporaryDir,
            )
        if (failures.isNotEmpty()) {
            failures.forEach { logger.error(it) }
            throw GradleException(
                "${failures.size} scenario(s) of the configuration policy do not hold — the diagnostics " +
                    "above name the scenario and what it did",
            )
        }
    }
}

/**
 * The files of the tasks: how a result is published.
 *
 * A result is prepared in a staging place NEXT TO the place it belongs to —
 * the same filesystem, so that publishing it is a rename and not a copy — and
 * it is published by a TRANSACTION:
 *
 *  1. the result that is there, if there is one, is moved aside to a backup
 *     next to it;
 *  2. the staging is moved onto the place the result belongs to;
 *  3. the backup is removed.
 *
 * A publication that fails leaves the result of the build before it alone:
 * the backup is moved back, and when even that fails, BOTH failures are
 * reported and the backup — the only copy that is left — is named.
 *
 * The transaction is not the atomic swap of two directories: the JVM has no
 * such primitive, and a filesystem that does not have it does not keep the
 * promise either. What the mechanism guarantees is the one that matters — a
 * failed publication does not destroy what was there.
 */
internal object PklFiles {
    /** The suffix of the staging of a result. */
    private const val STAGING_SUFFIX = ".staging"

    /** The suffix of the backup of a result. */
    const val BACKUP_SUFFIX = ".backup"

    /**
     * The file operations a publication is made of.
     *
     * The seam exists so that a failure of the PUBLICATION can be proved: a
     * filesystem that fails on demand is not something a test can ask for, and
     * a publication that cannot fail is a publication whose failure nobody
     * proved.
     */
    interface Operations {
        /** Moves [source] onto [target]. */
        fun move(
            source: File,
            target: File,
        )

        /** Removes [target] and everything under it. */
        fun remove(target: File)
    }

    /** The operations of a publication on a real filesystem. */
    object RealOperations : Operations {
        override fun move(
            source: File,
            target: File,
        ) {
            // An atomic move is the whole of the guarantee: if the filesystem
            // cannot move atomically, the publication fails rather than falling
            // back to a move that can leave the result half-written.
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        }

        override fun remove(target: File) {
            if (!target.exists()) {
                return
            }
            if (!target.deleteRecursively()) {
                throw GradleException("${target.path}: the file could not be removed")
            }
        }
    }

    /** The staging of [target]: next to it, on the same filesystem. */
    fun stagingOf(target: File): File = File(target.parentFile, staged(target.name, STAGING_SUFFIX))

    /** The backup of [target]: next to it, on the same filesystem. */
    fun backupOf(target: File): File = File(target.parentFile, staged(target.name, BACKUP_SUFFIX))

    /**
     * Publish [staging] as [target], replacing the result that is there.
     *
     * The result that is there is moved aside before the new one is put in
     * its place, and it is moved back when the publication fails. A failure
     * of the publication therefore leaves the result of the build before it
     * exactly as it was.
     */
    fun publish(
        staging: File,
        target: File,
        operations: Operations = RealOperations,
    ) {
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            throw GradleException("${target.path}: the directory of the result could not be created")
        }
        val backup = backupOf(target)
        recover(backup, target, operations)

        val hadResult = target.exists()
        if (hadResult) {
            try {
                operations.move(target, backup)
            } catch (error: Exception) {
                throw GradleException(
                    "${target.path}: the result of the build before it could not be set aside — ${error.message}",
                )
            }
        }
        try {
            operations.move(staging, target)
        } catch (publication: Exception) {
            val restoration = restore(backup, target, hadResult, operations)
            throw GradleException(
                if (restoration == null) {
                    "${target.path}: the new result could not be published — ${publication.message}\n" +
                        "${target.path}: the result of the build before it was restored"
                } else {
                    "${target.path}: the new result could not be published — ${publication.message}\n" +
                        "${target.path}: the result of the build before it could not be restored — " +
                        "${restoration.message}\n" +
                        "${backup.path}: the result of the build before it is still there"
                },
            )
        }
        if (hadResult) {
            try {
                operations.remove(backup)
            } catch (cleanup: Exception) {
                throw GradleException(
                    "${target.path}: the new result was published, but the result of the build before it " +
                        "could not be removed — ${cleanup.message}\n" +
                        "${backup.path}: the result of the build before it is still there",
                )
            }
        }
    }

    /**
     * The leftover of a publication that failed to restore.
     *
     * A backup with no result next to it is the copy of the result of the
     * build before it, and it is put back where it belongs. A backup next to
     * a result is a leftover of an earlier build, and the result next to it
     * is the newer one.
     */
    private fun recover(
        backup: File,
        target: File,
        operations: Operations,
    ) {
        if (!backup.exists()) {
            return
        }
        if (!target.exists()) {
            try {
                operations.move(backup, target)
            } catch (error: Exception) {
                throw GradleException(
                    "${backup.path}: the result of a failed publication could not be restored — ${error.message}",
                )
            }
            return
        }
        try {
            operations.remove(backup)
        } catch (error: Exception) {
            throw GradleException(
                "${backup.path}: the leftover of a failed publication could not be removed — ${error.message}",
            )
        }
    }

    /**
     * The result of the build before it, put back where it belongs.
     *
     * The failure of the restoration is returned and not thrown: it belongs
     * to the report of the publication, and the two of them are told
     * together.
     */
    private fun restore(
        backup: File,
        target: File,
        hadResult: Boolean,
        operations: Operations,
    ): Exception? {
        if (!hadResult) {
            return null
        }
        return try {
            operations.move(backup, target)
            null
        } catch (error: Exception) {
            error
        }
    }

    /** The name of a staged file: the suffix goes before the extension. */
    private fun staged(
        name: String,
        suffix: String,
    ): String {
        val extension = name.substringAfterLast('.', "")
        if (extension.isEmpty() || extension == name) {
            return name + suffix
        }
        return name.removeSuffix(".$extension") + suffix + ".$extension"
    }
}
