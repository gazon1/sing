package com.singularity.todo.debug

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf

/**
 * The screen the [OverlayTestHostActivity] shows.
 *
 * A test that needs a screen puts it here and clears it afterwards. The
 * holder is a process-wide singleton on purpose: the platform recreates the
 * activity and the new instance has to find the same screen without being
 * told again — the same way the production activity finds its content in its
 * own onCreate.
 */
object OverlayTestHostContent {
    private val provider = mutableStateOf<(@Composable () -> Unit)?>(null)

    /**
     * The screen to show, or nothing while no test has asked for a screen.
     */
    @Composable
    fun current() {
        provider.value?.invoke()
    }

    /**
     * Sets the screen the host shows.
     */
    fun set(content: @Composable () -> Unit) {
        provider.value = content
    }

    /**
     * Drops the screen, so the next test starts from an empty host.
     */
    fun clear() {
        provider.value = null
    }
}

/**
 * A host activity that creates its composition in onCreate, the way the
 * production activity does.
 *
 * The instrumented test harness' own host does not: it hands the screen to
 * the test, and the test sets it after the activity is already created. The
 * composition then lives under a different parent, and the platform's
 * saveable-state registry — which is keyed by that parent — hands the saved
 * state to the next instance under a key the next composition never asks
 * for. The state survives the trip and is never read.
 *
 * This host removes the difference: the composition is created in onCreate,
 * under the same parent every time, so the restored state is the state the
 * screen reads.
 */
class OverlayTestHostActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            OverlayTestHostContent.current()
        }
    }
}
