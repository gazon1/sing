package com.singularity.todo.core.work

/**
 * Encodes a [JobSchedule] into the string a background work registration carries.
 *
 * ## Why this lives in common code
 *
 * Two platforms encode a schedule into a payload that travels with the work:
 * Android puts it in WorkManager's input data, the desktop backend puts it in the
 * scheduler's own payload column. Both encodings have to mean the same thing, and a
 * second copy of the grammar would be a second answer to "what does this string mean".
 * So the codec lives here, and the platforms carry its output.
 *
 * ## Deliberately hand-rolled and total
 *
 * WorkManager input data is primitive types only, and the desktop backend's payload is a
 * plain string; a JSON envelope would be a dependency and a parser for four integers.
 * An unrecognised string decodes to [JobSchedule.OnDemand] rather than throwing, because
 * a decode failure inside a worker is a crash loop with no route out.
 */
object JobScheduleCodec {
    fun encode(schedule: JobSchedule): String =
        when (schedule) {
            JobSchedule.OnDemand -> {
                "ondemand"
            }

            is JobSchedule.Periodic -> {
                "periodic:${schedule.interval.inWholeMilliseconds}"
            }

            is JobSchedule.Daily -> {
                "daily:${schedule.atHour}:${schedule.atMinute}"
            }

            is JobSchedule.Weekly -> {
                "weekly:${schedule.dayOfWeek.ordinal}:${schedule.atHour}:${schedule.atMinute}"
            }
        }

    fun decode(encoded: String): JobSchedule {
        val parts = encoded.split(':')
        return when (parts.firstOrNull()) {
            "daily" -> {
                parts.getOrNull(1)?.toIntOrNull()?.let { hour ->
                    JobSchedule.Daily(hour, parts.getOrNull(2)?.toIntOrNull() ?: 0)
                } ?: JobSchedule.OnDemand
            }

            "weekly" -> {
                val ordinal = parts.getOrNull(1)?.toIntOrNull()
                val hour = parts.getOrNull(2)?.toIntOrNull()
                val minute = parts.getOrNull(3)?.toIntOrNull()
                val day =
                    kotlinx.datetime.DayOfWeek.entries
                        .getOrNull(ordinal ?: -1)
                if (day != null && hour != null && minute != null) {
                    JobSchedule.Weekly(day, hour, minute)
                } else {
                    JobSchedule.OnDemand
                }
            }

            "periodic" -> {
                parts
                    .getOrNull(1)
                    ?.toLongOrNull()
                    ?.let { JobSchedule.Periodic(kotlin.time.Duration.parse("${it}ms")) }
                    ?: JobSchedule.OnDemand
            }

            else -> {
                JobSchedule.OnDemand
            }
        }
    }
}

/**
 * What a background work registration carries: the schedule it was armed with, and the
 * wall-clock boundary it fires on.
 *
 * ## Why the boundary travels with the schedule
 *
 * A wall-clock schedule is realised as a one-shot that arms its own successor. The
 * successor is the *next* boundary after the one that just fired — not the next boundary
 * after the moment the work happened to finish, and not the next boundary after the
 * moment the work was armed.
 *
 * The difference matters in two directions:
 *
 * - a run that starts on time and overruns its boundary must not re-fire immediately: the
 *   boundary that just fired is the anchor, so the successor is the day after it;
 * - a run that was triggered early (a push, say) must not consume the boundary it was
 *   armed for: the anchor is still the armed boundary, so the successor is the day after
 *   *that*, and the armed boundary still comes.
 *
 * So the payload names the boundary, and the boundary is what the successor is derived
 * from. A schedule alone cannot answer that question — two runs of the same daily
 * schedule have different successors.
 */
data class JobSchedulePayload(
    val schedule: JobSchedule,
    /** The epoch millis of the boundary this registration fires on, if it has one. */
    val boundaryEpochMillis: Long? = null,
)

/**
 * Encodes a [JobSchedulePayload] into the string the registration carries.
 *
 * The grammar is [JobScheduleCodec]'s, followed by `|` and the boundary. The separator is
 * read from the *end* of the string, because the schedule part contains `:` and the
 * boundary may not be there at all — a periodic registration has no boundary.
 */
object JobSchedulePayloadCodec {
    private const val SEPARATOR = '|'

    fun encode(payload: JobSchedulePayload): String =
        JobScheduleCodec.encode(payload.schedule) +
            SEPARATOR +
            payload.boundaryEpochMillis?.toString().orEmpty()

    /**
     * Decodes a payload. Never throws: an unreadable payload is an [JobSchedule.OnDemand]
     * with no boundary, which runs the job once and arms nothing.
     */
    fun decode(encoded: String): JobSchedulePayload {
        val separator = encoded.lastIndexOf(SEPARATOR)
        if (separator < 0) {
            return JobSchedulePayload(JobScheduleCodec.decode(encoded), null)
        }
        return JobSchedulePayload(
            schedule = JobScheduleCodec.decode(encoded.substring(0, separator)),
            boundaryEpochMillis = encoded.substring(separator + 1).toLongOrNull(),
        )
    }
}
