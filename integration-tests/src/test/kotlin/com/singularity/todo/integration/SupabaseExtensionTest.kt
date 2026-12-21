package com.singularity.todo.integration

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The lifecycle the extension owns.
 *
 * The extension is the one place that decides WHEN the environment exists:
 * it makes it before the first test of the class, it hands it to the tests
 * that ask for it, and it closes it when the class is over. A class that
 * forgets one of the three leaves a container running for the rest of the
 * suite — which is exactly the kind of defect a lifecycle test is for.
 *
 * The class asks for no database: the lifecycle is what is under test, and a
 * container would only make the test slower and give it a second subject.
 *
 * The annotation is on the NESTED class, because the nested class is the one
 * whose lifecycle the extension owns; the outer class is the witness that the
 * close happened — a nested class is over before the class that holds it is,
 * so the outer class sees a closed environment and the extension's own close
 * is what closed it.
 */
@Tag("slow")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SupabaseExtensionTest {
    /** The environments the tests of the nested class received. */
    private val delivered = mutableListOf<SupabaseEnvironment>()

    @Test
    fun `the annotation is what registers the extension`() {
        val registered =
            SupabaseIntegrationTest::class.java
                .getAnnotation(ExtendWith::class.java)
                ?.value
                ?.map { it.java }
                .orEmpty()
        assertTrue(
            registered.contains(SupabaseExtension::class.java),
            "the annotation does not register the extension — a class that carries it would " +
                "have no environment at all",
        )
    }

    @Nested
    @SupabaseIntegrationTest(withDatabase = false, applyChain = false)
    inner class TheEnvironmentIsDelivered {
        @Test
        fun `the environment reaches the test as a parameter`(environment: SupabaseEnvironment) {
            delivered.add(environment)
            assertFalse(environment.isClosed, "the environment is closed before the tests ran")
        }

        @Test
        fun `every test of the class receives the same environment`(environment: SupabaseEnvironment) {
            delivered.add(environment)
        }
    }

    @AfterAll
    fun `the environment is closed when the class is over`() {
        val environments = delivered.distinct()
        assertTrue(
            environments.isNotEmpty(),
            "the nested class ran no test that took an environment",
        )
        assertEquals(
            1,
            environments.size,
            "the tests of the class received different environments — the extension made one per test",
        )
        assertTrue(
            environments.single().isClosed,
            "the environment outlived the class — the container it started would outlive the suite too",
        )
    }
}
