package com.singularity.todo.test.helpers

import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.test.fakes.FakeAppDatabase
import io.qameta.allure.Allure
import io.qameta.allure.AllureLifecycle
import kotlinx.coroutines.CancellationException
import org.koin.core.Koin
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * Dumps the current unmerged semantics tree, or a note if unavailable.
 *
 * Uses the unmerged tree: the whole point of debugging a selector is to see the
 * raw nodes before Compose folds them, and a merged tree hides exactly the
 * duplicate `Text` that makes `onNodeWithText` fail on ambiguity.
 *
 * **Every root is dumped, not just the first.** The app can end up with more than one
 * Compose root — a `Dialog` or an overlay gets its own — and `onRoot` insists on
 * exactly one: with two roots it throws "Expected exactly '1' node but found '2'",
 * and the diagnostic that was supposed to explain the failure explains nothing
 * instead. The failure path is the one moment a test cannot afford a silent gap.
 */
@OptIn(ExperimentalTestApi::class)
internal fun DesktopComposeUiTest.dumpSemantics(): String =
    // An ordinary failure of the dump is a gap in the report, and the report
    // says so. A cancellation and an interrupt are not ordinary failures:
    // they reach the caller, which reports them — swallowed here, they would
    // turn an interrupted thread into a plain "tree unavailable" line.
    runBestEffortDiagnostic(
        fallback = { error: Throwable -> "<semantics tree unavailable: ${error.message}>" },
    ) {
        semanticsTree(maxDepth = 25)
    }

/**
 * One diagnostic artifact and the operation that writes it.
 *
 * The artifacts are a list of named operations rather than a fixed sequence of
 * code, because they are collected one by one: a failure in one of them is
 * reported and the others still run.
 */
class Artifact(
    /** The name the report uses for this artifact — usually the file it writes. */
    val name: String,
    /** The operation that produces the artifact. */
    val write: () -> Unit,
)

/** An artifact that could not be collected, and the error that stopped it. */
class ArtifactError(
    /** The name of the artifact. */
    val name: String,
    /** The error that stopped it. */
    val error: Throwable,
)

/**
 * The result of one artifact collection.
 *
 * @param errors      The artifacts that could not be collected.
 * @param interrupted Whether one of the artifacts was interrupted.
 *
 * The interrupt is reported instead of acted upon: the collection clears the
 * flag so that the remaining diagnostics can run, and the *caller* puts the
 * flag back — after the teardown that must not run with it set.
 */
class ArtifactCollectionResult(val errors: List<ArtifactError>, val interrupted: Boolean)

/**
 * The result of preparing the directory of an attempt.
 *
 * @param prepared    Whether the directory is ours, and the artifacts may write into it.
 * @param interrupted Whether the preparation was interrupted.
 *
 * The preparation is a filesystem operation, and it can be interrupted like
 * any other: the same classification as everywhere else decides what an
 * interrupt means here — the flag is cleared, the attempt is not retried, and
 * the flag goes back on after the teardown.
 */
class AttemptDirPreparation(val prepared: Boolean, val interrupted: Boolean)

/**
 * The directory under `build/diagnostics/` where this test's artifacts live.
 *
 * Structure:
 * ```
 * build/diagnostics/<TestClassSimpleName>/
 *   <invocationId>/       — one per harness invocation, see [DiagnosticsDirs]
 *     attempt-1/
 *       db-state.txt     — FakeAppDatabase dump
 *       kermit.log       — Kermit ring-buffer contents
 *       coroutines.txt   — kotlinx-coroutines-debug snapshot
 *       steps.txt        — StepRecorder log (empty when no steps recorded)
 *       tree.txt         — semantics tree at failure
 *       nodes.txt         — tagged nodes: tag/text/contentDescription/bounds
 *       screenshot.png    — screen capture
 *       screenshot-annotated.png — screen capture with bounding-box overlays
 *     attempt-2/         — retry only
 *       …
 *   baseline/             — the last known good screen, class-scoped
 * ```
 */
data class FailureBundle(
    val testClassSimpleName: String,
    val attempt: Int,
    val outputDir: File,
    /**
     * The artifacts that could not be collected.
     *
     * A diagnostic failure is reported, never fatal: it rides along as a
     * suppressed exception on the failure it explains.
     */
    val errors: List<ArtifactError> = emptyList(),
    /**
     * Whether the collection was interrupted.
     *
     * An interrupt that happened *inside* the diagnostics is a fact about the
     * thread, not about the test: the test is not retried because of it, and
     * the flag goes back on after the teardown.
     */
    val interrupted: Boolean = false,
) {
    /** Path printed in the suppressed exception message so it appears in CI logs. */
    val path: String = outputDir.absolutePath

    /** Screen capture PNG. */
    val screenshotFile: File get() = outputDir.resolve("screenshot.png")

    /** FakeAppDatabase human-readable state. */
    val dbStateFile: File get() = outputDir.resolve("db-state.txt")

    /** Kermit ring-buffer contents. */
    val kermitLogFile: File get() = outputDir.resolve("kermit.log")

    /** Coroutine dump via kotlinx-coroutines-debug agent. */
    val coroutinesFile: File get() = outputDir.resolve("coroutines.txt")

    /** Step recorder log — written by StepRecorder. */
    val stepsFile: File get() = outputDir.resolve("steps.txt")

    /** Semantics tree at the moment of failure. */
    val treeFile: File get() = outputDir.resolve("tree.txt")

    /** Nodes with testTag: tag / text / contentDescription / bounds. */
    val nodesFile: File get() = outputDir.resolve("nodes.txt")

    /** Screenshot with bounding-box overlays and tag labels. */
    val screenshotAnnotatedFile: File get() = outputDir.resolve("screenshot-annotated.png")

    /**
     * The files this bundle reports and attaches, with the media type Allure shows them as.
     *
     * One list behind both [addSuppressedTo] and [attachToAllure]: the names a test
     * report prints and the attachments it carries cannot drift apart.
     */
    private val artifacts: List<Pair<File, String>> =
        listOf(
            screenshotFile to "image/png",
            screenshotAnnotatedFile to "image/png",
            stepsFile to "text/plain",
            kermitLogFile to "text/plain",
            treeFile to "text/plain",
            nodesFile to "text/plain",
            dbStateFile to "text/plain",
            coroutinesFile to "text/plain",
        )

    /**
     * Adds all captured artifacts to [throwable] as suppressed exceptions so the
     * CI test report displays the paths alongside the failure reason.
     *
     * An artifact that failed carries its error along, so the report says *why*
     * the file is missing and not only that it is.
     */
    fun addSuppressedTo(throwable: Throwable) {
        artifacts.forEach { (file, _) ->
            if (file.exists()) {
                throwable.addSuppressed(Exception("<available: ${file.name}>"))
            } else {
                throwable.addSuppressed(Exception("<unavailable: ${file.name}>"))
            }
        }
        errors.forEach { failure ->
            throwable.addSuppressed(
                Exception("<artifact failed: ${failure.name}>", failure.error),
            )
        }
        throwable.addSuppressed(Exception("<diagnostics: $path>"))
    }

    /**
     * Attaches every artifact that exists to the running Allure testcase.
     *
     * Called only by the attempt that ends the test: a retry that passes must not
     * carry a failure attachment, and an earlier attempt's bundle stays on disk.
     *
     * Best-effort by construction — a missing file is skipped and a failed write is
     * swallowed, because a diagnostics path that throws would replace the failure it
     * exists to explain. The native Allure failure already carries the throwable and
     * its cause chain; no stack trace is attached here.
     */
    fun attachToAllure(lifecycle: AllureLifecycle = Allure.getLifecycle()) {
        artifacts.forEach { (file, mediaType) ->
            if (!file.isFile) return@forEach
            // Best-effort, one file at a time: an ordinary failure of one
            // attachment is a gap in the report, and the next file still goes.
            // A cancellation and an interrupt are not ordinary failures — they
            // reach the caller, which reports them.
            runBestEffortDiagnostic {
                file.inputStream().use { stream ->
                    lifecycle.addAttachment(file.name, mediaType, file.extension, stream)
                }
            }
        }
    }

    companion object {
        /**
         * How long the semantics dump may take before it is abandoned.
         *
         * A dump that never returns is worse than no dump: it turns a reported failure
         * into a hung test, and the hang says nothing about what failed.
         */
        internal const val SEMANTICS_DUMP_TIMEOUT_MS = 10_000L

        /** How long a screenshot capture may take before it is abandoned. */
        internal const val SCREENSHOT_TIMEOUT_MS = 10_000L

        /**
         * Collects every artifact, one by one.
         *
         * The collection is **best-effort per artifact**: an ordinary failure is
         * reported in the result and the remaining artifacts still run — a
         * failing screenshot must not cost the database dump.
         *
         * A [kotlinx.coroutines.CancellationException] and an [Error] are **not**
         * swallowed: a cancelled test must not be reported as a green one, and an
         * Error stays an Error instead of becoming a diagnostic failure.
         *
         * An interrupt is reported like any other failure, and the interrupt
         * flag is **cleared** instead of being set: the remaining diagnostics
         * have to be able to run, and the teardown that follows them breaks
         * when the flag is set. The result says that the interrupt happened,
         * and the caller puts the flag back after the teardown.
         *
         * "An interrupt" is what [FailureClassification.isInterrupt] says it
         * is: an [InterruptedException] and a
         * [java.nio.channels.ClosedByInterruptException]. The second one is the
         * same event seen from the I/O side — a blocking read woke up because
         * the thread was interrupted — and the interrupt flag may well still
         * be set when it arrives: catching it is not the same as handling it.
         */
        internal fun collectArtifacts(artifacts: List<Artifact>): ArtifactCollectionResult {
            val errors = mutableListOf<ArtifactError>()
            var interrupted = false
            artifacts.forEach { artifact ->
                runCatchingCancellable { artifact.write() }
                    .onFailure { error ->
                        if (FailureClassification.isInterrupt(error)) {
                            // The flag is cleared, not set: the diagnostics that
                            // follow must be able to run, and the caller decides
                            // when the flag goes back on.
                            interrupted = true
                            Thread.interrupted()
                        }
                        errors += ArtifactError(artifact.name, error)
                    }
            }
            return ArtifactCollectionResult(errors = errors, interrupted = interrupted)
        }

        /**
         * Captures all available diagnostics into [FailureBundle] and writes each
         * artifact to disk.
         *
         * Each artifact is written independently — one missing or unavailable file does
         * not prevent the others from being captured.
         *
         * @param dirs            The owner of the directories — it decides where this
         *                        attempt's artifacts live.
         * @param testInstance    The live [DesktopComposeUiTest]; its
         *                        [DesktopComposeUiTest.captureToImage] is used for
         *                        the screenshot.
         * @param app             The [Koin] application the test started with;
         *                        used to resolve [FakeAppDatabase] for state dump.
         * @param attempt         Retry count (1-based); determines the subdirectory.
         * @param kermitBuffer    The [RingBufferLogWriter] installed by the harness,
         *                        if any; may be null when logging was never enabled.
         * @param steps           The [StepRecorder] for the current test, if any;
         *                        used to write steps.txt in the bundle.
         * @param highlightTag    Tag of the last failed step, if any; passed to
         *                        [captureAnnotated] for red highlighting.
         * @param artifacts       The artifacts to collect; the default is the full
         *                        set of the bundle.
         */
        @OptIn(ExperimentalTestApi::class)
        suspend fun capture(
            dirs: DiagnosticsDirs,
            testInstance: DesktopComposeUiTest,
            app: Koin,
            attempt: Int,
            kermitBuffer: RingBufferLogWriter?,
            steps: StepRecorder? = null,
            highlightTag: String? = null,
            artifacts: List<Artifact> =
                defaultArtifacts(dirs, testInstance, app, attempt, kermitBuffer, steps, highlightTag),
        ): FailureBundle {
            val errors = mutableListOf<ArtifactError>()
            val bundle =
                FailureBundle(
                    testClassSimpleName = dirs.testClassSimpleName,
                    attempt = attempt,
                    outputDir = dirs.attemptDir(attempt),
                )

            // Freeze the frame clock FIRST. Order: hang-proof artifacts first, screenshot
            // last — and the freeze has to precede every one of them, not just the
            // screenshot.
            //
            // captureToImage blocks on EventQueue.invokeAndWait: if the failure left an
            // endless redraw loop running, the EDT never releases and the screenshot hangs.
            // The same is true of the semantics dump, which waits for the scene to go
            // idle. Freezing the frame clock first breaks BOTH known hang modes:
            // recomposition and animation invalidations are delivered as frame-clock
            // callbacks, and a frozen clock stops scheduling them, so the composition
            // reaches "idle" immediately and the capture proceeds. The screenshot shows
            // the last composed frame — exactly what diagnosis needs.
            // -Dsingularity.test.screenshot=false still skips the capture entirely.
            //
            // The clock is restored by the harness at the end of the attempt — the
            // failure path that follows this capture (the semantics tree attached to
            // the failure) needs the frozen clock as much as the capture did.
            runCatchingCancellable { testInstance.mainClock.autoAdvance = false }
                .onFailure { error -> errors += ArtifactError("frame clock", error) }

            // The directory of this attempt is prepared BEFORE the artifacts:
            // the artifacts write into it, and a directory that is not ours
            // must not be written into at all. A preparation that failed is
            // reported like a failed artifact — and the artifacts that write
            // into that directory do not run. Reporting the refusal and then
            // writing into the refused directory anyway would leave the
            // guarantee of exclusive ownership as a message in a report.
            //
            // An interrupt of the preparation is reported the way an interrupt
            // of an artifact is reported: the flag is cleared, and the bundle
            // says that the thread was interrupted — so the attempt is not
            // retried and the flag goes back on after the teardown.
            val preparation = prepareAttemptDir(dirs, attempt, errors)
            if (!preparation.prepared) {
                return bundle.copy(errors = errors, interrupted = preparation.interrupted)
            }

            val collection = collectArtifacts(artifacts)

            return bundle.copy(
                errors = errors + collection.errors,
                interrupted = preparation.interrupted || collection.interrupted,
            )
        }

        /**
         * Prepares the directory of [attempt] and says whether it is ours.
         *
         * The preparation is the owner's operation ([DiagnosticsDirs.prepareAttemptDir]):
         * it creates the directory exclusively, and it refuses a directory that
         * belongs to another invocation. A refusal — and any other ordinary
         * filesystem error — is recorded in [errors] and stops the artifacts
         * that write into that directory.
         *
         * An **interrupt** of the preparation is an interrupt of the thread all
         * the same, and it is classified by the same table as everywhere else
         * ([FailureClassification.isInterrupt]): the flag is cleared — the
         * diagnostics that follow have to be able to run — and the result says
         * that the interrupt happened, so the caller does not retry the attempt
         * and puts the flag back after the teardown.
         *
         * A cancellation and an `Error` are **not** swallowed: a cancelled test
         * must not be reported as a green one, and an `Error` stays an `Error`
         * instead of becoming a diagnostic failure.
         */
        internal fun prepareAttemptDir(
            dirs: DiagnosticsDirs,
            attempt: Int,
            errors: MutableList<ArtifactError>,
        ): AttemptDirPreparation =
            try {
                dirs.prepareAttemptDir(attempt)
                AttemptDirPreparation(prepared = true, interrupted = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Error) {
                throw e
            } catch (e: Exception) {
                val interrupted = FailureClassification.isInterrupt(e)
                if (interrupted) {
                    // The flag is cleared, not set: the diagnostics that follow
                    // must be able to run, and the caller decides when the flag
                    // goes back on.
                    Thread.interrupted()
                }
                errors += ArtifactError("attempt directory", e)
                AttemptDirPreparation(prepared = false, interrupted = interrupted)
            }

        /**
         * The artifacts of the bundle, in the order they are collected.
         *
         * Every one of them is independent: the database dump, the log, the
         * coroutine dump, the steps, the semantics tree, the screenshots and the
         * baseline diff. The directory they write into is prepared before them —
         * that preparation is a precondition, not an artifact: a directory that
         * is not ours must not be written into.
         */
        @OptIn(ExperimentalTestApi::class)
        private fun defaultArtifacts(
            dirs: DiagnosticsDirs,
            testInstance: DesktopComposeUiTest,
            app: Koin,
            attempt: Int,
            kermitBuffer: RingBufferLogWriter?,
            steps: StepRecorder?,
            highlightTag: String?,
        ): List<Artifact> {
            val bundle = FailureBundle(dirs.testClassSimpleName, attempt, dirs.attemptDir(attempt))
            val artifacts = mutableListOf<Artifact>()

            // Database state — testPlatformModule() binds the database under the
            // `AppDatabase` interface, NOT under its implementation type, so this must
            // resolve by the interface and cast. Resolving `getOrNull<FakeAppDatabase>()`
            // always returned null and silently produced a placeholder file.
            artifacts +=
                Artifact("db-state.txt") {
                    val db = app.getOrNull<AppDatabase>() as? FakeAppDatabase
                    writeFile(bundle.dbStateFile) {
                        db?.dumpAll() ?: "<no FakeAppDatabase in the test Koin graph>"
                    }
                }

            // Kermit ring buffer
            artifacts +=
                Artifact("kermit.log") {
                    val logs = kermitBuffer?.drain() ?: "<ring buffer not available>"
                    writeFile(bundle.kermitLogFile) { logs }
                }

            // Coroutine dump — kotlinx-coroutines-debug agent snapshot; see DesktopCoroutineDiagnostics
            artifacts +=
                Artifact("coroutines.txt") {
                    writeFile(bundle.coroutinesFile) {
                        DesktopCoroutineDiagnostics.dump(dirs.testClassSimpleName, attempt)
                    }
                }

            // Step recorder log — always written (empty when no steps recorded)
            artifacts +=
                Artifact("steps.txt") {
                    writeFile(bundle.stepsFile) {
                        steps?.format() ?: ""
                    }
                }

            // Semantics tree — written as a file so it is available in the bundle
            // directory without needing to parse the JUnit XML report. The unmerged tree
            // is used because it shows the raw nodes before Compose folds them.
            //
            // Bounded: the dump waits for the scene to go idle and for the draw to
            // complete, and a scene that never settles must not turn a failing test
            // into a hanging one. The bundle is a diagnostic — it may be missing.
            artifacts +=
                Artifact("tree.txt") {
                    writeFile(bundle.treeFile) {
                        withFailurePathTimeout(
                            SEMANTICS_DUMP_TIMEOUT_MS,
                            "<semantics tree unavailable: dump timed out>",
                        ) {
                            testInstance.dumpSemantics()
                        }
                    }
                }

            // Screenshot — captureToImage() on SkikoComposeUiTest is available in 1.12.0.
            //
            // captureToImage blocks on EventQueue.invokeAndWait, so a failure that left
            // an endless redraw loop running never releases it, and a coroutine timeout
            // cannot cancel a blocking EDT wait — the diagnostic path itself hung and
            // masked the real failure. The frozen frame clock above breaks that mode;
            // the timeout below is the backstop for the one it does not.
            if (System.getProperty("singularity.test.screenshot") != "false") {
                artifacts +=
                    Artifact("screenshot.png") {
                        val bitmap =
                            withFailurePathTimeout(SCREENSHOT_TIMEOUT_MS, null) {
                                testInstance.captureToImage()
                            }
                        if (bitmap != null) {
                            val bufferedImage: BufferedImage = bitmap.toAwtImage()
                            ImageIO.write(bufferedImage, "png", bundle.screenshotFile)
                        }
                    }
            }

            // Annotated screenshot: bounding-box overlays on the same frame.
            // Writes nodes.txt unconditionally (text fallback) and screenshot-annotated.png
            // when screenshot is enabled.
            artifacts +=
                Artifact("screenshot-annotated.png") {
                    withFailurePathTimeout(SCREENSHOT_TIMEOUT_MS, Unit) {
                        testInstance.captureAnnotated(
                            highlightTag = highlightTag,
                            file = bundle.screenshotAnnotatedFile,
                            nodesFile = bundle.nodesFile,
                        )
                    }
                }

            // Regression diff vs the baseline snapshot written on a passing run with
            // -Dsingularity.test.baseline=true. Best-effort on both sides: no baseline
            // (or a failed read) simply means no diff.
            artifacts +=
                Artifact("nodes-diff.txt") {
                    val diff = testInstance.diffAgainstBaseline(dirs.baselineDir)
                    if (diff != null) {
                        File(bundle.outputDir, "nodes-diff.txt").writeText(diff)
                    }
                }

            return artifacts
        }

        /**
         * Writes one artifact.
         *
         * The write is *not* guarded here: the collector around it reports a
         * failure, and a guard inside the write would swallow a cancellation and
         * an Error before the collector ever saw them.
         */
        private fun writeFile(
            file: File,
            content: () -> String,
        ) {
            file.writeText(content())
        }
    }
}
