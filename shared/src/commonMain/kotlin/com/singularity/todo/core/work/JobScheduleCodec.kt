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
    /**
     * The generation of the chain this registration belongs to.
     *
     * A chain is a sequence of one-shot registrations that keep one schedule alive. Every
     * replacement of a schedule starts a **new** chain, and the generation is what tells
     * the chains apart — durably, in the registration's own id, so that a process which
     * died halfway through a replacement can still tell which chain is the current one.
     *
     * The generation is not decoration: it is what stops a chain that was replaced from
     * arming its own successor after the fact. A chain may only arm a successor while it
     * is still the newest chain of its job.
     *
     * Zero is the generation of a registration that carries none: an immediate run, and any
     * payload written before the generation was part of the grammar. Such a registration is
     * never a chain, and it never arms anything.
     */
    val generation: Long = 0,
)

/**
 * Encodes a [JobSchedulePayload] into the string the registration carries.
 *
 * The grammar is [JobScheduleCodec]'s, followed by `|`, the boundary and `|`, the
 * generation. The schedule part contains `:` and never a `|`, so the string splits into at
 * most three parts.
 *
 * A payload written before the generation was part of the grammar has two parts and decodes
 * to the generation zero — a registration that is not a chain and arms nothing. That is the
 * safe reading of an old payload: the chain it belonged to was replaced, and a chain that
 * cannot prove it is the current one may not continue itself.
 */
object JobSchedulePayloadCodec {
    private const val SEPARATOR = '|'

    /** The number of parts a payload has: the schedule, the boundary and the generation. */
    private const val PARTS = 3

    fun encode(payload: JobSchedulePayload): String =
        JobScheduleCodec.encode(payload.schedule) +
            SEPARATOR +
            payload.boundaryEpochMillis?.toString().orEmpty() +
            SEPARATOR +
            payload.generation.toString()

    /**
     * Decodes a payload. Never throws: an unreadable payload is an [JobSchedule.OnDemand]
     * with no boundary, which runs the job once and arms nothing.
     */
    fun decode(encoded: String): JobSchedulePayload {
        val parts = encoded.split(SEPARATOR, limit = PARTS)
        return JobSchedulePayload(
            schedule = JobScheduleCodec.decode(parts[0]),
            boundaryEpochMillis = parts.getOrNull(1)?.toLongOrNull(),
            generation = parts.getOrNull(2)?.toLongOrNull() ?: 0,
        )
    }
}
