package com.aagna.os.accessibility

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Build

data class InstalledApp(
    val label: String,
    val normalizedLabel: String,
    val packageName: String,
    val componentName: ComponentName
)

/**
 * Dynamic Installed-App Discovery engine for Android 8-15:
 * Discovers EVERY launcher app installed on the user's phone via
 * ACTION_MAIN + CATEGORY_LAUNCHER (<queries> declared in AndroidManifest.xml)
 * and resolves fuzzy voice/Indic queries (e.g., "sviggy", "zomatto", "flipkart", "uberr").
 */
class AppRegistry(private val context: Context) {
    private val pm = context.packageManager
    @Volatile private var cache: List<InstalledApp> = emptyList()

    fun refresh(): List<InstalledApp> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved: List<ResolveInfo> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(
                intent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        }

        val apps = resolved.mapNotNull { ri ->
            val ai = ri.activityInfo ?: return@mapNotNull null
            if (ai.packageName == context.packageName) return@mapNotNull null
            val label = ri.loadLabel(pm).toString().trim()
            if (label.isEmpty()) return@mapNotNull null
            InstalledApp(
                label = label,
                normalizedLabel = normalize(label),
                packageName = ai.packageName,
                componentName = ComponentName(ai.packageName, ai.name)
            )
        }.distinctBy { it.packageName }
            .sortedBy { it.normalizedLabel }

        cache = apps
        return apps
    }

    /** Fuzzy match for voice / Indic-romanized queries across ALL installed apps. */
    fun resolve(query: String, minScore: Double = 0.58): InstalledApp? {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return null
        val q = normalize(trimmed)
        val apps = cache.ifEmpty { refresh() }

        // 1. Exact label or package name match
        apps.firstOrNull {
            it.normalizedLabel == q || it.packageName.equals(trimmed, ignoreCase = true)
        }?.let { return it }

        // 2. Common Indian / voice aliases
        val alias = ALIASES[q]
        if (alias != null) {
            apps.firstOrNull { it.normalizedLabel == alias || it.packageName.contains(alias, true) }
                ?.let { return it }
        }

        // 3. Substring / prefix match (prefer closest length)
        apps.filter { it.normalizedLabel.contains(q) || q.contains(it.normalizedLabel) }
            .minByOrNull { kotlin.math.abs(it.normalizedLabel.length - q.length) }
            ?.let { return it }

        // 4. Normalized Levenshtein similarity
        return apps.maxByOrNull { similarity(q, it.normalizedLabel) }
            ?.takeIf { similarity(q, it.normalizedLabel) >= minScore }
    }

    fun launch(query: String): Pair<Boolean, InstalledApp?> {
        val app = resolve(query) ?: refresh().let { resolve(query) } ?: return false to null
        val ok = launchApp(app)
        return ok to app
    }

    fun launchApp(app: InstalledApp): Boolean {
        val explicit = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            component = app.componentName
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
        }
        if (runCatching { context.startActivity(explicit) }.isSuccess) return true
        val fallback = pm.getLaunchIntentForPackage(app.packageName) ?: return false
        fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(fallback) }.isSuccess
    }

    /** Compact app directory injected into the planner prompt so it knows real installed apps. */
    fun toPromptDirectory(maxApps: Int = 80): String {
        val apps = cache.ifEmpty { refresh() }
        if (apps.isEmpty()) return "(no launcher apps discovered)"
        return apps.take(maxApps).joinToString(", ") { it.label }
    }

    private fun normalize(s: String): String =
        s.lowercase().replace(Regex("[^a-z0-9]"), "")

    private fun similarity(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = i - 1
            dp[0] = i
            for (j in 1..b.length) {
                val cur = dp[j]
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + cost)
                prev = cur
            }
        }
        return 1.0 - dp[b.length].toDouble() / maxOf(a.length, b.length)
    }

    companion object {
        private val ALIASES = mapOf(
            "yt" to "youtube",
            "wa" to "whatsapp",
            "insta" to "instagram",
            "gpay" to "gpay",
            "googlepay" to "gpay",
            "maps" to "maps",
            "googlemaps" to "maps",
            "mail" to "gmail",
            "calc" to "calculator",
            "cam" to "camera",
            "msgs" to "messages",
            "sms" to "messages"
        )
    }
}
