package com.aagna.os.accessibility

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings

/**
 * Tier-1 Native Android Intent & Deep-Link Skill Engine.
 * Executes common phone tasks deterministically in <300 ms instead of fumbling through fragile UI taps.
 */
object SkillIntents {

    fun safeLaunch(context: Context, intent: Intent, fallback: (() -> Intent)? = null): Boolean {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.resolveActivity(context.packageManager) != null) {
            return runCatching { context.startActivity(intent); true }.getOrDefault(false)
        }
        val fb = fallback?.invoke()?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        return fb != null &&
            fb.resolveActivity(context.packageManager) != null &&
            runCatching { context.startActivity(fb); true }.getOrDefault(false)
    }

    /** YouTube search results inside com.google.android.youtube (pair with 1 organic video tap). */
    fun youtubeSearch(query: String): Intent {
        val uri = Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(query.trim())}")
        return Intent(Intent.ACTION_VIEW, uri).setPackage("com.google.android.youtube")
    }

    fun youtubeSearchBrowserFallback(query: String): Intent {
        val uri = Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(query.trim())}")
        return Intent(Intent.ACTION_VIEW, uri)
    }

    /** WhatsApp Click-to-Chat draft (NEVER auto-sends; always stops at sarvam-prism Safety Gate). */
    fun whatsappDraft(rawPhone: String?, message: String, pkg: String = "com.whatsapp"): Intent {
        val digits = rawPhone?.replace(Regex("[^0-9]"), "")?.trimStart('0').orEmpty()
        val intl = when {
            digits.length == 10 -> "91$digits"
            digits.length >= 11 -> digits
            else -> ""
        }
        val encoded = Uri.encode(message)
        val uri = if (intl.isNotEmpty()) {
            Uri.parse("https://wa.me/$intl?text=$encoded")
        } else {
            Uri.parse("https://wa.me/?text=$encoded")
        }
        return Intent(Intent.ACTION_VIEW, uri).setPackage(pkg)
    }

    /** Safe phone dialer (pre-fills number without auto-calling). */
    fun dialNumber(phone: String): Intent =
        Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(phone.trim())}"))

    /** Google Maps navigation (mode: "d"=driving, "l"=two-wheeler India, "w"=walk, "b"=bike). */
    fun mapsNavigate(destination: String, mode: String = "d"): Intent {
        val safeMode = if (mode in setOf("d", "l", "w", "b")) mode else "d"
        val uri = Uri.parse("google.navigation:q=${Uri.encode(destination.trim())}&mode=$safeMode")
        return Intent(Intent.ACTION_VIEW, uri).setPackage("com.google.android.apps.maps")
    }

    fun setAlarm(hour24: Int, minute: Int, label: String): Intent =
        Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour24.coerceIn(0, 23))
            putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
            putExtra(AlarmClock.EXTRA_MESSAGE, label.ifBlank { "Aagna Alarm" })
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        }

    fun setTimer(seconds: Int, label: String): Intent =
        Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds.coerceAtLeast(1))
            putExtra(AlarmClock.EXTRA_MESSAGE, label.ifBlank { "Aagna Timer" })
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        }

    fun musicPlayFromSearch(query: String, pkg: String = "com.spotify.music"): Intent =
        Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
            setPackage(pkg)
            putExtra(SearchManager.QUERY, query.trim())
        }

    fun webSearch(query: String): Intent =
        Intent(Intent.ACTION_WEB_SEARCH).apply {
            putExtra(SearchManager.QUERY, query.trim())
            setPackage("com.android.chrome")
        }

    fun webSearchFallback(query: String): Intent =
        Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=${Uri.encode(query.trim())}"))

    fun openSetting(target: String): Intent = when (target.lowercase().trim()) {
        "wifi" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_WIFI)
        } else {
            Intent(Settings.ACTION_WIFI_SETTINGS)
        }
        "internet" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
        } else {
            Intent(Settings.ACTION_WIRELESS_SETTINGS)
        }
        "volume" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_VOLUME)
        } else {
            Intent(Settings.ACTION_SOUND_SETTINGS)
        }
        "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
        else -> Intent(Settings.ACTION_SETTINGS)
    }

    /** Resolve contact phone number by display name when READ_CONTACTS is granted. */
    fun lookupContactPhone(context: Context, nameQuery: String): Pair<String, String>? {
        val clean = nameQuery.trim()
        if (clean.isEmpty()) return null
        return runCatching {
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
                arrayOf("%$clean%"),
                null
            )?.use { cursor ->
                var bestMatch: Pair<String, String>? = null
                while (cursor.moveToNext()) {
                    val disp = cursor.getString(0)?.trim().orEmpty()
                    val num = cursor.getString(1)?.trim().orEmpty()
                    if (num.isNotEmpty()) {
                        if (disp.equals(clean, ignoreCase = true)) return disp to num
                        if (bestMatch == null) bestMatch = disp to num
                    }
                }
                bestMatch
            }
        }.getOrNull()
    }
}
