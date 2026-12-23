package com.phoneuse.elder

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import com.phoneuse.app.AppGraph
import com.phoneuse.ui.MainActivity

/**
 * AccessibilityService hooks for Elderly Voice Mode:
 * 1. **Hardware Volume-Down 3-Second Hold**: Eyes-free start/stop voice listening from ANY app screen,
 *    while preserving normal short-press volume adjustment.
 * 2. **Galaxy Z Flip 5G Flip-Open / Unfold Auto-Launch**: Uses the AccessibilityService's official Android
 *    Background Activity Launch exemption to bring [MainActivity] up automatically when the clamshell is
 *    flipped open (safely skipping whenever a phone call is ringing or active!).
 * 3. **Anti-Misclick System Settings Guard**: Automatically presses `GLOBAL_ACTION_BACK` and speaks a gentle
 *    reminder if the elder accidentally lands in Accessibility Settings or App Info (bypassed for 3 minutes
 *    whenever a family member opens system settings from the ⚙️ menu).
 */
class ElderAccessibilityHooks(
    private val service: AccessibilityService,
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    // --- Volume-Down 3s Long-Press State ---
    private var volumeDownHolding = false
    private var volumeLongPressFired = false
    private val volumeLongPressRunnable = Runnable {
        if (!volumeDownHolding) return@Runnable
        volumeLongPressFired = true
        Log.i(TAG, "Volume-Down held 3s -> toggling hands-free voice listening")
        ElderVoiceController.toggleHandsFreeListening(
            context = service,
            fromOutsideApp = !AppGraph.uiVisible.value,
            spokenPrompt = null, // playStartListeningCue chime + vibration fires immediately without speech delay
        )
    }

    // --- Galaxy Z Flip 5G Unfold / Fold-Shut / Face-Down Stop State ---
    private var screenReceiver: BroadcastReceiver? = null
    private var sensorManager: SensorManager? = null
    private var hingeListener: SensorEventListener? = null
    private var accelListener: SensorEventListener? = null
    private var wasFoldedClosed = false
    private var wasUnfoldedOpen = false
    private var wasFaceUp = true
    private var faceDownSinceElapsed = 0L
    private var lastUnfoldLaunchElapsed = 0L

    // --- Anti-Misclick Guard Cooldown ---
    private var lastGuardBackElapsed = 0L

    fun start() {
        ElderConfigStore.init(service)
        ElderKeepAliveService.ensureRunning(service)
        registerUnfoldDetectors()
    }

    fun stop() {
        mainHandler.removeCallbacks(volumeLongPressRunnable)
        volumeDownHolding = false
        screenReceiver?.let { runCatching { service.unregisterReceiver(it) } }
        screenReceiver = null
        hingeListener?.let { listener ->
            runCatching { sensorManager?.unregisterListener(listener) }
        }
        hingeListener = null
        accelListener?.let { listener ->
            runCatching { sensorManager?.unregisterListener(listener) }
        }
        accelListener = null
    }

    /**
     * Intercepts `KEYCODE_VOLUME_DOWN`:
     * - Held >= 3,000 ms: triggers/toggles hands-free voice recording without changing media volume.
     * - Released < 3,000 ms: forwards a normal single volume step-down to [AudioManager] so short taps work as usual.
     */
    fun onKeyEvent(event: KeyEvent): Boolean {
        val config = ElderConfigStore.current(service)
        if (!config.elderlyModeEnabled) return false
        if (event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) return false

        // Do not intercept volume keys during an incoming or active phone call so dad can silence ringers / adjust call volume normally.
        if (isPhoneCallActiveOrRinging()) return false

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (!volumeDownHolding) {
                    volumeDownHolding = true
                    volumeLongPressFired = false
                    mainHandler.removeCallbacks(volumeLongPressRunnable)
                    mainHandler.postDelayed(volumeLongPressRunnable, VOLUME_HOLD_TRIGGER_MS)
                }
                return true
            }
            KeyEvent.ACTION_UP -> {
                mainHandler.removeCallbacks(volumeLongPressRunnable)
                val fired = volumeLongPressFired
                volumeDownHolding = false
                volumeLongPressFired = false
                if (!fired) {
                    // Short press (< 3s): perform normal volume-down step
                    val am = service.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    am?.adjustStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        AudioManager.ADJUST_LOWER,
                        AudioManager.FLAG_SHOW_UI,
                    )
                }
                return true
            }
        }
        return false
    }

    /**
     * Monitors window state changes to prevent accidental disabling of Accessibility Service or App Info force-stop.
     */
    fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val config = ElderConfigStore.current(service)
        if (!config.elderlyModeEnabled || !config.protectSystemSettings) return
        if (ElderConfigStore.isSystemSettingsBypassed()) return
        if (AppGraph.runner.running.value) return

        val pkg = event.packageName?.toString().orEmpty()
        if (pkg != "com.android.settings" && !pkg.startsWith("com.samsung.android.settings")) return

        val cls = event.className?.toString().orEmpty()
        val eventTexts = event.text.joinToString(" ") { it?.toString().orEmpty() }
        val combined = "$cls $eventTexts"

        val isProtectedSurface = PROTECTED_SETTINGS_MARKERS.any { marker ->
            combined.contains(marker, ignoreCase = true)
        }
        if (!isProtectedSurface) return

        val now = SystemClock.elapsedRealtime()
        if (now - lastGuardBackElapsed < 1_800L) return
        lastGuardBackElapsed = now

        Log.i(TAG, "Anti-misclick guard triggered on $pkg / $cls -> GLOBAL_ACTION_BACK")
        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
    }

    private fun registerUnfoldDetectors() {
        // 1. Clamshell flip-open screen wake & unlock receiver, plus screen-off (folding shut / power button) immediate stop.
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_ON -> {
                        val km = service.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                        if (km?.isKeyguardLocked != true) {
                            onPhoneUnfoldedOrUnlocked("SCREEN_ON_UNLOCKED")
                        }
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        onPhoneUnfoldedOrUnlocked("USER_PRESENT")
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        // Folding Galaxy Z Flip shut (or locking the screen) immediately stops ongoing speech & tasks.
                        if (ElderVoiceController.isActiveOrSpeaking()) {
                            Log.i(TAG, "Screen turned off (fold shut / lock) -> stopping voice & task silently")
                            ElderVoiceController.stopEverythingSilently(service)
                        }
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            service.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            service.registerReceiver(receiver, filter)
        }
        screenReceiver = receiver

        // 2. Hardware Hinge Angle Sensor (Android 11+ Sensor.TYPE_HINGE_ANGLE = 36):
        //    - Unfolding (>= 75 deg): auto-launch home screen
        //    - Folding shut (< 25 deg): immediately stop active voice / task silently
        val sm = service.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        sensorManager = sm
        val hingeSensor = sm?.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE)
        if (hingeSensor != null) {
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    val angle = event.values.firstOrNull() ?: return
                    if (angle < 25f) {
                        if (wasUnfoldedOpen && ElderVoiceController.isActiveOrSpeaking()) {
                            Log.i(TAG, "Z Flip folded shut (angle=${angle.toInt()}) -> stopping silently")
                            ElderVoiceController.stopEverythingSilently(service)
                        }
                        wasFoldedClosed = true
                        wasUnfoldedOpen = false
                    } else if (angle < 35f) {
                        wasFoldedClosed = true
                    } else if (angle >= 75f) {
                        wasUnfoldedOpen = true
                        if (wasFoldedClosed) {
                            wasFoldedClosed = false
                            val km = service.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                            if (km?.isKeyguardLocked != true) {
                                onPhoneUnfoldedOrUnlocked("HINGE_ANGLE_${angle.toInt()}")
                            }
                        }
                    }
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }
            runCatching {
                sm.registerListener(listener, hingeSensor, SensorManager.SENSOR_DELAY_NORMAL)
                hingeListener = listener
            }
        }

        // 3. Face-down flip detector (low-power accelerometer): flipping the phone screen-down stops active work & TTS.
        val accel = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (accel != null) {
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    if (!ElderVoiceController.isActiveOrSpeaking()) {
                        faceDownSinceElapsed = 0L
                        val z = event.values.getOrNull(2) ?: return
                        if (z > -3.0f) wasFaceUp = true
                        return
                    }
                    val z = event.values.getOrNull(2) ?: return
                    if (z > -3.0f) {
                        wasFaceUp = true
                        faceDownSinceElapsed = 0L
                    } else if (wasFaceUp && z < -7.5f) {
                        val now = SystemClock.elapsedRealtime()
                        if (faceDownSinceElapsed == 0L) {
                            faceDownSinceElapsed = now
                        } else if (now - faceDownSinceElapsed >= 500L) {
                            wasFaceUp = false
                            faceDownSinceElapsed = 0L
                            Log.i(TAG, "Phone flipped face-down (z=$z) -> stopping silently")
                            ElderVoiceController.stopEverythingSilently(service)
                        }
                    }
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }
            runCatching {
                sm.registerListener(listener, accel, SensorManager.SENSOR_DELAY_NORMAL)
                accelListener = listener
            }
        }
    }

    private fun onPhoneUnfoldedOrUnlocked(source: String) {
        val config = ElderConfigStore.current(service)
        if (!config.elderlyModeEnabled || !config.launchOnUnfold) return
        if (ElderConfigStore.isSystemSettingsBypassed()) return
        if (AppGraph.runner.running.value) return
        // Crucial safety check: NEVER hijack screen if phone is ringing or in a call when dad flips open Z Flip 5G!
        if (isPhoneCallActiveOrRinging()) return

        val now = SystemClock.elapsedRealtime()
        if (now - lastUnfoldLaunchElapsed < 2_500L) return
        lastUnfoldLaunchElapsed = now

        Log.i(TAG, "Galaxy Z Flip unfold/unlock detected ($source) -> launching MainActivity")
        val launchIntent = Intent(service, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(EXTRA_ELDER_UNFOLD, true)
        }
        runCatching {
            service.startActivity(launchIntent)
        }.onFailure { e ->
            Log.w(TAG, "Failed to auto-launch MainActivity on unfold", e)
        }
    }

    private fun isPhoneCallActiveOrRinging(): Boolean {
        val am = service.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return am.mode == AudioManager.MODE_RINGTONE ||
            am.mode == AudioManager.MODE_IN_CALL ||
            am.mode == AudioManager.MODE_IN_COMMUNICATION
    }

    companion object {
        private const val TAG = "ElderA11yHooks"
        const val EXTRA_ELDER_UNFOLD = "com.phoneuse.elder.EXTRA_ELDER_UNFOLD"
        private const val VOLUME_HOLD_TRIGGER_MS = 3_000L

        private val PROTECTED_SETTINGS_MARKERS = listOf(
            "AccessibilitySettings",
            "InstalledAppDetails",
            "SpaActivity",
            "AppInfoDashboard",
            "無障礙",
            "協助工具",
            "輔助使用",
            "Accessibility",
            "應用程式資訊",
            "App info",
        )
    }
}
