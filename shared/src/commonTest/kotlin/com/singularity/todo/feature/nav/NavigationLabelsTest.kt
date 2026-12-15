package com.singularity.todo.feature.nav

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Pure tests for [AppDestination] title resource mapping.
 *
 * [AppDestination] is a sealed interface, so we test via [DestinationKind.tabs]
 * and [DestinationKind.menuEntries] which enumerate all top-level destinations.
 *
 * The actual translated display names (and that they are not English fallbacks)
 * are asserted by the JVM resource test, which can read the bundles.
 */
@Tag("fast")
class NavigationLabelsTest {
    @Test
    fun everyDestinationHasNonBlankTitle() {
        val allDestinations = DestinationKind.tabs + DestinationKind.menuEntries
        allDestinations.forEach { dest ->
            assertTrue(dest.titleRes().key.isNotBlank(), "Destination $dest must have a non-blank title resource key")
        }
        // Regression: verify we actually enumerated tabs and menu entries (not empty lists)
        assertTrue(DestinationKind.tabs.isNotEmpty())
        assertTrue(DestinationKind.menuEntries.isNotEmpty())
    }
}
