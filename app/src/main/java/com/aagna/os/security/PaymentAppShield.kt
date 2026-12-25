package com.aagna.os.security

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat

/**
 * Payment & Banking App Shield for Indian UPI/Banking apps.
 *
 * When a payment/banking app enters the foreground:
 * 1. Floating mascot overlay is hidden immediately.
 * 2. Accessibility UI-tree reads are blocked immediately (zero sensitive data captured).
 * 3. A 1-tap notification offers "Pause Accessibility" (`disableSelf()`) so strict
 *    banking/UPI apps (PhonePe, GPay, HDFC, SBI YONO, Paytm, BHIM) stop warning
 *    "Uninstall this app / Accessibility detected".
 *
 * After `disableSelf()`, a second notification opens Accessibility Settings in 1 tap
 * so the user can re-enable Aagna right after paying.
 */
object PaymentAppShield {

    const val ACTION_PAUSE_FOR_PAYMENT = "com.aagna.os.action.PAUSE_FOR_PAYMENT"
    const val CHANNEL_ID = "aagna_payment_shield"
    const val NOTIF_ID_ACTIVE = 4010
    const val NOTIF_ID_PAUSED = 4011

    val BANKING_AND_UPI_PACKAGES: Set<String> = setOf(
        "com.phonepe.app",
        "com.google.android.apps.nbu.paisa.user",
        "net.one97.paytm",
        "in.org.npci.upiapp",
        "com.dreamplug.androidapp",
        "com.mobikwik_new",
        "com.freecharge.android",
        "com.bharatpe.app",
        "com.naviapp",
        "com.jupiter.app",
        "com.fi.money",
        "com.slice.pay",
        "com.myairtelapp",
        "com.sbi.lotusintouch",
        "com.sbi.SBIFreedomPlus",
        "com.snapwork.hdfc",
        "com.csam.icici.bank.imobile",
        "com.axis.mobile",
        "com.msf.kbank.mobile",
        "com.indusind.indusmobile",
        "com.Version1",
        "com.bankofbaroda.mconnect",
        "com.canarabank.mobility",
        "com.infrasoft.uboi",
        "com.fedmobile",
        "com.idfcfirstbank.optimus",
        "com.yesbank.yesmobile",
        "com.zerodha.kite3",
        "com.nextbillion.groww",
        "in.upstox.app"
    )

    private val SENSITIVE_ACTIVITY_HINTS = listOf(
        "upi",
        "payment",
        "payments",
        "npci",
        "pinentry",
        "mpin",
        "clactivity",
        "checkout",
        "netbanking",
        "cardentry"
    )

    fun isProtectedApp(packageName: String?, activityName: String? = null): Boolean {
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isEmpty()) return false
        if (BANKING_AND_UPI_PACKAGES.contains(pkg)) return true
        val act = activityName?.lowercase().orEmpty()
        return act.isNotEmpty() && SENSITIVE_ACTIVITY_HINTS.any { act.contains(it) }
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "Aagna Payment Shield",
                        NotificationManager.IMPORTANCE_HIGH
                    ).apply {
                        description = "Protects banking & UPI apps by hiding overlay and offering 1-tap pause."
                    }
                )
            }
        }
    }

    fun showShieldActiveNotification(context: Context, packageName: String, pauseIntent: Intent) {
        try {
            ensureChannel(context)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val pausePi = PendingIntent.getService(
                context,
                NOTIF_ID_ACTIVE,
                pauseIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val appShort = packageName.substringAfterLast('.').replaceFirstChar { it.uppercase() }
            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setContentTitle("Aagna Payment Shield Active")
                .setContentText("Overlay & reading paused for $appShort. Tap to pause Accessibility.")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pausePi)
                .addAction(android.R.drawable.ic_media_pause, "Pause Accessibility", pausePi)
                .build()
            nm.notify(NOTIF_ID_ACTIVE, notif)
        } catch (_: Exception) {}
    }

    fun showPausedForPaymentNotification(context: Context) {
        try {
            ensureChannel(context)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIF_ID_ACTIVE)
            val settingsIntent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val pi = PendingIntent.getActivity(
                context,
                NOTIF_ID_PAUSED,
                settingsIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                .setContentTitle("Aagna Paused for Safe Payments")
                .setContentText("Finish paying, then tap here to re-enable Aagna.")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .addAction(android.R.drawable.ic_media_play, "Re-enable", pi)
                .build()
            nm.notify(NOTIF_ID_PAUSED, notif)
        } catch (_: Exception) {}
    }

    fun clearActiveNotification(context: Context) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIF_ID_ACTIVE)
        } catch (_: Exception) {}
    }
}
