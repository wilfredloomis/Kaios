package com.kaios.runner.ui.debug

import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.kaios.runner.R
import com.kaios.runner.compatibility.CompatibilityProfiles
import com.kaios.runner.runtime.DebugLogBuffer
import com.kaios.runner.runtime.LoopbackServer
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DebugPanelActivity : AppCompatActivity() {

    private var showingLogs = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_debug_panel)

        val infoView = findViewById<TextView>(R.id.debug_info)
        showDeviceInfo(infoView)

        findViewById<Button>(R.id.take_screenshot).setOnClickListener {
            takeScreenshot()
        }

        findViewById<Button>(R.id.reload_app).setOnClickListener {
            reloadApp()
        }

        findViewById<Button>(R.id.view_logs).setOnClickListener {
            showingLogs = !showingLogs
            if (showingLogs) {
                showConsoleLogs(infoView)
                (it as Button).text = "Device Info"
            } else {
                showDeviceInfo(infoView)
                (it as Button).text = "View Logs"
            }
        }
    }

    private fun showDeviceInfo(infoView: TextView) {
        val prefs = getSharedPreferences("kaios_runner_prefs", Context.MODE_PRIVATE)
        val profileId = prefs.getString("selected_profile_id", null) ?: "kaios_2x"
        val profile = CompatibilityProfiles.fromId(profileId) ?: CompatibilityProfiles.KAIOS_2X

        infoView.text = buildString {
            appendLine("=== Device Info ===")
            appendLine("Manufacturer: ${android.os.Build.MANUFACTURER}")
            appendLine("Model: ${android.os.Build.MODEL}")
            appendLine("Android: ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})")
            appendLine()
            appendLine("=== KaiOS Profile ===")
            appendLine("Profile: ${profile.name}")
            appendLine("Screen: ${profile.screenWidth}x${profile.screenHeight}")
            appendLine("User-Agent: ${profile.userAgent}")
            appendLine("Keyboard: ${profile.keyboardMode}")
            appendLine("Manifest: ${profile.manifestFormat}")
            appendLine("APIs: ${profile.availableApis.joinToString(", ")}")
            appendLine()
            appendLine("=== Runtime ===")
            appendLine("Engine: GeckoView")
            val server = LoopbackServer.activeServer
            if (server != null) {
                appendLine("Loopback: http://127.0.0.1:${server.port}/")
                appendLine("Status: Running")
            } else {
                appendLine("Status: No app running")
            }
            appendLine()
            appendLine("=== Console Logs ===")
            val logCount = DebugLogBuffer.snapshot().size
            appendLine("Buffered entries: $logCount")
        }
    }

    private fun showConsoleLogs(infoView: TextView) {
        val logs = DebugLogBuffer.snapshot()
        infoView.text = if (logs.isEmpty()) {
            "No console logs captured.\n\nLogs appear here when a KaiOS app writes to console.log/warn/error."
        } else {
            buildString {
                appendLine("=== Console Logs (${logs.size} entries) ===")
                appendLine()
                logs.forEach { line ->
                    appendLine(line)
                }
            }
        }
    }

    private fun takeScreenshot() {
        Toast.makeText(this, "Screenshot feature requires an active app session", Toast.LENGTH_SHORT).show()
    }

    private fun reloadApp() {
        Toast.makeText(this, "Reload feature requires an active app session", Toast.LENGTH_SHORT).show()
    }
}
