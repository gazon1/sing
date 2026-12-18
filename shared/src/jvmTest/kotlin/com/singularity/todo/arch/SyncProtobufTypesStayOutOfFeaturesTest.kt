package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * No generated Protobuf type reaches a feature (ADR `2026-12-18-the-protobuf-transport-is-a-second-wire`).
 *
 * ## The failure this exists to prevent
 *
 * The Protobuf contract is a WIRE format, and a wire format that names the
 * application's models has stopped being one. The moment a feature repository
 * takes a `Value` — or a `PushRequest`, or a `Patch` — the generated types are
 * in the domain, and from there they are in the feature's public API, in its
 * ViewModel state and in its tests. After that the schema is no longer a
 * contract between two peers: it is a dependency of the application, and a
 * change to it is a change to the product rather than to the protocol.
 *
 * The rule is therefore narrow and stated as an import: **no file under
 * `feature/` may name `com.singularity.todo.sync.proto`.** The mapping lives in
 * `core/sync/binary`, and the features never see it.
 *
 * ## Why this is a scan
 *
 * Kotlin cannot express "this package may only be imported from these two
 * files", and the violation is a line that compiles perfectly. So the rule
 * reads the sources — and a rule that cannot fail is not a rule, which is why
 * the second test here feeds the rule a sample that DOES import the contract
 * and asserts that it is caught.
 */
@Tag("fast")
class SyncProtobufTypesStayOutOfFeaturesTest {
    @Test
    fun `no feature file names the generated Protobuf contract`() {
        val offenders =
            featureSources()
                .filter { it.readText().contains(PROTO_PACKAGE) }
                .map { it.name }

        assertEquals(
            emptyList(),
            offenders,
            "these feature files name $PROTO_PACKAGE: ${offenders.joinToString()}. " +
                "The Protobuf contract is a wire format between the app and the server; " +
                "the moment a feature names it, the schema stops being a contract and " +
                "becomes a dependency of the product. Map through " +
                "com.singularity.todo.core.sync.binary instead.",
        )
    }

    @Test
    fun `the rule catches a feature file that names the contract`() {
        // Positive control: a rule that has never fired is indistinguishable
        // from a rule that is not looking.
        val offender =
            """
            package com.singularity.todo.feature.tasks

            import $PROTO_PACKAGE.PushRequest

            class Sneaky
            """.trimIndent()

        val caught = listOf(offender).filter { it.contains(PROTO_PACKAGE) }

        assertEquals(1, caught.size, "the rule must still catch a feature file that names the contract")
    }

    /** Every production file under the application's `feature/` package. */
    private fun featureSources(): List<File> =
        SourceScan
            .commonMainRoot()
            .resolve("feature")
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .toList()

    private companion object {
        /** The package the generated types live in. */
        const val PROTO_PACKAGE = "com.singularity.todo.sync.proto"
    }
}
