@file:Suppress("MemberVisibilityCanBePrivate")

package com.singularity.todo.feature.profile.preview

import com.singularity.todo.feature.profile.Profile
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.preview.PreviewFixtures

/**
 * The sample data the Profile previews draw.
 *
 * The builders live with the feature whose types they name, so a preview of
 * profiles depends on the profile samples and not on a list of every other
 * feature's builders as well. The preview's own repository lives here too: it
 * implements a profile port, so it belongs with the profile samples.
 */
internal object ProfilePreviewSamples {
    /** Minimal [Profile] for @Preview composables — replaces [com.singularity.todo.test.fakes.FakeProfileRepository]. */
    val previewProfile: Profile =
        Profile(
            id = ProfileId.default,
            name = "Personal",
            emoji = "🏠",
            colorIdx = 0,
            isDefault = true,
            createdAt = PreviewFixtures.now,
            updatedAt = PreviewFixtures.now,
        )
}
