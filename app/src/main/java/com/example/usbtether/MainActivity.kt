package com.example.usbtether

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private lateinit var statusView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val info = TextView(this).apply {
            textSize = 16f
            text = "To use this app, turn on \"USB Tether Helper\" in Accessibility settings.\n\n" +
                    "After that, plug in your USB cable and the app will select USB tethering for you."
        }

        statusView = TextView(this).apply {
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(0, 32, 0, 32)
        }

        val settingsButton = Button(this).apply {
            text = "Open Accessibility settings"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 200, 64, 64)
            addView(info)
            addView(statusView)
            addView(settingsButton)
        }
        setContentView(layout)
    }

    // The only reliable time to recheck this is when you come back to the app,
    // since enabling it means leaving to the system Accessibility settings.
    override fun onResume() {
        super.onResume()
        if (isAccessibilityServiceEnabled()) {
            statusView.text = "USB Tether Helper is ON"
            statusView.setBackgroundColor(Color.parseColor("#2E7D32"))
        } else {
            statusView.text = "USB Tether Helper is OFF - turn it on below"
            statusView.setBackgroundColor(Color.parseColor("#C62828"))
        }
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val manager = getSystemService(ACCESSIBILITY_SERVICE) as AccessibilityManager
        val enabledServices = manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        return enabledServices.any {
            it.resolveInfo.serviceInfo.packageName == packageName &&
                    it.resolveInfo.serviceInfo.name == TetherAccessibilityService::class.java.name
        }
    }
}
