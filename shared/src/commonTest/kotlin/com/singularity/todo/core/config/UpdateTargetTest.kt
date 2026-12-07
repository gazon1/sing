package com.singularity.todo.core.config

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

private const val GITHUB_RELEASES = "https://github.com/gazon1/sing/releases"

private fun snapshot(
    type: UpdateStoreType = UpdateStoreType.GOOGLE_PLAY,
    url: String? = null,
) = RemoteConfigSnapshot(
    schemaVersion = RemoteConfigSnapshot.CURRENT_SCHEMA_VERSION,
    fetchedAtEpochMillis = 0L,
    minSupportedVersion = null,
    maintenanceBanner = null,
    updateStoreType = type,
    updateStoreUrl = url,
)

@Tag("fast")
class UpdateTargetTest {
    @Test
    fun `the global update store default stays Google Play`() {
        assertEquals(
            UpdateStoreType.GOOGLE_PLAY,
            RemoteConfigSnapshot.defaults().updateStoreType,
            "the sideload fallback must not change the default used by existing builds",
        )
    }

    @Test
    fun `a sideload build with the default Google Play config falls back to GitHub Releases`() {
        assertEquals(
            UpdateTarget.DirectUrl(GITHUB_RELEASES),
            resolveUpdateTarget(
                snapshot = snapshot(),
                googlePlayUpdateAvailable = false,
                sideloadFallbackUrl = GITHUB_RELEASES,
                defaultDirectUrl = "https://example.test/default",
            ),
        )
    }

    @Test
    fun `a Play listing URL never replaces the sideload fallback`() {
        assertEquals(
            UpdateTarget.DirectUrl(GITHUB_RELEASES),
            resolveUpdateTarget(
                snapshot = snapshot(url = "market://details?id=com.singularity.todo"),
                googlePlayUpdateAvailable = false,
                sideloadFallbackUrl = GITHUB_RELEASES,
                defaultDirectUrl = "https://example.test/default",
            ),
        )
    }

    @Test
    fun `a Play-distributed build with no sideload URL keeps the Google Play gate`() {
        assertEquals(
            UpdateTarget.GooglePlay,
            resolveUpdateTarget(
                snapshot = snapshot(),
                googlePlayUpdateAvailable = false,
                sideloadFallbackUrl = null,
                defaultDirectUrl = GITHUB_RELEASES,
            ),
        )
    }

    @Test
    fun `an available Play update wins over the sideload fallback`() {
        assertEquals(
            UpdateTarget.GooglePlay,
            resolveUpdateTarget(
                snapshot = snapshot(),
                googlePlayUpdateAvailable = true,
                sideloadFallbackUrl = GITHUB_RELEASES,
                defaultDirectUrl = GITHUB_RELEASES,
            ),
        )
    }

    @Test
    fun `DIRECT_URL uses the configured URL`() {
        assertEquals(
            UpdateTarget.DirectUrl("https://example.test/custom"),
            resolveUpdateTarget(
                snapshot = snapshot(UpdateStoreType.DIRECT_URL, "https://example.test/custom"),
                googlePlayUpdateAvailable = false,
                sideloadFallbackUrl = GITHUB_RELEASES,
                defaultDirectUrl = GITHUB_RELEASES,
            ),
        )
    }

    @Test
    fun `DIRECT_URL with a missing URL falls back to GitHub Releases`() {
        assertEquals(
            UpdateTarget.DirectUrl(GITHUB_RELEASES),
            resolveUpdateTarget(
                snapshot = snapshot(UpdateStoreType.DIRECT_URL),
                googlePlayUpdateAvailable = false,
                sideloadFallbackUrl = GITHUB_RELEASES,
                defaultDirectUrl = "https://example.test/default",
            ),
        )
    }
}
