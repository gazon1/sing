package com.singularity.todo.core.work

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock

/**
 * The plan of the schedules: how they are named, when they fire, and which one a job is armed with.
 *
 * ## Why the arithmetic lives here
 *
 * A schedule is three things that are easy to mix up: a name, a deadline and a state. The
 * name says which registration a schedule is (a tag, and the id of the registration that
 * carries it); the deadline says when it fires and when the next generation fires; the
 * state says which schedule a job is *currently* armed with, so a chain that was replaced
 * while the job ran does not come back.
 *
 * They belong together — the deadline of a generation is part of the name of its successor —
 * and they do not belong to the scheduler: the scheduler asks the plan what to arm, and the
 * plan answers.
 *
 * ## The state is per process, and that is deliberate
 *
 * [rememberTag] and [isCurrentTag] answer a question about *this* process: did a schedule call
 * in this process replace the schedule the running job was armed with? A job that no schedule
 * call has named since the process started keeps its chain, so a scheduler that was handed a
 * ready-made chain (a restart, a test) does not disarm it.
 *
 * The armed schedule itself is *not* kept here: it is in the backend's tables, and it is the
 * backend's state, not this process's.
 *
 * ## The generation is the part that survives the process
 *
 * A *chain* is the sequence of one-shot registrations that keeps one schedule alive. Every
 * replacement of a schedule starts a new chain, and the chains are told apart by a
 * generation number that is part of the registration's own id — the one piece of durable,
 * queryable state the adapter owns.
 *
 * The generation is what makes a replacement crash-safe. The adapter remembers the current
 * schedule tag in memory, and that memory dies with the process: a process that died between
 * arming the new chain and cancelling the old one would come back with no memory of either,
 * and the old chain would look current. The generation does not die: it is in the id of every
 * registration of the chain, and the backend's own query answers with the ids. The chain
 * that is current is the one with the highest generation, and a chain that is not the
 * current one may not arm a successor — whatever any process remembers.
 */
internal class SchedulerPlan(private val clock: Clock, private val zone: TimeZone) {
    /**
     * The schedule tag every job is currently armed with, so a stale chain cannot re-arm.
     *
     * A **null** value is a job that is armed with nothing: it was cancelled. The
     * difference between an absent entry and a null entry is the difference between a
     * job this process never named and a job this process disarmed, and the two are not
     * the same answer to "may the successor arm itself".
     */
    private val armedTags = mutableMapOf<String, String?>()

    /**
     * The moment each job was disarmed, if it was.
     *
     * The disarm is what a cancellation does, and the *count* of the cancellations is
     * what tells a registration that was armed *before* the cancellation from one that
     * was armed after it. The tag above answers that question for a chain — a chain that
     * is not the current one does not run — but an immediate run is not a chain: it is
     * never replaced. What says that an immediate run is stale is the count it was
     * armed with, and that count travels in its payload.
     */
    private val cancelEpochs = mutableMapOf<String, Long>()

    /**
     * The tag of an on-demand registration.
     *
     * An on-demand run is not a chain: it is one registration that runs the job once
     * and is gone. It is therefore never part of a replacement — a schedule that
     * replaces another schedule leaves a pending immediate run alone.
     */
    val onDemandTag: String = ON_DEMAND_TAG

    /**
     * The id of a registration: the job, the schedule, the generation of the chain and the
     * generation that armed it.
     *
     * The *chain* generation is what tells the chains of a job apart; the *parent* is the due
     * of the registration that armed this one, and the first registration of a chain has
     * none. The parent is what makes the id of a successor stable across the attempts of its
     * parent: a retry arms the same successor under the same id, and the *keep* policy
     * leaves the armed timer alone instead of adding a second one.
     */
    fun registrationId(
        jobId: String,
        tag: String,
        generation: Long,
        parentDue: Long?,
    ): String = "$PREFIX$jobId@$tag@$generation@${parentDue?.toString() ?: FIRST_GENERATION}"

    /**
     * The schedule tag the registration [id] carries, or null if it is not one of ours.
     *
     * The id is `bg-<jobId>@<tag>@<generation>@<parent>`. The prefix of the job is removed
     * first, so a job id may itself contain the separator: what is left is the tag, the
     * generation and the parent, and the tag is the first of them.
     *
     * The backend's query answers with ids and states only — it does not carry the
     * tags — so the tag of a registration the backend holds is recovered from its id.
     * That is what lets a replacement cancel the chain it replaces and leave the
     * registrations it does not own alone.
     */
    fun tagOfRegistration(
        jobId: String,
        id: String,
    ): String? = segmentsOf(jobId, id)?.getOrNull(0)

    /**
     * The generation of the chain the registration [id] belongs to.
     *
     * Null when the id carries none — an id written before the generation was part of the
     * grammar. Such a registration is never the current chain: it cannot prove that it is,
     * and a chain that cannot prove it may not continue itself.
     */
    fun generationOfRegistration(
        jobId: String,
        id: String,
    ): Long? =
        segmentsOf(jobId, id)
            // The id of a build that predates the generation has one part less, and its
            // last part is the due of the registration that armed it — a number that must
            // not be read as a generation.
            ?.takeIf { it.size >= GENERATION_PARTS }
            ?.getOrNull(1)
            ?.toLongOrNull()

    /**
     * The parts of a registration id: the tag, the generation and the parent.
     *
     * The prefix of the job is removed first, so the parts are the adapter's own and a job
     * id that contains the separator does not shift them.
     */
    private fun segmentsOf(
        jobId: String,
        id: String,
    ): List<String>? {
        val prefix = "$PREFIX$jobId@"
        if (!id.startsWith(prefix)) return null
        val segments = id.removePrefix(prefix).split('@')
        if (segments.size < 2) return null
        return segments
    }

    /** The tag of a schedule: what identifies it across registrations. */
    fun tagOf(schedule: JobSchedule): String =
        when (schedule) {
            JobSchedule.OnDemand -> ON_DEMAND_TAG
            is JobSchedule.Periodic -> "p${schedule.interval.inWholeMilliseconds}"
            is JobSchedule.Daily -> "d${schedule.atHour}:${schedule.atMinute}"
            is JobSchedule.Weekly -> "w${schedule.dayOfWeek.ordinal}:${schedule.atHour}:${schedule.atMinute}"
        }

    /** Records the schedule a job is armed with, so a replaced chain cannot re-arm. */
    fun rememberTag(
        jobId: String,
        tag: String,
    ) {
        synchronized(armedTags) { armedTags[jobId] = tag }
    }

    /**
     * Disarms a job: it is armed with nothing, so no chain of it may arm itself.
     *
     * This is what a cancellation does, and it is deliberately not the same as
     * forgetting the job. A forgotten job is one this process never named — its chain
     * is armed and it continues. A disarmed job is one the user cancelled, and the
     * successor that the running worker is about to arm must not come back.
     *
     * The cancellation is also *counted*, so that an immediate run can tell whether it
     * was armed before the cancellation or after it. The count is what the registration
     * of an immediate run carries: a run that was armed when the count was *n* and a
     * count that is *n+1* means the user cancelled in between, and that run is work the
     * user cancelled. A run that was armed after the cancellation carries the new count
     * and is a new request — the explicit request of the port's `runNow`.
     *
     * A count and not a moment: two commands in the same millisecond are two commands,
     * and a clock cannot tell them apart.
     */
    fun disarm(jobId: String) {
        synchronized(armedTags) {
            armedTags[jobId] = null
            cancelEpochs[jobId] = (cancelEpochs[jobId] ?: 0L) + 1L
        }
    }

    /**
     * How often the job was cancelled in this process.
     *
     * The number is what the registration of an immediate run carries, so that the run
     * can be placed on the right side of the cancellation: a count that is *larger* than
     * the one the run was armed with means the cancellation came after it.
     */
    fun cancelEpoch(jobId: String): Long = synchronized(armedTags) { cancelEpochs[jobId] ?: 0L }

    /**
     * Whether [tag] is still the job's schedule.
     *
     * A job whose schedule was replaced while it ran must not re-arm the old chain, and a
     * job that was cancelled must not re-arm at all. A job that is not in the map is a job
     * that no schedule call has named since the process started — its chain is armed, and
     * it continues.
     */
    fun isCurrentTag(
        jobId: String,
        tag: String,
    ): Boolean =
        synchronized(armedTags) {
            if (!armedTags.containsKey(jobId)) {
                true
            } else {
                armedTags[jobId] == tag
            }
        }

    /**
     * The first firing of [schedule].
     *
     * A periodic schedule waits one interval before its first run, like the Android adapter:
     * a schedule that fired immediately would push a sync to the server at every app start.
     */
    fun firstDue(schedule: JobSchedule): Long =
        when (schedule) {
            JobSchedule.OnDemand -> nowMillis()
            is JobSchedule.Periodic -> nowMillis() + schedule.interval.inWholeMilliseconds.coerceAtLeast(1)
            is JobSchedule.Daily, is JobSchedule.Weekly -> nextBoundary(schedule, nowMillis())
        }

    /**
     * The firing of the generation after the one that fired at [firedDue].
     *
     * A periodic schedule keeps its phase: the successor is the next multiple of the interval
     * after the generation that just fired, and the periods that were missed while the
     * machine slept are skipped rather than replayed one after another. A wall-clock schedule
     * takes the next boundary after the one that fired, so a run that overran its boundary
     * does not fire again immediately.
     */
    fun nextDue(
        schedule: JobSchedule,
        firedDue: Long,
        now: Long,
    ): Long? =
        when (schedule) {
            JobSchedule.OnDemand -> {
                null
            }

            is JobSchedule.Periodic -> {
                val interval = schedule.interval.inWholeMilliseconds.coerceAtLeast(1)
                val anchor = maxOf(firedDue, now)
                val periods = (anchor - firedDue) / interval + 1
                firedDue + periods * interval
            }

            is JobSchedule.Daily, is JobSchedule.Weekly -> {
                nextBoundary(schedule, maxOf(firedDue, now))
            }
        }

    /** The next wall-clock boundary of [schedule] strictly after [after]. */
    fun nextBoundary(
        schedule: JobSchedule,
        after: Long,
    ): Long {
        val local =
            kotlin.time.Instant
                .fromEpochMilliseconds(after)
                .toLocalDateTime(zone)
        val next = JobScheduleMath.nextOccurrence(schedule, local) ?: return after
        return next.toInstant(zone).toEpochMilliseconds()
    }

    /** The current time in epoch millis, as the backend's deadlines are counted. */
    fun nowMillis(): Long = clock.now().toEpochMilliseconds()

    private companion object {
        /** The prefix of every registration id. */
        const val PREFIX = "bg-"

        /** The tag of an on-demand registration. */
        const val ON_DEMAND_TAG = "ondemand"

        /** What the first generation of a chain is identified by. */
        const val FIRST_GENERATION = "first"

        /** How many parts the id of a registration has: the tag, the generation and the parent. */
        const val GENERATION_PARTS = 3
    }
}
