package com.singularity.todo.spike.mlkitdecision

import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.SystemClock
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.decision.BooleanQuestion
import com.google.mlkit.genai.decision.ChoiceQuestion
import com.google.mlkit.genai.decision.Content
import com.google.mlkit.genai.decision.DecisionMaking
import com.google.mlkit.genai.decision.DecisionRequest
import com.google.mlkit.genai.decision.DecisionResponse
import com.google.mlkit.genai.decision.ScoreQuestion
import com.google.mlkit.genai.decision.TextPart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

/**
 * The experiment runner of the spike.
 *
 * Everything it does is observable from outside: the results are written as JSON
 * into the app's private files directory and mirrored into logcat under the tag
 * `MLKitDecisionSpike`. No user data of the application is involved — the
 * corpus is synthetic and lives in the app itself.
 */
class Spike(private val context: Context) {
    private val client by lazy { DecisionMaking.getClient() }

    suspend fun run(phase: String): JSONObject {
        val out = JSONObject()
        out.put("phase", phase)
        out.put("device", deviceInfo())
        out.put("startedAt", System.currentTimeMillis())
        when (phase) {
            "background" -> {
                out.put("backgroundProbe", backgroundProbe())
            }

            else -> {
                out.put("status", statusProbe())
                out.put("download", downloadProbe())
                out.put("warmup", warmupProbe())
                out.put("corpus", corpusRun())
                out.put("probes", failureProbes())
                out.put("multiQuestion", multiQuestionProbe())
            }
        }
        out.put("finishedAt", System.currentTimeMillis())
        return out
    }

    // ---------------------------------------------------------------- device

    private fun deviceInfo(): JSONObject {
        val pm = context.packageManager
        val gmsVersion =
            runCatching { pm.getPackageInfo("com.google.android.gms", 0).versionName }
                .getOrNull() ?: "absent"
        // The AAR declares `<queries><package android:name="com.google.android.aicore"/>`:
        // the on-device runtime lives in its own package, and its presence is the
        // cheapest signal of device support that does not need the API itself.
        val aicorePresent = runCatching { pm.getPackageInfo("com.google.android.aicore", 0) }.isSuccess
        return JSONObject().apply {
            put("manufacturer", Build.MANUFACTURER)
            put("model", Build.MODEL)
            put("device", Build.DEVICE)
            put("androidRelease", Build.VERSION.RELEASE)
            put("sdkInt", Build.VERSION.SDK_INT)
            put("fingerprint", Build.FINGERPRINT)
            put("gmsVersion", gmsVersion)
            put("aicorePackagePresent", aicorePresent)
            put("supportedAbis", Build.SUPPORTED_ABIS.joinToString(","))
        }
    }

    // ---------------------------------------------------------------- status

    private suspend fun statusProbe(): JSONObject {
        val started = SystemClock.elapsedRealtime()
        return try {
            val code = client.checkStatus()
            JSONObject().apply {
                put("code", code)
                put("name", statusName(code))
                put("latencyMs", SystemClock.elapsedRealtime() - started)
            }
        } catch (e: Throwable) {
            errorJson("checkStatus", e, SystemClock.elapsedRealtime() - started)
        }
    }

    private fun statusName(code: Int): String =
        when (code) {
            FeatureStatus.UNAVAILABLE -> "UNAVAILABLE"
            FeatureStatus.DOWNLOADABLE -> "DOWNLOADABLE"
            FeatureStatus.DOWNLOADING -> "DOWNLOADING"
            FeatureStatus.AVAILABLE -> "AVAILABLE"
            else -> "UNKNOWN($code)"
        }

    // -------------------------------------------------------------- download

    private suspend fun downloadProbe(): JSONObject {
        val events = JSONArray()
        val started = SystemClock.elapsedRealtime()
        return try {
            client.download().collect { status ->
                events.put(
                    JSONObject().apply {
                        put("atMs", SystemClock.elapsedRealtime() - started)
                        put("status", status.javaClass.simpleName)
                        put("detail", status.toString())
                    },
                )
            }
            JSONObject().apply {
                put("events", events)
                put("durationMs", SystemClock.elapsedRealtime() - started)
                put("outcome", "completed")
            }
        } catch (e: Throwable) {
            JSONObject().apply {
                put("events", events)
                put("durationMs", SystemClock.elapsedRealtime() - started)
                put("outcome", "failed")
                put("error", errorJson("download", e, 0))
            }
        }
    }

    private suspend fun warmupProbe(): JSONObject {
        val started = SystemClock.elapsedRealtime()
        return try {
            client.warmup()
            JSONObject().apply {
                put("latencyMs", SystemClock.elapsedRealtime() - started)
                put("outcome", "ok")
            }
        } catch (e: Throwable) {
            errorJson("warmup", e, SystemClock.elapsedRealtime() - started)
        }
    }

    // ---------------------------------------------------------------- corpus

    private suspend fun corpusRun(): JSONObject {
        val runs = JSONArray()
        val batteryBefore = batteryCounter()
        val pssBefore = appHeapKb()
        var firstLatency = -1L
        val latencies = mutableListOf<Long>()

        for (item in CORPUS) {
            // Design A — one Choice question with mutually exclusive labels.
            val choiceQuestion =
                ChoiceQuestion(
                    id = "category",
                    question = "К какой категории относится эта запись?",
                    options = CATEGORY_LABELS.map { label -> ChoiceQuestion.Option(label, "Категория «$label»") },
                )
            val choiceStarted = SystemClock.elapsedRealtime()
            val choiceLatency = runQuestion(item, "choice", choiceQuestion, runs, choiceStarted)

            // Design B — a Boolean question: one yes/no decision with a threshold.
            val booleanQuestion =
                BooleanQuestion(
                    id = "isTask",
                    question = "Требует ли эта запись действия, которое нужно выполнить?",
                    trueDescription = "Да, это задача, которую нужно выполнить",
                    falseDescription = "Нет, это заметка или намерение",
                )
            val booleanStarted = SystemClock.elapsedRealtime()
            runQuestion(item, "boolean", booleanQuestion, runs, booleanStarted)

            // Design C — an ordinal Score question with four levels.
            val scoreQuestion =
                ScoreQuestion(
                    id = "priority",
                    question = "Насколько срочна эта запись?",
                    levels = PRIORITY_LEVELS.map { level -> ScoreQuestion.Level(level) },
                )
            val scoreStarted = SystemClock.elapsedRealtime()
            runQuestion(item, "score", scoreQuestion, runs, scoreStarted)

            if (firstLatency < 0) firstLatency = choiceLatency
            latencies.add(choiceLatency)
        }

        val batteryAfter = batteryCounter()
        return JSONObject().apply {
            put("runs", runs)
            put("coldChoiceLatencyMs", firstLatency)
            put("warmChoiceLatencyAvgMs", if (latencies.isEmpty()) -1 else latencies.average().toLong())
            put("warmChoiceLatencyP50Ms", percentile(latencies, 50))
            put("warmChoiceLatencyP95Ms", percentile(latencies, 95))
            put("batteryChargeCounterBefore", batteryBefore)
            put("batteryChargeCounterAfter", batteryAfter)
            put("appHeapKbBefore", pssBefore)
            put("appHeapKbAfter", appHeapKb())
            put("scoring", scoring(runs))
        }
    }

    private suspend fun runQuestion(
        item: CorpusItem,
        design: String,
        question: Any,
        runs: JSONArray,
        started: Long,
    ): Long {
        val latency = SystemClock.elapsedRealtime() - started
        val record =
            JSONObject().apply {
                put("itemId", item.id)
                put("design", design)
                put("text", item.text)
                put("latencyMs", latency)
                put("expectedCategory", item.expectedCategory)
                put("expectedPriority", item.expectedPriority)
                put("expectedIsTask", item.expectedIsTask)
            }
        try {
            when (question) {
                is ChoiceQuestion -> {
                    val result = client.decide(item.text, question)
                    record.put("value", result.selectedLabel)
                    record.put("confidence", result.confidence.toDouble())
                    record.put("probabilities", JSONObject(result.probabilities))
                    record.put("correct", result.selectedLabel == item.expectedCategory)
                }

                is BooleanQuestion -> {
                    val result = client.decide(item.text, question)
                    record.put("value", result.value)
                    record.put("confidence", result.confidence.toDouble())
                    record.put("probabilityTrue", result.probabilityTrue.toDouble())
                    record.put("correct", result.value == item.expectedIsTask)
                }

                is ScoreQuestion -> {
                    val result = client.decide(item.text, question)
                    record.put("value", result.mostLikelyLevel)
                    record.put("score", result.score.toDouble())
                    record.put("confidence", result.confidence.toDouble())
                    record.put("probabilities", JSONArray(result.probabilities.map { it.toDouble() }))
                    record.put("correct", result.mostLikelyLevel == item.expectedPriority)
                }
            }
        } catch (e: Throwable) {
            record.put("error", errorJson(design, e, latency))
        }
        runs.put(record)
        return latency
    }

    /** Accuracy and confidence calibration per design. */
    private fun scoring(runs: JSONArray): JSONObject {
        val byDesign = mutableMapOf<String, MutableList<JSONObject>>()
        for (i in 0 until runs.length()) {
            val run = runs.getJSONObject(i)
            byDesign.getOrPut(run.getString("design")) { mutableListOf() }.add(run)
        }
        val out = JSONObject()
        for ((design, records) in byDesign) {
            val scored = records.filter { it.has("correct") }
            val accuracy =
                if (scored.isEmpty()) -1.0 else scored.count { it.getBoolean("correct") }.toDouble() / scored.size
            val confidences = scored.mapNotNull { if (it.has("confidence")) it.getDouble("confidence") else null }
            val correctFlags = scored.map { it.getBoolean("correct") }
            out.put(
                design,
                JSONObject().apply {
                    put("answered", scored.size)
                    put("failed", records.size - scored.size)
                    put("accuracy", accuracy)
                    put("meanConfidence", if (confidences.isEmpty()) -1.0 else confidences.average())
                    put("expectedCalibrationError", expectedCalibrationError(confidences, correctFlags))
                    put(
                        "decisiveRate",
                        if (confidences.isEmpty()) {
                            -1.0
                        } else {
                            confidences.count { it >= 0.8 }.toDouble() / confidences.size
                        },
                    )
                },
            )
        }
        return out
    }

    /** Expected calibration error over five confidence buckets. */
    private fun expectedCalibrationError(
        confidences: List<Double>,
        correct: List<Boolean>,
    ): Double {
        if (confidences.isEmpty()) return -1.0
        val buckets = 5
        var error = 0.0
        for (bucket in 0 until buckets) {
            val low = bucket.toDouble() / buckets
            val high = (bucket + 1).toDouble() / buckets
            val inBucket =
                confidences.indices.filter {
                    confidences[it] >= low &&
                        (if (bucket == buckets - 1) confidences[it] <= high else confidences[it] < high)
                }
            if (inBucket.isEmpty()) continue
            val meanConfidence = inBucket.map { confidences[it] }.average()
            val accuracy = inBucket.map { correct[it] }.count { it }.toDouble() / inBucket.size
            error += (inBucket.size.toDouble() / confidences.size) * abs(meanConfidence - accuracy)
        }
        return error
    }

    // --------------------------------------------------------------- probes

    /** The documented failure modes, provoked rather than quoted. */
    private suspend fun failureProbes(): JSONArray {
        val probes = JSONArray()
        val choice =
            ChoiceQuestion(
                id = "p",
                question = "К какой категории относится эта запись?",
                options = CATEGORY_LABELS.map { ChoiceQuestion.Option(it, it) },
            )

        // Oversized input.
        probes.put(probe("oversized") { client.decide("молоко ".repeat(50_000), choice) })
        // Too small input.
        probes.put(probe("empty") { client.decide("", choice) })
        // Cancellation of an in-flight request.
        probes.put(
            probe("cancelled") {
                val scope = CoroutineScope(Dispatchers.Main)
                val deferred =
                    scope.async {
                        client.decide("Скинуть отчёт по продажам до пятницы", choice)
                    }
                delay(30)
                deferred.cancel()
                deferred.await()
            },
        )
        // Two concurrent requests — the "busy" case.
        probes.put(
            probe("concurrent") {
                val scope = CoroutineScope(Dispatchers.Main)
                val a = scope.async { runCatching { client.decide("Подготовить презентацию для конференции", choice) } }
                val b = scope.async { runCatching { client.decide("Купить молоко и хлеб", choice) } }
                listOf(a.await(), b.await())
            },
        )
        return probes
    }

    private suspend fun probe(
        name: String,
        block: suspend () -> Any?,
    ): JSONObject {
        val started = SystemClock.elapsedRealtime()
        return try {
            val value = block()
            JSONObject().apply {
                put("probe", name)
                put("latencyMs", SystemClock.elapsedRealtime() - started)
                put("outcome", "completed")
                put("value", value?.toString() ?: "null")
            }
        } catch (e: CancellationException) {
            JSONObject().apply {
                put("probe", name)
                put("latencyMs", SystemClock.elapsedRealtime() - started)
                put("outcome", "cancelled")
                put("error", errorJson(name, e, SystemClock.elapsedRealtime() - started))
            }
        } catch (e: Throwable) {
            JSONObject().apply {
                put("probe", name)
                put("latencyMs", SystemClock.elapsedRealtime() - started)
                put("outcome", "failed")
                put("error", errorJson(name, e, SystemClock.elapsedRealtime() - started))
            }
        }
    }

    /** Several questions in one request — the multi-question shape of the API. */
    private suspend fun multiQuestionProbe(): JSONObject {
        val text = CORPUS.first().text
        val request =
            DecisionRequest(
                Content(listOf(TextPart(text))),
                listOf(
                    ChoiceQuestion(
                        "category",
                        "К какой категории относится эта запись?",
                        CATEGORY_LABELS.map { ChoiceQuestion.Option(it, it) },
                    ),
                    BooleanQuestion("isTask", "Требует ли эта запись действия?", "Да", "Нет"),
                    ScoreQuestion(
                        "priority",
                        "Насколько срочна эта запись?",
                        PRIORITY_LEVELS.map { ScoreQuestion.Level(it) },
                    ),
                ),
            )
        val started = SystemClock.elapsedRealtime()
        return try {
            val response: DecisionResponse = client.decide(request)
            val results = JSONArray()
            for (result in response.results) {
                results.put(
                    JSONObject().apply {
                        put("questionId", result.questionId)
                        put("confidence", result.confidence.toDouble())
                    },
                )
            }
            JSONObject().apply {
                put("latencyMs", SystemClock.elapsedRealtime() - started)
                put("results", results)
                put("choiceLabel", response.choiceResult("category")?.selectedLabel ?: "null")
                put("booleanValue", response.booleanResult("isTask")?.value ?: false)
                put("scoreLevel", response.scoreResult("priority")?.mostLikelyLevel ?: -1)
            }
        } catch (e: Throwable) {
            errorJson("multiQuestion", e, SystemClock.elapsedRealtime() - started)
        }
    }

    /**
     * The foreground-only restriction, demonstrated: the harness sends the app to
     * the background (`adb shell input keyevent KEYCODE_HOME`) and the request is
     * issued afterwards.
     */
    private suspend fun backgroundProbe(): JSONObject {
        delay(3_000)
        val choice =
            ChoiceQuestion(
                id = "p",
                question = "К какой категории относится эта запись?",
                options = CATEGORY_LABELS.map { ChoiceQuestion.Option(it, it) },
            )
        val started = SystemClock.elapsedRealtime()
        return try {
            client.decide("Подготовить презентацию для конференции", choice)
            JSONObject().apply {
                put("latencyMs", SystemClock.elapsedRealtime() - started)
                put("outcome", "completed")
            }
        } catch (e: Throwable) {
            errorJson("background", e, SystemClock.elapsedRealtime() - started)
        }
    }

    // ------------------------------------------------------------- helpers

    private fun errorJson(
        where: String,
        e: Throwable,
        latencyMs: Long,
    ): JSONObject {
        val code = (e as? GenAiException)?.errorCode ?: -999
        return JSONObject().apply {
            put("where", where)
            put("latencyMs", latencyMs)
            put("exception", e.javaClass.name)
            put("message", e.message ?: "")
            put("errorCode", code)
            put("errorName", errorName(code))
            if (e is GenAiException) {
                put("aiCoreErrorCode", e.aiCoreErrorCode)
                put("aiCoreErrorType", e.aiCoreErrorType)
                put("retryDelaySeconds", e.retryDelay?.seconds ?: -1)
            }
        }
    }

    private fun errorName(code: Int): String =
        when (code) {
            GenAiException.ErrorCode.UNKNOWN -> "UNKNOWN"
            GenAiException.ErrorCode.REQUEST_PROCESSING_ERROR -> "REQUEST_PROCESSING_ERROR"
            GenAiException.ErrorCode.CANCELLED -> "CANCELLED"
            GenAiException.ErrorCode.NOT_AVAILABLE -> "NOT_AVAILABLE"
            GenAiException.ErrorCode.BUSY -> "BUSY"
            GenAiException.ErrorCode.RESPONSE_PROCESSING_ERROR -> "RESPONSE_PROCESSING_ERROR"
            GenAiException.ErrorCode.REQUEST_TOO_LARGE -> "REQUEST_TOO_LARGE"
            GenAiException.ErrorCode.REQUEST_TOO_SMALL -> "REQUEST_TOO_SMALL"
            GenAiException.ErrorCode.RESPONSE_GENERATION_ERROR -> "RESPONSE_GENERATION_ERROR"
            GenAiException.ErrorCode.NOT_SUPPORTED -> "NOT_SUPPORTED"
            GenAiException.ErrorCode.PER_APP_BATTERY_USE_QUOTA_EXCEEDED -> "PER_APP_BATTERY_USE_QUOTA_EXCEEDED"
            GenAiException.ErrorCode.BACKGROUND_USE_BLOCKED -> "BACKGROUND_USE_BLOCKED"
            GenAiException.ErrorCode.NOT_ENOUGH_DISK_SPACE -> "NOT_ENOUGH_DISK_SPACE"
            GenAiException.ErrorCode.NEEDS_SYSTEM_UPDATE -> "NEEDS_SYSTEM_UPDATE"
            GenAiException.ErrorCode.AICORE_INCOMPATIBLE -> "AICORE_INCOMPATIBLE"
            GenAiException.ErrorCode.INVALID_INPUT_IMAGE -> "INVALID_INPUT_IMAGE"
            GenAiException.ErrorCode.CACHE_PROCESSING_ERROR -> "CACHE_PROCESSING_ERROR"
            GenAiException.ErrorCode.STRUCTURED_OUTPUT_REQUEST_ERROR -> "STRUCTURED_OUTPUT_REQUEST_ERROR"
            GenAiException.ErrorCode.STRUCTURED_OUTPUT_RESPONSE_ERROR -> "STRUCTURED_OUTPUT_RESPONSE_ERROR"
            GenAiException.ErrorCode.STRUCTURED_OUTPUT_MAX_TOKENS_ERROR -> "STRUCTURED_OUTPUT_MAX_TOKENS_ERROR"
            GenAiException.ErrorCode.AUDIO_BUFFER_OVERFLOW -> "AUDIO_BUFFER_OVERFLOW"
            GenAiException.ErrorCode.MAX_TURNS_EXCEEDED -> "MAX_TURNS_EXCEEDED"
            else -> "NOT_A_GENAI_ERROR"
        }

    private fun batteryCounter(): Long {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager ?: return -1
        return runCatching { bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER).toLong() }
            .getOrDefault(-1)
    }

    /** The app's own heap use — the part of memory the model runtime grows. */
    private fun appHeapKb(): Long {
        val runtime = Runtime.getRuntime()
        return (runtime.totalMemory() - runtime.freeMemory()) / 1024
    }

    private fun percentile(
        values: List<Long>,
        p: Int,
    ): Long {
        if (values.isEmpty()) return -1
        val sorted = values.sorted()
        val index = ((p / 100.0) * (sorted.size - 1)).toInt().coerceIn(0, sorted.size - 1)
        return sorted[index]
    }

    companion object {
        /** Where the harness writes its results; the shell harness pulls this file. */
        fun resultsFile(context: Context): File = File(context.filesDir, "spike-results.json")
    }
}
