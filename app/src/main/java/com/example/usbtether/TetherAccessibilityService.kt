package com.example.usbtether

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast

/**
 * Watches for the USB cable being plugged in, then (for a short time afterwards)
 * looks for the "USB tethering" option on screen and taps it.
 */
class TetherAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "UsbTether"

        // Set to true to print what's on screen to Logcat (slower).
        private const val DEBUG = false

        // The option to tap. Change this if your phone words it differently.
        private val TARGET_LABELS = listOf("USB tethering")

        // Safety check: we only tap when the screen also shows one of these.
        private val SCREEN_HINTS = listOf(
            "Use USB for", "USB Preferences", "USB preferences",
            "Use USB to", "File transfer", "Transferring files"
        )

        // How long after plugging in we keep trying to tap (milliseconds).
        private const val ARM_WINDOW_MS = 60_000L

        // How often we check the screen while waiting (milliseconds).
        private const val POLL_INTERVAL_MS = 100L

        // Show a short message on the phone after each tap.
        private const val SHOW_TIMING_TOAST = false

        // Wait this long after first seeing "USB tethering" before tapping it,
        // in case the dialog hasn't finished settling yet.
        private const val TAP_DELAY_MS = 500L
    }

    private val handler = Handler(Looper.getMainLooper())
    private var armedUntil = 0L
    private var wasConnected = false
    private var sawScreen = false
    private var plugTime = 0L
    private var labelFoundSecs = -1.0  // first time we see the "USB tethering" text on screen

    // Checks the screen every POLL_INTERVAL_MS while armed, so we don't
    // have to wait for the screen to change before acting.
    private val poller = object : Runnable {
        override fun run() {
            if (!isArmed()) return
            tryTap()
            handler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    private fun isArmed() = System.currentTimeMillis() < armedUntil

    private fun arm(reason: String) {
        val alreadyArmed = isArmed()
        armedUntil = System.currentTimeMillis() + ARM_WINDOW_MS
        log("Armed ($reason)")
        if (!alreadyArmed) handler.post(poller)
    }

    private fun disarm() {
        armedUntil = 0L
        sawScreen = false
        labelFoundSecs = -1.0
        handler.removeCallbacks(poller)
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                // Fires the instant any power source is attached: start looking right away.
                Intent.ACTION_POWER_CONNECTED -> {
                    plugTime = System.currentTimeMillis()
                    labelFoundSecs = -1.0
                    timing("Power connected")
                    arm("power connected")
                }
                Intent.ACTION_POWER_DISCONNECTED -> disarm()

                "android.hardware.usb.action.USB_STATE" -> {
                    val connected = intent.getBooleanExtra("connected", false)
                    val tethering = intent.getBooleanExtra("rndis", false) ||
                            intent.getBooleanExtra("ncm", false)
                    timing("USB state: connected=$connected tethering=$tethering")

                    if (isInitialStickyBroadcast) {
                        wasConnected = connected
                        return
                    }
                    // Note: we don't disarm when tethering=true here. It blips true/false/true
                    // during USB renegotiation right after plug-in, and disarming on a transient
                    // blip can make us stop watching the screen while the real dialog is still
                    // sitting there waiting to be tapped. Only a successful tap, a real unplug,
                    // or the ARM_WINDOW_MS timeout disarms us.
                    // Arm when USB changes from off to on - the OS shows its own
                    // "Use USB for" dialog/notification; we just watch for it. This can
                    // fire more than once per physical plug-in (tethering can drop and
                    // need reselecting), which is fine - tryTapIn() skips the tap if the
                    // option is already selected, so a spurious re-arm is harmless.
                    if (connected && !wasConnected && !tethering) {
                        arm("USB data connected")
                    }
                    // Don't disarm on connected=false: it can blip briefly during USB setup.
                    // Real unplugging is handled by ACTION_POWER_DISCONNECTED.
                    wasConnected = connected
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        val filter = IntentFilter().apply {
            addAction("android.hardware.usb.action.USB_STATE")
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }
        log("Service started")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        // React immediately when the screen changes, in addition to polling.
        if (isArmed()) tryTap()
    }

    private fun tryTap() {
        // The USB dialog is almost always the focused window, so check it first -
        // that's a single IPC call, instead of enumerating every window up front.
        val activeRoot = rootInActiveWindow
        if (activeRoot != null && tryTapIn(activeRoot)) return

        // Fallback for USB UI that isn't the "active" window on this phone.
        for (window in windows) {
            val root = window.root ?: continue
            if (root == activeRoot) continue
            if (tryTapIn(root)) return
        }
    }

    /** Looks for the target label in one window. Returns true once it's actually tapped. */
    private fun tryTapIn(root: AccessibilityNodeInfo): Boolean {
        if (DEBUG) {
            val texts = mutableListOf<String>()
            collectTexts(root, texts)
            log("Screen [${root.packageName}]: ${texts.joinToString(" | ")}")
        }

        for (label in TARGET_LABELS) {
            for (node in root.findAccessibilityNodeInfosByText(label)) {
                node.refresh()   // don't act on a stale clickable/enabled snapshot
                if (labelFoundSecs < 0) {
                    labelFoundSecs = secondsSincePlug()
                    timing("Found '$label' (clickable=${node.isClickable} enabled=${node.isEnabled})")
                }
                if (!sawScreen) {
                    sawScreen = true
                    timing("USB screen visible")
                }
                if (isAlreadySelected(node)) {
                    // Already the active option - tapping it again is a no-op at best, and
                    // at worst re-triggers the OS to tear down and rebuild the USB gadget
                    // for no reason, which is what seems to cause the dialog to reappear.
                    timing("'$label' already selected, nothing to tap")
                    disarm()
                    return true
                }
                if (secondsSincePlug() - labelFoundSecs < TAP_DELAY_MS / 1000.0) {
                    continue   // seen it, but still within the settle-down delay
                }
                if (tap(node)) {
                    timing("Tapped '$label'")
                    if (SHOW_TIMING_TOAST) {
                        Toast.makeText(this, "USB tethering selected automatically", Toast.LENGTH_SHORT).show()
                    }
                    disarm()   // done until the next plug-in
                    return true
                }
            }
        }
        // Safety-check fallback: note the broader USB screen even if the exact
        // label hasn't rendered yet, so timing still reflects when it opened.
        if (!sawScreen && containsAny(root, SCREEN_HINTS)) {
            sawScreen = true
            timing("USB screen visible (hint match)")
        }
        return false
    }

    private fun collectTexts(node: AccessibilityNodeInfo?, out: MutableList<String>) {
        if (node == null || out.size > 80) return
        node.text?.let { if (it.isNotBlank()) out.add(it.toString()) }
        node.contentDescription?.let { if (it.isNotBlank()) out.add("($it)") }
        for (i in 0 until node.childCount) collectTexts(node.getChild(i), out)
    }

    /** True if this node, or a checkable parent, is already the selected option. */
    private fun isAlreadySelected(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isCheckable) return current.isChecked
            current = current.parent
        }
        return false
    }

    /** Taps the node, or the nearest parent that can be tapped. */
    private fun tap(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isClickable && current.isEnabled) {
                return current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            current = current.parent
        }
        return false
    }

    private fun containsAny(root: AccessibilityNodeInfo, texts: List<String>): Boolean =
        texts.any { root.findAccessibilityNodeInfosByText(it).isNotEmpty() }

    private fun log(msg: String) {
        if (DEBUG) Log.d(TAG, msg)
    }

    /** Always logged: shows seconds since the cable went in, e.g. "+1.2s Tapped". */
    private fun timing(msg: String) {
        Log.i(TAG, "+%.1fs %s".format(secondsSincePlug(), msg))
    }

    private fun secondsSincePlug(): Double =
        if (plugTime == 0L) 0.0 else (System.currentTimeMillis() - plugTime) / 1000.0

    override fun onInterrupt() {}

    override fun onDestroy() {
        disarm()
        try { unregisterReceiver(receiver) } catch (_: Exception) {}
        super.onDestroy()
    }
}
