package com.singularity.todo.test.helpers

/**
 * The retry policy of the harness, for a test that counts attempts.
 *
 * The policy belongs to the environment: CI runs a pull request with two
 * attempts and a push with one, so the same test counts a different number of
 * attempts on the two events. A test that counts the attempts of an
 * invocation — the attempt directories of a failure bundle, the bundles of a
 * failure — has to say which policy it is counting under, or it passes on a
 * push and fails on a pull request for a reason that has nothing to do with
 * the behaviour it is about.
 *
 * The property is restored afterwards, so the policy of the run is left as it
 * was found.
 */
fun <T> withRetryAttempts(
    attempts: Int,
    block: () -> T,
): T {
    val previous = System.getProperty(RETRY_ATTEMPTS_PROPERTY)
    System.setProperty(RETRY_ATTEMPTS_PROPERTY, attempts.toString())
    return try {
        block()
    } finally {
        if (previous == null) {
            System.clearProperty(RETRY_ATTEMPTS_PROPERTY)
        } else {
            System.setProperty(RETRY_ATTEMPTS_PROPERTY, previous)
        }
    }
}

/** The system property the harness reads its retry policy from. */
const val RETRY_ATTEMPTS_PROPERTY: String = "retry.maxAttempts"
