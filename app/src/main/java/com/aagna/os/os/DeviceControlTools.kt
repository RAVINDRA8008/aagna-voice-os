package com.aagna.os.os

import android.accessibilityservice.AccessibilityService
import android.app.NotificationManager
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import com.aagna.os.accessibility.AagnaAccessibilityService

/**
 * Pillar 3a (Aagna v4.0 Beast Mode) — Non-Root Hardware & OS Device Controls:
 * - Flashlight / Torch on/off via CameraManager.setTorchMode (cached rear flash camera ID)
 * - Volume Up / Down / Mute / Unmute / Set % via AudioManager
 * - Ringer Mode Vibrate / Silent / Normal (guarded by NotificationManager.isNotificationPolicyAccessGranted)
 * - Media Play / Pause / Next / Previous via paired ACTION_DOWN + ACTION_UP KeyEvents
 * - Global Accessibility actions: Lock Screen (API 28+), Screenshot (API 28+), Notifications, Quick Settings
 * - Every hardware call is wrapped against SecurityException / CameraAccessException across OEMs
 */
class DeviceControlTools(context: Context) {
    private val appContext = context.applicationContext
    private val audio = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    @Volatile private var cachedFlashCameraId: String? = null

    fun execute(command: String, value: Int? = null): Pair<Boolean, String> {
        return when (command.trim().lowercase()) {
            "torch_on", "flashlight_on" -> setTorch(true)
            "torch_off", "flashlight_off" -> setTorch(false)
            "volume_up" -> adjustVolume(AudioManager.ADJUST_RAISE, "Volume increased")
            "volume_down" -> adjustVolume(AudioManager.ADJUST_LOWER, "Volume decreased")
            "volume_mute", "mute" -> adjustVolume(AudioManager.ADJUST_MUTE, "Audio muted")
            "volume_unmute", "unmute" -> adjustVolume(AudioManager.ADJUST_UNMUTE, "Audio unmuted")
            "volume_set" -> setVolumePercent(value ?: 50)
            "ringer_vibrate", "vibrate" -> setRinger(AudioManager.RINGER_MODE_VIBRATE, "Switched to vibrate mode")
            "ringer_silent", "silent" -> setRinger(AudioManager.RINGER_MODE_SILENT, "Switched to silent mode")
            "ringer_normal", "ring" -> setRinger(AudioManager.RINGER_MODE_NORMAL, "Ringer set to normal")
            "media_play_pause", "media_pause", "media_play" -> sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, "Toggled media playback")
            "media_next", "next_track" -> sendMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT, "Skipped to next track")
            "media_previous", "previous_track" -> sendMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS, "Playing previous track")
            "lock_screen" -> performGlobal(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN else -1,
                "Screen locked"
            )
            "screenshot", "take_screenshot" -> performGlobal(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT else -1,
                "Screenshot captured"
            )
            "notifications", "open_notifications" -> performGlobal(
                AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS,
                "Opened notifications"
            )
            "quick_settings", "open_quick_settings" -> performGlobal(
                AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS,
                "Opened quick settings"
            )
            else -> false to "Unknown device control: $command"
        }
    }

    fun setTorch(on: Boolean): Pair<Boolean, String> {
        return try {
            val id = findFlashCameraId() ?: return false to "No rear flashlight found on this device"
            cameraManager.setTorchMode(id, on)
            true to if (on) "Flashlight turned on" else "Flashlight turned off"
        } catch (e: Exception) {
            false to "Flashlight unavailable right now"
        }
    }

    private fun findFlashCameraId(): String? {
        cachedFlashCameraId?.let { return it }
        return try {
            val id = cameraManager.cameraIdList.firstOrNull { cid ->
                val chars = cameraManager.getCameraCharacteristics(cid)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                hasFlash && facing == CameraCharacteristics.LENS_FACING_BACK
            } ?: cameraManager.cameraIdList.firstOrNull { cid ->
                cameraManager.getCameraCharacteristics(cid)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
            cachedFlashCameraId = id
            id
        } catch (_: Exception) {
            null
        }
    }

    private fun adjustVolume(direction: Int, successMsg: String): Pair<Boolean, String> {
        return try {
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
            true to successMsg
        } catch (_: Exception) {
            false to "Could not adjust volume"
        }
    }

    private fun setVolumePercent(percent: Int): Pair<Boolean, String> {
        return try {
            val clamped = percent.coerceIn(0, 100)
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val target = (max * clamped) / 100
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
            true to "Volume set to $clamped%"
        } catch (_: Exception) {
            false to "Could not set volume"
        }
    }

    private fun setRinger(mode: Int, successMsg: String): Pair<Boolean, String> {
        if (mode == AudioManager.RINGER_MODE_SILENT && !nm.isNotificationPolicyAccessGranted) {
            return false to "Grant Do Not Disturb access in Aagna settings for silent mode"
        }
        return try {
            audio.ringerMode = mode
            true to successMsg
        } catch (_: SecurityException) {
            false to "Grant Do Not Disturb access in Aagna settings to change ringer mode"
        } catch (_: Exception) {
            false to "Could not change ringer mode"
        }
    }

    private fun sendMediaKey(keyCode: Int, successMsg: String): Pair<Boolean, String> {
        return try {
            val now = SystemClock.uptimeMillis()
            audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            audio.dispatchMediaKeyEvent(KeyEvent(now, now + 15L, KeyEvent.ACTION_UP, keyCode, 0))
            true to successMsg
        } catch (_: Exception) {
            false to "Could not control media playback"
        }
    }

    private fun performGlobal(actionId: Int, successMsg: String): Pair<Boolean, String> {
        if (actionId < 0) return false to "This action requires Android 9 or newer"
        val a11y = AagnaAccessibilityService.instance
            ?: return false to "Enable Aagna Accessibility Service first"
        val ok = a11y.performGlobalAction(actionId)
        return ok to if (ok) successMsg else "Could not perform system action"
    }
}
