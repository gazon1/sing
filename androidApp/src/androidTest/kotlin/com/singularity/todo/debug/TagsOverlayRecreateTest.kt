package com.singularity.todo.debug

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import com.singularity.todo.testing.InstrumentedTestBase
import com.singularity.todo.ui.TAB_TIMEOUT_MS
import org.junit.Assert.assertEquals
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
}
