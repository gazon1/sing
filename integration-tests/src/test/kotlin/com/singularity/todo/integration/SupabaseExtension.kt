package com.singularity.todo.integration

import org.junit.jupiter.api.extension.AfterAllCallback
import org.junit.jupiter.api.extension.BeforeAllCallback
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.extension.ParameterContext
import org.junit.jupiter.api.extension.ParameterResolutionException
import org.junit.jupiter.api.extension.ParameterResolver
import java.lang.annotation.Inherited

/**
 * A test class that needs a Supabase database and the CLI that migrates it.
 *
 * The annotation says what the class needs, and the extension does it:
 *
 *   * the environment is made, the container is started and the chain is
 *     applied BEFORE the first test of the class runs;
 *   * the environment is closed AFTER the last one — whatever the tests
 *     did, and whatever they failed at;
 *   * a test that declares a [SupabaseEnvironment] parameter receives that
 *     environment, and never constructs one itself.
 *
 * The alternative — a field, a `@BeforeAll` and an `@AfterAll` in every
 * class — is the same three lines written six times, and the six copies are
 * the six places a lifecycle can go wrong: a class that forgets to stop its
 * container leaves it running for the rest of the suite.
 *
 * The tag is NOT here: the tag says how long a class takes, and the gate
 * that reads the tags reads the declaration of the class, not the
 * declaration of an annotation. A class therefore keeps its own `@Tag`.
 *
 * @property withDatabase whether the container is started at all. A test
 *   that only needs a work directory has no reason to talk to Docker.
 * @property applyChain whether the whole chain is applied before the first
 *   test. A test that applies a file itself needs a database WITHOUT the
 *   chain.
 * @property addPublicBucketColumn whether `storage.buckets` is given the
 *   `public` column the newer Supabase images carry. See
 *   [SupabaseEnvironment].
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@Inherited
@ExtendWith(SupabaseExtension::class)
annotation class SupabaseIntegrationTest(
    val withDatabase: Boolean = true,
    val applyChain: Boolean = true,
    val addPublicBucketColumn: Boolean = false,
)

/**
 * The lifecycle of a [SupabaseEnvironment], and its delivery to the tests.
 *
 * The extension owns the environment the way a test class owns a fixture it
 * creates itself, and it owns it in the ONE place where ownership is
 * decidable: the class it belongs to. The environment is closed even when
 * the class fails, and the failure of the close is reported rather than
 * swallowed.
 */
class SupabaseExtension :
    BeforeAllCallback,
    AfterAllCallback,
    ParameterResolver {
    override fun beforeAll(context: ExtensionContext) {
        val options =
            context.requiredTestClass.getAnnotation(SupabaseIntegrationTest::class.java)
                ?: error(
                    "${context.requiredTestClass.name} carries no @SupabaseIntegrationTest — " +
                        "the extension is registered by that annotation, and without it there is " +
                        "nothing to start",
                )

        val environment =
            SupabaseEnvironment(addPublicBucketColumn = options.addPublicBucketColumn)
        try {
            if (options.withDatabase) {
                environment.start()
            }
            if (options.applyChain) {
                environment.applyChain()
            }
        } catch (failure: Throwable) {
            // A class that could not start leaves nothing behind: the
            // container it did start is stopped, and the failure of the stop
            // is attached to the failure that caused it.
            runCatching { environment.close() }
                .exceptionOrNull()
                ?.let { failure.addSuppressed(it) }
            throw failure
        }

        // The store closes the environment when the class is over, so the
        // environment is closed even on a path that does not reach
        // `afterAll`. Closing twice is closing once — see
        // [SupabaseEnvironment.close].
        context.getStore(NAMESPACE).put(ENVIRONMENT, EnvironmentHolder(environment))
    }

    override fun afterAll(context: ExtensionContext) {
        val environment = environmentOf(context) ?: return
        val failure = runCatching { environment.close() }.exceptionOrNull() ?: return
        throw failure
    }

    override fun supportsParameter(
        parameterContext: ParameterContext,
        extensionContext: ExtensionContext,
    ): Boolean = parameterContext.parameter.type == SupabaseEnvironment::class.java

    override fun resolveParameter(
        parameterContext: ParameterContext,
        extensionContext: ExtensionContext,
    ): SupabaseEnvironment =
        environmentOf(extensionContext)
            ?: throw ParameterResolutionException(
                "no Supabase environment was made for this class — the extension that makes " +
                    "one did not run",
            )

    /** The environment of the class, if it has one. */
    private fun environmentOf(context: ExtensionContext): SupabaseEnvironment? =
        (context.getStore(NAMESPACE).get(ENVIRONMENT) as? EnvironmentHolder)?.held

    /**
     * The environment, as something the store can close.
     *
     * The store closes what it holds when the class is over, and this is the
     * holder that lets it: the environment itself is not a JUnit type, and
     * the store only closes the things that speak JUnit's language.
     */
    private class EnvironmentHolder(private val environment: SupabaseEnvironment) :
        ExtensionContext.Store.CloseableResource {
        /** The environment the holder keeps. */
        val held: SupabaseEnvironment
            get() = environment

        override fun close() {
            environment.close()
        }
    }

    private companion object {
        /** The namespace the environment is kept in. */
        val NAMESPACE: ExtensionContext.Namespace =
            ExtensionContext.Namespace.create(SupabaseExtension::class.java)

        /** The key the environment is kept under. */
        const val ENVIRONMENT = "environment"
    }
}
