package com.aagna.os.os

import kotlin.math.min

sealed interface FastRouteHit {
    data class DeviceControl(val command: String, val value: Int? = null) : FastRouteHit
    data class RunRoutine(val routineId: String) : FastRouteHit
    data class ReadNotifications(val appFilter: String = "") : FastRouteHit
    data class OpenApp(val appQuery: String) : FastRouteHit
    data class Navigate(val destination: String, val mode: String = "d") : FastRouteHit
    data class PlayYouTube(val query: String) : FastRouteHit
    data class SetTimer(val seconds: Int, val label: String) : FastRouteHit
    data class SetAlarm(val hour: Int, val minute: Int, val label: String) : FastRouteHit
    data class DialContact(val target: String) : FastRouteHit
}

/**
 * Pillar 3b (Aagna v4.0 Beast Mode) — Sub-15ms Local Fast-Router:
 * - Intercepts single, high-frequency OS commands locally in <15ms with ZERO LLM latency & ₹0.00 cost.
 * - Multi-step utterances ("and then", "after that", questions "?", length > 96) bypass directly
 *   to Sarvam 105B so complex cross-app workflows are never mis-routed.
 * - Integrates Personal Vault place shortcuts ("navigate home", "take me to office") and
 *   routine triggers ("morning brief", "driving mode", "focus mode", "heading home").
 */
object LocalFastRouter {

    private val MULTI_STEP_GUARD = Regex(
        """(\band\s+then\b|\bafter\s+that\b|\bthen\b|\bcompare\b|\badd\s+to\s+cart\b|\bsummarize\b|\bexplain\b|\bsearch\s+and\b|\?)""",
        RegexOption.IGNORE_CASE
    )

    private val TORCH_ON_RE = Regex("""^(?:turn\s+on|switch\s+on|enable|open)\s+(?:the\s+)?(?:torch|flashlight|flash\s*light)$""")
    private val TORCH_OFF_RE = Regex("""^(?:turn\s+off|switch\s+off|disable|close)\s+(?:the\s+)?(?:torch|flashlight|flash\s*light)$""")
    private val VOL_UP_RE = Regex("""^(?:volume\s+up|increase\s+volume|turn\s+up(?:\s+the)?\s+volume|louder)$""")
    private val VOL_DOWN_RE = Regex("""^(?:volume\s+down|decrease\s+volume|lower\s+volume|turn\s+down(?:\s+the)?\s+volume|quieter)$""")
    private val VOL_SET_RE = Regex("""^(?:set\s+)?volume\s+(?:to\s+)?(\d{1,3})\s*%?$""")
    private val MUTE_RE = Regex("""^(?:mute|mute\s+volume|mute\s+audio)$""")
    private val UNMUTE_RE = Regex("""^(?:unmute|unmute\s+volume|unmute\s+audio)$""")
    private val VIBRATE_RE = Regex("""^(?:vibrate|vibrate\s+mode|put\s+(?:phone\s+)?on\s+vibrate)$""")
    private val SILENT_RE = Regex("""^(?:silent|silent\s+mode|put\s+(?:phone\s+)?on\s+silent)$""")
    private val NORMAL_RING_RE = Regex("""^(?:ring\s+mode|normal\s+mode|unmute\s+ringer|turn\s+on\s+ringer)$""")
    private val MEDIA_TOGGLE_RE = Regex("""^(?:pause|play|resume|pause\s+music|play\s+music|stop\s+music)$""")
    private val MEDIA_NEXT_RE = Regex("""^(?:next|next\s+song|next\s+track|skip\s+song|skip\s+track)$""")
    private val MEDIA_PREV_RE = Regex("""^(?:previous|previous\s+song|previous\s+track|last\s+song)$""")
    private val LOCK_RE = Regex("""^(?:lock\s+(?:the\s+)?(?:screen|phone))$""")
    private val SCREENSHOT_RE = Regex("""^(?:take\s+(?:a\s+)?screenshot|screenshot|capture\s+screen)$""")
    private val NOTIF_SHADE_RE = Regex("""^(?:open\s+notifications|show\s+notifications|pull\s+down\s+notifications)$""")
    private val QS_SHADE_RE = Regex("""^(?:open\s+quick\s+settings|quick\s+settings)$""")
    private val READ_NOTIF_RE = Regex("""^(?:read|check|any)\s+(?:my\s+)?(?:unread\s+)?(?:(whatsapp|sms|gmail|swiggy|zomato)\s+)?(?:notifications|messages)$""")
    private val TIMER_RE = Regex("""^(?:set\s+(?:a\s+)?)?timer\s+(?:for\s+)?(\d+)\s*(sec|secs|second|seconds|min|mins|minute|minutes|hr|hrs|hour|hours)$""")
    private val ALARM_RE = Regex("""^(?:set\s+(?:an\s+)?)?alarm\s+(?:for\s+|at\s+)?(\d{1,2})(?::(\d{2}))?\s*(am|pm)?$""")
    private val NAV_RE = Regex("""^(?:navigate|directions|route|take\s+me|go)\s+(?:to\s+)?(.+)$""")
    private val YT_RE = Regex("""^(?:play\s+(.+?)\s+on\s+(?:youtube|yt)|(?:open\s+)?(?:youtube|yt)\s+(?:and\s+)?(?:search(?:\s+for)?|play)\s+(.+?)(?:\s+and\s+play(?:\s+a?\s*songs?|\s+one)?)?)$""")
    private val OPEN_APP_RE = Regex("""^(?:open|launch)\s+([a-z0-9\s]{2,28})$""")
    private val DIAL_RE = Regex("""^(?:dial|call)\s+([a-z0-9+\-\s]{2,26})$""")

    fun route(rawUtterance: String, vault: VaultSnapshot? = null): FastRouteHit? {
        val trimmed = rawUtterance.trim()
        if (trimmed.isEmpty() || trimmed.length > 96) return null
        if (MULTI_STEP_GUARD.containsMatchIn(trimmed)) return null

        val norm = trimmed.lowercase()
            .replace(Regex("[^a-z0-9:+\\s%]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        // 1. Exact/fuzzy built-in Voice Routines
        val routine = BuiltInRoutines.matchNormalized(norm)
        if (routine != null) return FastRouteHit.RunRoutine(routine.id)

        // 2. Hardware & OS controls (check torch OFF before torch ON so "torch off" never fuzzy-matches "torch on"!)
        if (TORCH_OFF_RE.matches(norm) || nearMatch(norm, "torch off", 1) || nearMatch(norm, "flashlight off", 1)) {
            return FastRouteHit.DeviceControl("torch_off")
        }
        if (TORCH_ON_RE.matches(norm) || nearMatch(norm, "torch on", 1) || nearMatch(norm, "flashlight on", 1)) {
            return FastRouteHit.DeviceControl("torch_on")
        }
        if (VOL_UP_RE.matches(norm)) return FastRouteHit.DeviceControl("volume_up")
        if (VOL_DOWN_RE.matches(norm)) return FastRouteHit.DeviceControl("volume_down")
        VOL_SET_RE.matchEntire(norm)?.let { m ->
            return FastRouteHit.DeviceControl("volume_set", m.groupValues[1].toIntOrNull()?.coerceIn(0, 100) ?: 50)
        }
        if (MUTE_RE.matches(norm)) return FastRouteHit.DeviceControl("volume_mute")
        if (UNMUTE_RE.matches(norm)) return FastRouteHit.DeviceControl("volume_unmute")
        if (VIBRATE_RE.matches(norm)) return FastRouteHit.DeviceControl("ringer_vibrate")
        if (SILENT_RE.matches(norm)) return FastRouteHit.DeviceControl("ringer_silent")
        if (NORMAL_RING_RE.matches(norm)) return FastRouteHit.DeviceControl("ringer_normal")
        if (MEDIA_TOGGLE_RE.matches(norm)) return FastRouteHit.DeviceControl("media_play_pause")
        if (MEDIA_NEXT_RE.matches(norm)) return FastRouteHit.DeviceControl("media_next")
        if (MEDIA_PREV_RE.matches(norm)) return FastRouteHit.DeviceControl("media_previous")
        if (LOCK_RE.matches(norm)) return FastRouteHit.DeviceControl("lock_screen")
        if (SCREENSHOT_RE.matches(norm)) return FastRouteHit.DeviceControl("screenshot")
        if (NOTIF_SHADE_RE.matches(norm)) return FastRouteHit.DeviceControl("notifications")
        if (QS_SHADE_RE.matches(norm)) return FastRouteHit.DeviceControl("quick_settings")

        // 3. Notification digest
        READ_NOTIF_RE.matchEntire(norm)?.let { m ->
            return FastRouteHit.ReadNotifications(m.groupValues[1])
        }

        // 4. Timers & Alarms
        TIMER_RE.matchEntire(norm)?.let { m ->
            val n = m.groupValues[1].toIntOrNull() ?: return null
            val unit = m.groupValues[2]
            val secs = when {
                unit.startsWith("h") -> n * 3600
                unit.startsWith("m") -> n * 60
                else -> n
            }
            return FastRouteHit.SetTimer(secs, "Aagna Timer")
        }
        ALARM_RE.matchEntire(norm)?.let { m ->
            var h = m.groupValues[1].toIntOrNull() ?: return null
            val minVal = m.groupValues[2].toIntOrNull() ?: 0
            val ampm = m.groupValues[3]
            if (ampm == "pm" && h in 1..11) h += 12
            if (ampm == "am" && h == 12) h = 0
            if (h in 0..23 && minVal in 0..59) {
                return FastRouteHit.SetAlarm(h, minVal, "Aagna Alarm")
            }
        }

        // 5. YouTube play / search (also catches "open yt search for X and play songs")
        YT_RE.matchEntire(norm)?.let { m ->
            val q = (m.groupValues[1].ifBlank { m.groupValues[2] }).trim()
            if (q.length >= 2) return FastRouteHit.PlayYouTube(q)
        }

        // 6. Maps Navigation (resolves Personal Vault places like "home", "office", "gym")
        NAV_RE.matchEntire(norm)?.let { m ->
            val rawDest = m.groupValues[1].trim()
            if (rawDest.length >= 2 && !rawDest.contains(" and ")) {
                val resolved = vault?.resolvePlace(rawDest)?.address ?: rawDest
                return FastRouteHit.Navigate(resolved)
            }
        }

        // 7. Dial / Call (resolves Personal Vault nicknames like "amma", "boss"; opens dialer safely)
        DIAL_RE.matchEntire(norm)?.let { m ->
            val target = m.groupValues[1].trim()
            if (target.length >= 2 && !target.contains(" and ")) {
                val resolved = vault?.resolveContact(target)?.phone ?: target
                return FastRouteHit.DialContact(resolved)
            }
        }

        // 8. Simple single-app open ("open whatsapp", "open swiggy")
        OPEN_APP_RE.matchEntire(norm)?.let { m ->
            val app = m.groupValues[1].trim()
            if (app.split(' ').size <= 3 && app != "notifications" && app != "quick settings") {
                return FastRouteHit.OpenApp(app)
            }
        }

        return null
    }

    /** Bounded Levenshtein distance <= 2 for typo/ASR tolerance on short commands. */
    private fun nearMatch(a: String, b: String, maxDist: Int = 2): Boolean {
        if (a == b) return true
        if (kotlin.math.abs(a.length - b.length) > maxDist) return false
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            var rowMin = dp[0]
            for (j in 1..b.length) {
                val temp = dp[j]
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                dp[j] = min(min(dp[j] + 1, dp[j - 1] + 1), prev + cost)
                prev = temp
                if (dp[j] < rowMin) rowMin = dp[j]
            }
            if (rowMin > maxDist) return false
        }
        return dp[b.length] <= maxDist
    }
}
