package com.singularity.todo.integration

import org.junit.jupiter.api.extension.BeforeAllCallback
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.extension.ExtensionContext.Store.CloseableResource
import org.junit.jupiter.api.extension.ParameterContext
import org.junit.jupiter.api.extension.ParameterResolver
import java.lang.annotation.Inherited

@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@Inherited
@ExtendWith(SupabaseExtension::class)
annotation class SupabaseIntegrationTest(val applyChain: Boolean = true, val addPublicBucketColumn: Boolean = false)

/** The JUnit class store owns an independent database for each migration test class. */
class SupabaseExtension :
    BeforeAllCallback,
    ParameterResolver {
    override fun beforeAll(context: ExtensionContext) {
        val options = context.requiredTestClass.getAnnotation(SupabaseIntegrationTest::class.java)
        val environment =
            SupabaseEnvironment.start(
                migrations = if (options.applyChain) Migrations.files else emptyList(),
                addPublicBucketColumn = options.addPublicBucketColumn,
            )
        val store = context.getStore(namespace)
        // Jupiter 5.12 closes Store resources through this contract.
        store.put(CloseableResource::class.java, CloseableResource(environment::close))
        store.put(SupabaseEnvironment::class.java, environment)
    }

    override fun supportsParameter(
        parameterContext: ParameterContext,
        extensionContext: ExtensionContext,
    ): Boolean = parameterContext.parameter.type == SupabaseEnvironment::class.java

    override fun resolveParameter(
        parameterContext: ParameterContext,
        extensionContext: ExtensionContext,
    ): SupabaseEnvironment =
        checkNotNull(
            extensionContext.getStore(namespace).get(SupabaseEnvironment::class.java, SupabaseEnvironment::class.java),
        )

    private companion object {
        val namespace: ExtensionContext.Namespace = ExtensionContext.Namespace.create(SupabaseExtension::class.java)
    }
}
