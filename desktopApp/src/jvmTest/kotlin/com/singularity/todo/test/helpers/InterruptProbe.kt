package com.singularity.todo.test.helpers

/**
 * What the harness saw of the interrupt flag on its way out.
 *
 * The flag is the reason this probe exists: a flag set while the Compose
 * teardown runs makes the framework report its own InterruptedException — with
 * no message and no relation to the test — instead of the failure the test
 * raised. Nobody can see that from the outside: the failure that reaches JUnit
 * looks like a framework complaint.
 *
 * So the harness writes down the flag twice:
 *
 * - [flagAfterBundle] — right after the diagnostics were collected. It has to
 *   be off: the collection clears it when an artifact is interrupted, and the
 *   rest of the diagnostics have to be able to run.
 * - [flagAfterTeardown] — right after the Compose teardown. It has to be off
 *   for the same reason.
 *
 * The flag itself goes back on after the teardown, when the failure is on its
 * way to the caller.
 */
object InterruptProbe {
    /** The interrupt flag as the diagnostics left it. */
    @Volatile
    var flagAfterBundle: Boolean? = null

    /** The interrupt flag as the Compose teardown left it. */
    @Volatile
    var flagAfterTeardown: Boolean? = null

    /** Puts the observations back to nothing. */
    fun reset() {
        flagAfterBundle = null
        flagAfterTeardown = null
    }
}
