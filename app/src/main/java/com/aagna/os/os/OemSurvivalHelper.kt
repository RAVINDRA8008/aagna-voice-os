package com.aagna.os.os

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import java.util.Locale

data class OemSurvivalProfile(
    val brandLabel: String,
    val severity: String,
    val steps: List<String>,
    val deepLinkIntents: List<Intent>
)

/**
 * v7.0 Indian OEM Background Survival & Health Watchdog:
 * Detects Xiaomi (MIUI/HyperOS), OnePlus (OxygenOS), Realme/Oppo (ColorOS), Vivo/iQOO (FuntouchOS),
 * and Samsung (OneUI), providing 1-tap safe deep-links (with App Info fallback) so Aagna never gets killed.
 */
object OemSurvivalHelper {

    fun detectProfile(context: Context): OemSurvivalProfile {
        val mfr = Build.MANUFACTURER.orEmpty().lowercase(Locale.US)
        val pkg = context.packageName
        return when {
            mfr.contains("xiaomi") || mfr.contains("redmi") || mfr.contains("poco") -> OemSurvivalProfile(
                brandLabel = "Xiaomi / Redmi / POCO (MIUI / HyperOS)",
                severity = "High Background Restriction",
                steps = listOf(
                    "1. Enable Background Autostart for Aagna",
                    "2. Set Battery Saver -> No restrictions",
                    "3. Lock Aagna in Recents so Security app never kills it"
                ),
                deepLinkIntents = listOf(
                    Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
                    Intent("miui.intent.action.APP_PERM_EDITOR").putExtra("extra_pkgname", pkg)
                )
            )
            mfr.contains("oneplus") -> OemSurvivalProfile(
                brandLabel = "OnePlus (OxygenOS)",
                severity = "High Background Restriction",
                steps = listOf(
                    "1. Battery -> Don't optimize / Allow background activity",
                    "2. Enable Auto-launch for Aagna",
                    "3. Lock Aagna in Recents"
                ),
                deepLinkIntents = listOf(
                    Intent().setComponent(ComponentName("com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"))
                )
            )
            mfr.contains("realme") || mfr.contains("oppo") -> OemSurvivalProfile(
                brandLabel = "Realme / Oppo (ColorOS / Realme UI)",
                severity = "Moderate-High Restriction",
                steps = listOf(
                    "1. App Battery Management -> Allow auto-launch & background activity",
                    "2. Disable App Quick Freeze for Aagna",
                    "3. Allow display pop-up windows in background"
                ),
                deepLinkIntents = listOf(
                    Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")),
                    Intent().setComponent(ComponentName("com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity"))
                )
            )
            mfr.contains("vivo") || mfr.contains("iqoo") -> OemSurvivalProfile(
                brandLabel = "Vivo / iQOO (FuntouchOS / OriginOS)",
                severity = "Moderate Restriction",
                steps = listOf(
                    "1. Enable Autostart for Aagna",
                    "2. Battery -> Allow high background power consumption"
                ),
                deepLinkIntents = listOf(
                    Intent().setComponent(ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity")),
                    Intent().setComponent(ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"))
                )
            )
            mfr.contains("samsung") -> OemSurvivalProfile(
                brandLabel = "Samsung (OneUI)",
                severity = "High Background Restriction",
                steps = listOf(
                    "1. App Info -> Battery -> Unrestricted",
                    "2. Device Care -> Battery -> Never sleeping apps -> Add Aagna"
                ),
                deepLinkIntents = emptyList()
            )
            else -> OemSurvivalProfile(
                brandLabel = "${Build.MANUFACTURER.ifBlank { "Android" }} (${Build.MODEL})",
                severity = "Standard Android",
                steps = listOf(
                    "1. Battery -> Unrestricted for Aagna",
                    "2. Keep Aagna notification channel enabled"
                ),
                deepLinkIntents = emptyList()
            )
        }
    }

    /** Safely opens the first resolvable OEM Autostart/Battery screen, falling back to App Details. */
    fun openOemSurvivalSettings(context: Context) {
        val profile = detectProfile(context)
        val pm = context.packageManager
        for (intent in profile.deepLinkIntents) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (intent.resolveActivity(pm) != null) {
                try {
                    context.startActivity(intent)
                    return
                } catch (_: Exception) {}
            }
        }
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try { context.startActivity(fallback) } catch (_: Exception) {}
    }

    /** Checks FGS notification channel health + battery exemption status. */
    fun healthSummary(context: Context): String {
        val notifOk = NotificationManagerCompat.from(context).areNotificationsEnabled()
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val batOk = pm?.isIgnoringBatteryOptimizations(context.packageName) == true
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val chanMuted = nm?.getNotificationChannel("aagna_voice_os")?.importance == NotificationManager.IMPORTANCE_NONE
        return when {
            !notifOk || chanMuted -> "Notifications muted — tap to repair so Android never kills Aagna"
            !batOk -> "Battery saver active — tap OEM Survival to keep wake-word alive"
            else -> "Healthy · Ready for 24/7 companion & wake-word"
        }
    }
}
