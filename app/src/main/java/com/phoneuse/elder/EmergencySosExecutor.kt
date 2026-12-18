package com.phoneuse.elder

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.telephony.SmsManager
import android.util.Log
import com.phoneuse.app.AppGraph
import com.phoneuse.service.PhoneUseAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Highest-priority 100% offline Emergency SOS executor (zero LLM / zero internet required).
 *
 * Triggered immediately when:
 * 1. The elder presses the red **「緊急求救」** button, OR
 * 2. Offline speech transcription matches any Mandarin/Taiwanese emergency keyword in [EmergencyDetector].
 *
 * Actions performed:
 * 1. Max-volume slow Taiwan Mandarin TTS announcement: 「正在幫您聯絡家人並發送定位」 + emergency haptic alert.
 * 2. Fetches best GPS/Network coordinates (`LocationManager`) and sends multipart SMS with a Google Maps link
 *    to all configured emergency contacts (`SmsManager`).
 * 3. Automatically enables hands-free speakerphone (including Android 12+ `setCommunicationDevice` + post-dial
 *    retries for Samsung Galaxy Z Flip 5G One UI) and directly calls Emergency Contact 1 (`Intent.ACTION_CALL`,
 *    with automatic fallback to `Intent.ACTION_DIAL` + Accessibility auto-tap if direct call permission is blocked).
 */
object EmergencySosExecutor {
    private const val TAG = "EmergencySos"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _lastStatus = MutableStateFlow<String?>(null)
    val lastStatus: StateFlow<String?> = _lastStatus.asStateFlow()

    fun trigger(context: Context, triggerReason: String) {
        val app = context.applicationContext
        scope.launch {
            execute(app, triggerReason)
        }
    }

    suspend fun execute(context: Context, triggerReason: String) {
        val app = context.applicationContext
        Log.w(TAG, "EMERGENCY SOS TRIGGERED: $triggerReason")

        // Immediately stop any in-flight LLM agent loop so nothing interferes with the emergency call.
        runCatching { AppGraph.runner.stop() }

        val config = ElderConfigStore.current(app)
        val contacts = config.allContacts
        val primary = config.primaryContact

        ElderTts.playEmergencyCue(app)

        if (contacts.isEmpty()) {
            val warning = "尚未設定緊急聯絡人電話，為您開啟緊急撥號畫面，請家人盡快到右上角齒輪設定電話號碼。"
            _lastStatus.value = warning
            ElderTts.speakAndAwait(app, warning, maxVolume = true, timeoutMs = 6_000L)
            openDialerFallback(app, "119", autoTapDial = false)
            return
        }

        val announcement = "正在幫您聯絡家人並發送定位"
        _lastStatus.value = "緊急求救中：正在撥打給 ${primary?.name ?: "家人"} 並發送定位簡訊…"

        // Start fetching fresh/last-known GPS in parallel while TTS announces at max volume.
        val locationJob = scope.launch(Dispatchers.IO) {
            val loc = obtainBestLocation(app)
            sendEmergencySmsToAll(app, contacts, loc, triggerReason)
        }

        // Speak announcement at max volume (capped wait 4.2s so dialing starts promptly!)
        ElderTts.speakAndAwait(app, announcement, maxVolume = true, timeoutMs = 4_200L)

        // Place direct hands-free speakerphone call to Primary Contact
        if (primary != null) {
            placeSpeakerphoneCall(app, primary)
        }

        locationJob.join()
    }

    @SuppressLint("MissingPermission")
    private suspend fun obtainBestLocation(context: Context): Location? {
        val hasFine = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return null

        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val providers = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER,
        )

        var bestLast: Location? = null
        for (p in providers) {
            val loc = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
            if (bestLast == null || loc.time > bestLast.time) {
                bestLast = loc
            }
        }

        // If last known location is recent (< 3 minutes), return immediately; otherwise request a quick 2.5s fix.
        val now = System.currentTimeMillis()
        if (bestLast != null && (now - bestLast.time) < 3 * 60 * 1000L) {
            return bestLast
        }

        val activeProvider = when {
            hasFine && runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false) ->
                LocationManager.GPS_PROVIDER
            runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false) ->
                LocationManager.NETWORK_PROVIDER
            else -> null
        }

        if (activeProvider != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val fresh = withTimeoutOrNull(2_500L) {
                suspendCancellableCoroutine<Location?> { cont ->
                    val signal = CancellationSignal()
                    cont.invokeOnCancellation { signal.cancel() }
                    runCatching {
                        lm.getCurrentLocation(
                            activeProvider,
                            signal,
                            context.mainExecutor,
                        ) { loc ->
                            if (cont.isActive) cont.resume(loc)
                        }
                    }.onFailure {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            }
            if (fresh != null) return fresh
        }

        return bestLast
    }

    private fun sendEmergencySmsToAll(
        context: Context,
        contacts: List<EmergencyContact>,
        location: Location?,
        triggerReason: String,
    ) {
        if (context.checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "SEND_SMS permission not granted; skipping SMS")
            return
        }
        val timeStr = SimpleDateFormat("MM/dd HH:mm", Locale.TAIWAN).format(Date())
        val mapPart = if (location != null) {
            val lat = String.format(Locale.US, "%.6f", location.latitude)
            val lng = String.format(Locale.US, "%.6f", location.longitude)
            "最後定位： https://maps.google.com/?q=$lat,$lng"
        } else {
            "（目前無法取得 GPS 定位，請立即回電確認狀況）"
        }
        val message = "【緊急求救】爸爸於 $timeStr 觸發求救（原因：$triggerReason）！請立即確認狀況！\n$mapPart"

        val smsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(SmsManager::class.java)
        } else {
            @Suppress("DEPRECATION")
            SmsManager.getDefault()
        } ?: return

        for (c in contacts) {
            runCatching {
                val parts = smsManager.divideMessage(message)
                if (parts.size > 1) {
                    smsManager.sendMultipartTextMessage(c.normalizedPhone, null, parts, null, null)
                } else {
                    smsManager.sendTextMessage(c.normalizedPhone, null, message, null, null)
                }
                Log.i(TAG, "Sent emergency SMS to ${c.name} (${c.normalizedPhone})")
            }.onFailure { e ->
                Log.e(TAG, "Failed to send emergency SMS to ${c.normalizedPhone}", e)
            }
        }
    }

    private fun placeSpeakerphoneCall(context: Context, contact: EmergencyContact) {
        val number = contact.normalizedPhone
        val hasCallPerm = context.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED

        enableSpeakerphone(context)

        var callStarted = false
        if (hasCallPerm) {
            val callIntent = Intent(Intent.ACTION_CALL, Uri.parse("tel:${Uri.encode(number)}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                // Samsung / Android Telecom extra to request speakerphone immediately from dialer start
                putExtra("android.telecom.extra.START_CALL_WITH_SPEAKERPHONE", true)
            }
            callStarted = runCatching {
                val starter: Context = PhoneUseAccessibilityService.instance ?: context
                starter.startActivity(callIntent)
                true
            }.getOrElse { e ->
                Log.e(TAG, "ACTION_CALL failed, falling back to ACTION_DIAL", e)
                false
            }
        }

        if (!callStarted) {
            openDialerFallback(context, number, autoTapDial = true)
        }

        // Samsung One UI (Galaxy Z Flip 5G) often resets audio routing right when Telecom transitions to IN_CALL.
        // Re-assert speakerphone at 1.2s, 2.8s, and 4.5s so hands-free speakerphone is guaranteed to engage!
        scope.launch {
            for (waitMs in listOf(1_200L, 1_600L, 1_700L)) {
                delay(waitMs)
                enableSpeakerphone(context)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun enableSpeakerphone(context: Context) {
        runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val maxCallVol = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
            if (maxCallVol > 0) {
                am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, maxCallVol, 0)
            }
            am.isSpeakerphoneOn = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val speaker = am.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                }
                if (speaker != null) {
                    am.setCommunicationDevice(speaker)
                }
            }
        }.onFailure {
            Log.w(TAG, "enableSpeakerphone warning: ${it.message}")
        }
    }

    /**
     * Dual-safety fallback if `CALL_PHONE` was denied or restricted by OEM security: opens `ACTION_DIAL`
     * with the number pre-filled and uses `PhoneUseAccessibilityService` to auto-tap the Dial/Call button.
     */
    private fun openDialerFallback(context: Context, number: String, autoTapDial: Boolean) {
        runCatching {
            val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(number)}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val starter: Context = PhoneUseAccessibilityService.instance ?: context
            starter.startActivity(dialIntent)
            if (autoTapDial) {
                scope.launch {
                    delay(1_100L)
                    autoTapDialButtonIfPresent()
                    delay(1_500L)
                    enableSpeakerphone(context)
                }
            }
        }
    }

    private fun autoTapDialButtonIfPresent() {
        val svc = PhoneUseAccessibilityService.instance ?: return
        val root = runCatching { svc.rootInActiveWindow }.getOrNull() ?: return
        val dialLabels = listOf("通話", "撥號", "撥出", "呼叫", "Call", "Dial", "통화")
        val stack = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            val node = stack.removeFirst()
            val desc = node.contentDescription?.toString().orEmpty()
            val txt = node.text?.toString().orEmpty()
            val id = node.viewIdResourceName.orEmpty()
            val matches = dialLabels.any { desc.contains(it, ignoreCase = true) || txt.equals(it, ignoreCase = true) } ||
                id.contains("dialButton", ignoreCase = true) ||
                id.contains("floating_call_button", ignoreCase = true)
            if (matches && node.isClickable) {
                node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
                return
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { stack.add(it) }
            }
        }
    }
}
