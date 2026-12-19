# USB Tether

Watches for a USB cable being plugged in, finds the "USB tethering" option in
Android's own "Use USB for" dialog, and taps it automatically — so you don't
have to unlock your phone and pick it by hand every time.

## How to use it

1. Install the app and open it.
2. Tap **Open Accessibility settings** and turn on **USB Tether Helper**.
3. The main screen shows a green/red status bar confirming whether the
   service is actually on (checked live via `AccessibilityManager`, not just
   assumed).
4. Plug in a USB cable. The app detects it, waits for the system dialog, and
   taps "USB tethering" for you.

## Project layout

```
app/src/main/
├── AndroidManifest.xml                  Declares MainActivity + the service
├── java/com/example/usbtether/
│   ├── MainActivity.kt                  Status screen
│   └── TetherAccessibilityService.kt    All the actual logic
└── res/xml/tether_accessibility_config.xml   Service capability declaration
```

## Building blocks

### 1. The manifest — what exists and what's wired up

`AndroidManifest.xml` declares two components:

- **`MainActivity`** — the launcher activity, nothing special.
- **`TetherAccessibilityService`** — declared as a `<service>`, guarded by
  `android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE"`
  (required for any accessibility service, so random apps can't bind to it),
  with an intent-filter for `android.accessibilityservice.AccessibilityService`
  so the OS can list it in Accessibility settings. Its `<meta-data>` points at
  `tether_accessibility_config.xml`.

### 2. `tether_accessibility_config.xml` — what the service is allowed to see/hear

This is the accessibility service's capability declaration:

- `accessibilityEventTypes="typeWindowStateChanged|typeWindowContentChanged|typeWindowsChanged"`
  — which UI events get delivered to `onAccessibilityEvent()`. Without these,
  the service wouldn't be told when a new dialog/window appears at all.
- `canRetrieveWindowContent="true"` + `flagRetrieveInteractiveWindows` — lets
  the service actually read the text/structure of *other apps'* windows
  (normally forbidden), which is how it can see "USB tethering" inside a
  SystemUI dialog it doesn't own.
- `notificationTimeout="0"` — deliver events immediately, no batching delay.

### 3. `MainActivity.kt` — the user-facing half

Just a status display, no automation logic of its own:

- Builds three views (instructions, a status line, a button to Accessibility
  settings) in code, no XML layout.
- `isAccessibilityServiceEnabled()` asks the OS directly —
  `AccessibilityManager.getEnabledAccessibilityServiceList()` — whether
  `TetherAccessibilityService` is actually turned on, rather than assuming.
  This runs in `onResume()`, since the only way to toggle it is leaving to
  Settings and coming back.
- Colors the status bar green/red based on that.

### 4. `TetherAccessibilityService.kt` — the engine

Think of it as a small state machine with one job: *watch for a window while
"armed," find "USB tethering" in it, tap it.*

**State it tracks** (companion object constants control behavior; instance
vars track where it is in one plug-in cycle):

- `armedUntil` / `isArmed()` / `arm()` / `disarm()` — a simple timer. "Armed"
  means "actively watching the screen." `ARM_WINDOW_MS` (60s) is the ceiling;
  a successful tap or a real unplug ends it early.
- `wasConnected` — remembers the last `USB_STATE` broadcast's `connected`
  value, so the code can detect an *off→on transition* rather than just
  "is it on."
- `sawScreen` / `labelFoundSecs` — one-shot flags so logging/delay logic only
  fires once per sighting, reset in `disarm()`.

**The trigger — a `BroadcastReceiver`** listening for three intents:

- `ACTION_POWER_CONNECTED` — fires the instant any power source attaches.
  Immediately `arm()`s, since this is the earliest possible signal.
- `ACTION_POWER_DISCONNECTED` — real unplug, `disarm()`s unconditionally.
- `"android.hardware.usb.action.USB_STATE"` — the detailed one, carrying
  `connected` and `rndis`/`ncm` (= is tethering currently active) extras. The
  key line: `if (connected && !wasConnected && !tethering) arm(...)` —
  "data just came up, and tethering isn't already running" is the one
  condition that means "go look for the chooser dialog." We deliberately
  *don't* disarm just because `tethering` blips `true` — that caused a real
  bug where the service went blind during USB renegotiation while the dialog
  was still sitting there waiting to be tapped.

**`onServiceConnected()`** — registers that receiver when the service starts
(once, at boot/enable time).

**The watch loop — two parallel triggers feeding the same function:**

- A `poller` `Runnable` that re-checks the screen every `POLL_INTERVAL_MS`
  (100ms) while armed — a safety net in case no relevant accessibility event
  fires.
- `onAccessibilityEvent()` — reacts immediately whenever the screen changes,
  normally faster than waiting for the next poll tick.

Both call `tryTap()`.

**`tryTap()` / `tryTapIn()` — the actual detection:**

1. Check `rootInActiveWindow` first (cheap, one IPC call) — the USB dialog is
   almost always the focused window. Only falls back to enumerating every
   window (`windows`, more expensive) if it's not there.
2. Inside `tryTapIn()`: search for `"USB tethering"` text
   (`findAccessibilityNodeInfosByText`). `node.refresh()` guards against
   acting on a stale snapshot.
3. **`isAlreadySelected()`** — walks up the node's parents looking for
   anything `isCheckable`; if it's already the chosen option, skip tapping
   entirely. Tapping an already-selected option turned out to needlessly
   re-trigger USB renegotiation (the gadget has to disable/re-enable to
   "apply" a function, even if it's unchanged).
4. **`TAP_DELAY_MS`** gate — waits a short settle-down period after first
   spotting the label before actually clicking it.
5. **`tap()`** — the text node itself usually isn't clickable, so this walks
   *up* the parent chain to find the nearest ancestor that
   `isClickable && isEnabled`, and fires `ACTION_CLICK` on that.
6. On success: logs it, optionally toasts (`SHOW_TIMING_TOAST`, currently
   off), and `disarm()`s — done until the next plug-in (or the next genuine
   drop-and-reselect, since re-arming isn't blocked).

**Logging:** `timing()` is always-on (`Log.i`, visible in plain
`adb logcat -s UsbTether`) and is the primary way to debug behavior changes.
`log()` / `DEBUG` is the (currently off) verbose mode that dumps every
window's full text tree on every check — useful for deep debugging, but
expensive enough to cause missed taps if left on.

**`onDestroy()`** — disarms and unregisters the receiver if the service is
ever torn down.

### Summary

Manifest wires up the pieces → the config file grants the service eyes on
other windows → `MainActivity` just reports status → `TetherAccessibilityService`
runs a plug-detect → arm → poll/react → find → (maybe skip) → tap → disarm
cycle.

## Tuning knobs

All in `TetherAccessibilityService.kt`'s companion object:

| Constant | Purpose |
|---|---|
| `DEBUG` | Verbose per-window text dump to logcat. Expensive — leave off unless actively debugging. |
| `TARGET_LABELS` | The option text to tap. Change if your phone's wording differs. |
| `SCREEN_HINTS` | Fallback text used only for "did we at least see the right screen" logging. |
| `ARM_WINDOW_MS` | How long to keep watching after arming (60s). |
| `POLL_INTERVAL_MS` | Poll frequency while armed (100ms). |
| `SHOW_TIMING_TOAST` | On-screen toast after each tap. Off by default. |
| `TAP_DELAY_MS` | Settle-down delay after first spotting the option, before tapping it. |
