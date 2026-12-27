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
     * The tag of an on-demand registration.
     *
     * An on-demand run is not a chain: it is one registration that runs the job once
     * and is gone. It is therefore never part of a replacement — a schedule that
     * replaces another schedule leaves a pending immediate run alone.
     */
    val onDemandTag: String = ON_DEMAND_TAG

    /**
     * The id of a registration: the job, the schedule and the generation that armed it.
     *
     * The generation is the due of the registration that armed this one, and the first
     * generation of a chain has none.
     */
    fun registrationId(
        jobId: String,
        tag: String,
        parentDue: Long?,
    ): String = "$PREFIX$jobId@$tag@${parentDue?.toString() ?: FIRST_GENERATION}"

    /**
     * The schedule tag the registration [id] carries, or null if it is not one of ours.
     *
     * The id is `bg-<jobId>@<tag>@<generation>`. The tag is read from the end,
     * because a job id may itself contain the separator: the generation is the last
     * segment and the tag is the one before it, whatever the job id looks like.
     *
     * The backend's query answers with ids and states only — it does not carry the
     * tags — so the tag of a registration the backend holds is recovered from its id.
     * That is what lets a replacement cancel the chain it replaces and leave the
     * registrations it does not own alone.
     */
    fun tagOfRegistration(
        jobId: String,
        id: String,
    ): String? {
        val prefix = "$PREFIX$jobId@"
        if (!id.startsWith(prefix)) return null
        val segments = id.removePrefix(prefix).split('@')
        if (segments.size < 2) return null
        return segments[segments.size - 2]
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
     */
    fun disarm(jobId: String) {
        synchronized(armedTags) { armedTags[jobId] = null }
    }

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
    }
}
