package com.singularity.todo.debug

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import com.singularity.todo.feature.tags.TagsViewModel
import com.singularity.todo.testing.InstrumentedTestBase
import com.singularity.todo.ui.TAB_TIMEOUT_MS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@LargeTest
class TagsOverlayRecreateTest : InstrumentedTestBase() {
    @Test
    fun rename_dialog_survives_activity_recreation() {
        val scenario = ActivityScenario.launch(TagsOverlayHostActivity::class.java)
        try {
            val rename =
                device.wait(Until.findObject(By.desc("Rename work")), TAB_TIMEOUT_MS)
                    ?: error("the tag card draws its rename control")
            rename.click()
            awaitRenameDialog()
            assertRenameFieldNames("work")

            scenario.recreate()

            awaitRenameDialog()
            assertRenameFieldNames("work")
        } finally {
            scenario.close()
        }
    }

    private fun awaitRenameDialog() {
        device.wait(Until.findObject(By.text("Rename Tag")), TAB_TIMEOUT_MS)
            ?: error("the rename dialog is on screen")
    }

    private fun assertRenameFieldNames(name: String) {
        val field =
            device.wait(Until.findObject(By.clazz("android.widget.EditText").text(name)), TAB_TIMEOUT_MS)
                ?: error("the rename field belongs to the pressed tag")
        assertEquals("the rename field holds the pressed tag's name", name, field.text)
    }

    /**
     * The host owns one ViewModel, and the Activity that really ends releases it.
     *
     * The host used to build the ViewModel by hand, so a recreation built a second
     * one and the first kept observing the repository with nobody to release it —
     * two observers of one fake, and a scope that outlived its owner. The ViewModel
     * now belongs to the Activity's ViewModel store: the store survives the
     * recreation, so the same ViewModel — one observer — is still there afterwards,
     * and the store is cleared when the Activity really finishes, which is when
     * the ViewModel's scope is released.
     */
    @Test
    fun the_recreation_keeps_one_viewmodel_and_the_finished_activity_releases_it() {
        val scenario = ActivityScenario.launch(TagsOverlayHostActivity::class.java)
        var host: TagsOverlayHostActivity? = null
        var firstViewModel: TagsViewModel? = null
        try {
            scenario.onActivity { activity ->
                host = activity
                firstViewModel = activity.viewModel
            }

            val callsBeforeRecreation = stableObserveCalls()

            var secondViewModel: TagsViewModel? = null
            scenario.recreate()
            scenario.onActivity { secondViewModel = it.viewModel }

            assertSame(
                "the ViewModel store keeps the ViewModel across the recreation: one observer, one scope",
                firstViewModel,
                secondViewModel,
            )
            assertEquals(
                "the recreation did not start a second observation of the repository",
                callsBeforeRecreation,
                stableObserveCalls(),
            )
            assertFalse(
                "the ViewModel is still alive after the recreation, so its scope is not released yet",
                requireHost(host).vmScope.job!!.isCancelled,
            )
        } finally {
            scenario.close()
        }

        assertTrue(
            "the finished Activity released the ViewModel, and with it the scope it owned",
            requireHost(host).vmScope.job!!.isCancelled,
        )
    }

    /**
     * The Activity the scenario reported, or the test's own failure.
     *
     * The host is a local that the scenario's callback fills, so it is nullable
     * until the callback ran — and a null here would be a test that measured
     * nothing, which is worth failing over rather than reading as a pass.
     */
    private fun requireHost(host: TagsOverlayHostActivity?): TagsOverlayHostActivity =
        checkNotNull(host) { "the Activity never reported itself" }

    /**
     * How many times the repository was asked for the whole table, once it settled.
     *
     * The count is a running total over the whole process, and the observation
     * happens on a background dispatcher — so the number is read only after it has
     * stopped moving, or the read would catch a half-finished launch.
     */
    private fun stableObserveCalls(): Int {
        var last = -1
        var stableRounds = 0
        while (stableRounds < STABLE_ROUNDS) {
            val current = TagsOverlayHostActivity.repo.observeAllCalls
            if (current == last) {
                stableRounds++
            } else {
                stableRounds = 0
                last = current
            }
            Thread.sleep(STABLE_POLL_MS)
        }
        return last
    }

    private companion object {
        /** How many polls in a row have to agree before the count counts as settled. */
        const val STABLE_ROUNDS = 3

        /** How long a poll waits. */
        const val STABLE_POLL_MS = 100L
    }
}
