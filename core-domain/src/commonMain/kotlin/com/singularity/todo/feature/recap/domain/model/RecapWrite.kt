package com.singularity.todo.feature.recap.domain.model

/**
 * What a write of a recap did.
 *
 * The recap of a closed period is written once: the first write is the record,
 * and a write that comes second does not rewrite it. The second writer is not in
 * error either — it is told that the period already has its recap, and it is
 * given the one that is there.
 *
 * The two outcomes are told apart because the caller counts what it wrote: a
 * catch-up that lost a race has not written the period, somebody else has.
 */
sealed interface RecapWrite {
    /** The recap was written by this operation. */
    data class Written(val recap: Recap) : RecapWrite

    /** The period already had a recap; it was kept, and it is the one returned. */
    data class Existing(val recap: Recap) : RecapWrite
}
