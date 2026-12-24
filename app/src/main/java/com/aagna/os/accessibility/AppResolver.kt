package com.aagna.os.accessibility

import android.content.Context

/** Deterministic natural-name app resolver (WA, Swiggy, Blinkit, Uber, PhonePe, etc.). */
object AppResolver {
    private val KNOWN_APPS: Map<String, String> = mapOf(
        "whatsapp" to "com.whatsapp",
        "wa" to "com.whatsapp",
        "instagram" to "com.instagram.android",
        "ig" to "com.instagram.android",
        "insta" to "com.instagram.android",
        "swiggy" to "in.swiggy.android",
        "blinkit" to "com.grofers.customerapp",
        "zomato" to "com.application.zomato",
        "zepto" to "com.zeptoconsumerapp",
        "uber" to "com.ubercab",
        "ola" to "com.olacabs.customer",
        "rapido" to "com.rapido.passenger",
        "phonepe" to "com.phonepe.app",
        "gpay" to "com.google.android.apps.nbu.paisa.user",
        "google pay" to "com.google.android.apps.nbu.paisa.user",
        "paytm" to "net.one97.paytm",
        "youtube" to "com.google.android.youtube",
        "yt" to "com.google.android.youtube",
        "spotify" to "com.spotify.music",
        "telegram" to "org.telegram.messenger",
        "gmail" to "com.google.android.gm",
        "maps" to "com.google.android.apps.maps",
        "chrome" to "com.android.chrome",
        "settings" to "com.android.settings",
        "camera" to "com.android.camera",
        "photos" to "com.google.android.apps.photos",
        "amazon" to "in.amazon.mShop.android.shopping",
        "flipkart" to "com.flipkart.android"
    )

    fun resolvePackage(query: String, context: Context? = null): String? {
        val clean = query.trim().lowercase()
        if (clean.isEmpty()) return null
        if (clean.contains('.')) return clean
        KNOWN_APPS[clean]?.let { return it }
        KNOWN_APPS.entries.firstOrNull { clean.contains(it.key) }?.let { return it.value }

        // Fallback: scan installed launcher labels via PackageManager
        val pm = context?.packageManager ?: return null
        return try {
            val apps = pm.getInstalledApplications(0)
            apps.firstOrNull { app ->
                val label = pm.getApplicationLabel(app).toString().lowercase()
                label == clean || label.contains(clean)
            }?.packageName
        } catch (_: Exception) {
            null
        }
    }
}
