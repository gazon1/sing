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
 * ## Deliberately hand-rolled
 *
 * WorkManager input data is primitive types only, and the desktop backend's payload is a
 * plain string; a JSON envelope would be a dependency and a parser for four integers.
 *
 * ## Two readings, because there are two sources
 *
 * The Android adapter reads a string the scheduler wrote in the same process, and it
 * reads it leniently: an unreadable string must not take the worker down, because a
 * crash inside a worker is a crash loop with no route out.
 *
 * The desktop reads *persisted* state — a payload that was written days ago, by a build
 * that may have been a different one — and there damage has to be visible. A schedule
 * that was read wrongly is a schedule that runs at a time nobody asked for, so the
 * desktop reads it strictly and treats what it cannot read as what it is: damage.
 */
object JobScheduleCodec {
    fun encode(schedule: JobSchedule): String =
        when (schedule) {
            JobSchedule.OnDemand -> {
                ON_DEMAND
            }

            is JobSchedule.Periodic -> {
                "$PERIODIC:${schedule.interval.inWholeMilliseconds}"
            }

            is JobSchedule.Daily -> {
                "$DAILY:${schedule.atHour}:${schedule.atMinute}"
            }

            is JobSchedule.Weekly -> {
                "$WEEKLY:${schedule.dayOfWeek.ordinal}:${schedule.atHour}:${schedule.atMinute}"
            }
        }

    /**
     * Decodes a schedule, or null when [encoded] is not a schedule this codec wrote.
     *
     * The null is the point of it: a schedule that cannot be read must be *visible*,
     * because a schedule that was read wrongly is a schedule that runs at a time nobody
     * asked for. A wall-clock schedule whose hour is out of range, for instance, has no
     * next occurrence at all — read leniently it would fire again and again, right now.
     *
     * So the reading is strict: the tokens are the ones this codec writes, the numbers
     * are numbers, and the hours and minutes are hours and minutes.
     *
     * The count of the tokens is part of that strictness: a schedule has exactly as many
     * parts as its shape has fields — one for an on-demand run, two for an interval,
     * three for a day and four for a week. A string that carries more is a string this
     * codec did not write, and a persisted string this codec did not write is damage:
     * read leniently, `daily:3:30:unexpected` would be a day at half past three, and
     * whatever the extra part was meant to say would be lost.
     */
    fun decodeOrNull(encoded: String): JobSchedule? {
        val parts = encoded.split(':')
        return when (parts.firstOrNull()) {
            ON_DEMAND -> if (parts.size == ON_DEMAND_PARTS) JobSchedule.OnDemand else null
            DAILY -> daily(parts)
            WEEKLY -> weekly(parts)
            PERIODIC -> periodic(parts)
            else -> null
        }
    }

    /** The schedule of a day, or null when the numbers are not an hour and a minute. */
    private fun daily(parts: List<String>): JobSchedule? {
        val hour = parts.getOrNull(1)?.toIntOrNull()?.takeIf { it in HOURS } ?: return null
        val minute = parts.getOrNull(2)?.toIntOrNull()?.takeIf { it in MINUTES } ?: return null
        return if (parts.size == DAILY_PARTS) JobSchedule.Daily(hour, minute) else null
    }

    /** The schedule of a week, or null when the numbers are not a day, an hour and a minute. */
    private fun weekly(parts: List<String>): JobSchedule? {
        val day =
            parts.getOrNull(1)?.toIntOrNull()?.let {
                kotlinx.datetime.DayOfWeek.entries
                    .getOrNull(it)
            } ?: return null
        val hour = parts.getOrNull(2)?.toIntOrNull()?.takeIf { it in HOURS } ?: return null
        val minute = parts.getOrNull(3)?.toIntOrNull()?.takeIf { it in MINUTES } ?: return null
        return if (parts.size == WEEKLY_PARTS) JobSchedule.Weekly(day, hour, minute) else null
    }

    /** The schedule of an interval, or null when the interval is not a positive number. */
    private fun periodic(parts: List<String>): JobSchedule? {
        val millis = parts.getOrNull(1)?.toLongOrNull()
        return if (millis != null && millis > 0L && parts.size == PERIODIC_PARTS) {
            JobSchedule.Periodic(kotlin.time.Duration.parse("${millis}ms"))
        } else {
            null
        }
    }

    /**
     * Decodes a schedule, and reads anything unreadable as an [JobSchedule.OnDemand].
     *
     * The lenient reading is the one the Android adapter uses: there the string comes
     * from the scheduler that wrote it, in the same process, and an unreadable string
     * must not take the worker down — a crash inside a worker is a crash loop with no
     * route out of it.
     *
     * The desktop reads *persisted* state, where damage has to be visible, and reads it
     * with [decodeOrNull] instead.
     */
    fun decode(encoded: String): JobSchedule = decodeOrNull(encoded) ?: JobSchedule.OnDemand

    private const val ON_DEMAND = "ondemand"
    private const val PERIODIC = "periodic"
    private const val DAILY = "daily"
    private const val WEEKLY = "weekly"

    /** The parts a schedule of each shape has. A schedule with more is not that shape. */
    private const val ON_DEMAND_PARTS = 1

    private const val PERIODIC_PARTS = 2
    private const val DAILY_PARTS = 3
    private const val WEEKLY_PARTS = 4

    /** The hours of a wall-clock schedule. */
    private val HOURS = 0..23

    /** The minutes of a wall-clock schedule. */
    private val MINUTES = 0..59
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
     * Decodes a payload, or says why it cannot be decoded.
     *
     * Never throws, and never guesses: a payload that cannot be read is [Invalid], and
     * the caller decides what to do with a registration it cannot understand. The old
     * reading — an unreadable payload is an on-demand run without a boundary — is not
     * safe for persisted state, because a damaged registration would then run the job
     * outside the schedule it was armed for and would arm nothing to replace it: the
     * work would happen, and the schedule would be gone.
     *
     * A payload that *is* readable is [Valid], and it says what it is: a schedule, the
     * boundary it fires on and the generation of the chain it belongs to.
     */
    fun decode(encoded: String): DecodedJobSchedulePayload {
        val parts = encoded.split(SEPARATOR, limit = PARTS)
        val schedule =
            JobScheduleCodec.decodeOrNull(parts[0])
                ?: return DecodedJobSchedulePayload.Invalid("the schedule '${parts[0]}' is not one of ours")
        val rawBoundary = parts.getOrNull(1)
        val boundary = rawBoundary?.takeIf { it.isNotEmpty() }?.toLongOrNull()
        val rawGeneration = parts.getOrNull(2)
        val generation = rawGeneration?.toLongOrNull()?.takeIf { it >= 0L }
        val problem = problemOf(schedule, rawBoundary, boundary, rawGeneration, generation)
        return if (problem == null) {
            DecodedJobSchedulePayload.Valid(
                JobSchedulePayload(
                    schedule = schedule,
                    boundaryEpochMillis = boundary,
                    generation = generation ?: 0L,
                ),
            )
        } else {
            DecodedJobSchedulePayload.Invalid(problem)
        }
    }

    /**
     * The reason the payload cannot be read, or null when it can.
     *
     * The reasons are told apart, because they are different kinds of damage: a number
     * that is not a number is a damaged payload, and a chain registration without a
     * boundary is a registration that cannot continue itself.
     */
    private fun problemOf(
        schedule: JobSchedule,
        rawBoundary: String?,
        boundary: Long?,
        rawGeneration: String?,
        generation: Long?,
    ): String? =
        when {
            rawBoundary != null && rawBoundary.isNotEmpty() && boundary == null -> {
                "the boundary '$rawBoundary' is not a number"
            }

            rawGeneration != null && generation == null -> {
                "the generation '$rawGeneration' is not a generation"
            }

            schedule !is JobSchedule.OnDemand && boundary == null -> {
                "the registration of a '$schedule' carries no boundary"
            }

            else -> {
                null
            }
        }
}

/**
 * What a payload of a registration decodes to — or why it does not decode.
 *
 * The two cases are the two states a persisted string can be in, and the caller has to
 * treat them differently: [Valid] is a registration the worker understands, and
 * [Invalid] is one it must not run.
 */
sealed interface DecodedJobSchedulePayload {
    /** The payload was read. */
    data class Valid(val payload: JobSchedulePayload) : DecodedJobSchedulePayload

    /** The payload was damaged or is not one this codec wrote. */
    data class Invalid(val reason: String) : DecodedJobSchedulePayload
}
