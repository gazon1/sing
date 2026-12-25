package com.singularity.todo.core.work

/**
 * Encodes a [JobSchedule] into the string carried in WorkManager input data.
 *
 * WorkManager input data is primitive types only, so this is a small tag plus a
 * few integers. Deliberately hand-rolled and total: an unrecognised string
 * decodes to [JobSchedule.OnDemand] rather than throwing, because a decode
 * failure inside a worker is a crash loop with no route out.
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
