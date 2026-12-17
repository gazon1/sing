package com.singularity.todo.spike.mlkitdecision

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The harness screen. It runs the spike headlessly-by-adb:
 *
 *   adb shell am start -n com.singularity.todo.spike.mlkitdecision/.MainActivity
 *
 * The phase is an intent extra (`--es phase background` for the foreground-only
 * probe). The result is written to the app's files directory and to logcat under
 * the tag `MLKitDecisionSpike`.
 */
class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var output: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val phase = intent?.getStringExtra("phase") ?: "full"

        val root =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(24, 24, 24, 24)
            }
        output = TextView(this).apply { text = "phase=$phase — running…" }
        val button =
            Button(this).apply {
                text = "Run again"
                setOnClickListener { runSpike(phase) }
            }
        root.addView(button)
        root.addView(output)
        setContentView(ScrollView(this).apply { addView(root) })

        runSpike(phase)
    }

    private fun runSpike(phase: String) {
        scope.launch {
            output.text = "phase=$phase — running…"
            val results =
                try {
                    Spike(this@MainActivity).run(phase)
                } catch (e: Throwable) {
                    Log.e(TAG, "spike failed", e)
                    org.json.JSONObject().apply {
                        put("fatal", e.javaClass.name)
                        put("message", e.message ?: "")
                    }
                }
            val file = Spike.resultsFile(this@MainActivity)
            file.writeText(results.toString(2))
            Log.i(TAG, "RESULTS " + results.toString())
            output.text = results.toString(2)
        }
    }

    companion object {
        const val TAG = "MLKitDecisionSpike"
    }
}
