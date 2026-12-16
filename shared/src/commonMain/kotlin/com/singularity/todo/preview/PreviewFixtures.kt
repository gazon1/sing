@file:Suppress("MemberVisibilityCanBePrivate")

package com.singularity.todo.preview

import com.singularity.todo.core.ids.UserId
import kotlinx.datetime.LocalDate
import kotlin.time.Instant

/**
 * The values the previews of every feature resolve "now" from.
 *
 * These span the features — a clock, a day and an owner are not one feature's
 * business — so they live in the module-level preview package. The builders
 * that name a feature's own domain types live with that feature, next to the
 * previews that draw them.
 *
 * All [Instant] values use the same "now" timestamp, so previews are
 * consistent within a single render pass.
 */
internal object PreviewFixtures {
    /**
     * The instant previews resolve "now" from.
     *
     * Uses epoch-0 so we don't depend on Clock.System (unavailable in some KMP targets).
     */
    val now: Instant = Instant.fromEpochMilliseconds(0)

    /** The day the previews call "today". */
    val today: LocalDate = LocalDate(2026, 9, 6)

    /** The owner the previewed rows belong to. */
    val userId: UserId = UserId.anonymous
}
