package com.aagna.os.os

import android.app.Notification
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

data class UnreadDigestItem(
    val key: String,
    val packageName: String,
    val appLabel: String,
    val sender: String,
    val message: String,
    val timestampMs: Long,
    val canDirectReply: Boolean
)

/**
 * Pillar 2b (Aagna v4.0 Beast Mode) — Notification Intelligence & Direct Background Reply:
 * - Captures incoming unread notifications from WhatsApp, SMS, Gmail, Swiggy, Zomato, Telegram, etc.
 * - Privacy-first local filtering: skips FLAG_GROUP_SUMMARY, redacts/excludes OTPs, banking alerts,
 *   and UPI alerts locally so sensitive financial/auth codes NEVER reach any cloud LLM.
 * - Extracts RemoteInput actions so Aagna can reply to WhatsApp/SMS in the background WITHOUT
 *   even opening the messaging app!
 */
class AagnaNotificationListener : NotificationListenerService() {

    private data class ReplyActionHandle(
        val item: UnreadDigestItem,
        val action: Notification.Action,
        val remoteInput: RemoteInput
    )

    override fun onListenerConnected() {
        super.onListenerConnected()
        isConnected = true
        try {
            activeNotifications?.forEach { ingest(it) }
        } catch (_: Exception) {}
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        isConnected = false
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn != null) ingest(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        replyHandles.remove(sbn.key)
        digestItems.removeAll { it.key == sbn.key }
    }

    private fun ingest(sbn: StatusBarNotification) {
        val pkg = sbn.packageName ?: return
        if (pkg == packageName || pkg == "android" || pkg == "com.android.systemui") return

        val n = sbn.notification ?: return
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        if ((n.flags and Notification.FLAG_ONGOING_EVENT) != 0) return

        val extras = n.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim().orEmpty()
        if (title.isBlank() && text.isBlank()) return

        // Privacy firewall: NEVER ingest OTPs, bank alerts, or Android 15 redacted sensitive content
        val combined = "$title $text"
        if (SENSITIVE_LOCAL_REGEX.containsMatchIn(combined)) return

        val appLabel = KNOWN_APPS[pkg] ?: pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() }
        val replyPair = findReplyAction(n)

        val item = UnreadDigestItem(
            key = sbn.key,
            packageName = pkg,
            appLabel = appLabel,
            sender = title.ifBlank { appLabel }.take(48),
            message = text.take(220),
            timestampMs = sbn.postTime,
            canDirectReply = replyPair != null
        )

        digestItems.removeAll { it.key == sbn.key }
        digestItems.add(0, item)
        while (digestItems.size > MAX_DIGEST_ITEMS) {
            digestItems.removeAt(digestItems.lastIndex)
        }

        if (replyPair != null) {
            replyHandles[sbn.key] = ReplyActionHandle(item, replyPair.first, replyPair.second)
        } else {
            replyHandles.remove(sbn.key)
        }
    }

    private fun findReplyAction(notification: Notification): Pair<Notification.Action, RemoteInput>? {
        val actions = notification.actions ?: return null
        for (act in actions) {
            val inputs = act.remoteInputs ?: continue
            val freeForm = inputs.firstOrNull { it.allowFreeFormInput }
            if (freeForm != null && act.actionIntent != null) {
                return act to freeForm
            }
        }
        return null
    }

    companion object {
        @Volatile var isConnected: Boolean = false
            private set

        private const val MAX_DIGEST_ITEMS = 30
        private val digestItems = CopyOnWriteArrayList<UnreadDigestItem>()
        private val replyHandles = ConcurrentHashMap<String, ReplyActionHandle>()

        private val KNOWN_APPS = mapOf(
            "com.whatsapp" to "WhatsApp",
            "com.whatsapp.w4b" to "WhatsApp Business",
            "com.google.android.apps.messaging" to "Messages",
            "com.google.android.gm" to "Gmail",
            "org.telegram.messenger" to "Telegram",
            "com.instagram.android" to "Instagram",
            "in.swiggy.android" to "Swiggy",
            "com.application.zomato" to "Zomato",
            "com.grofers.customerapp" to "Blinkit",
            "com.zeptoconsumerapp" to "Zepto"
        )

        private val SENSITIVE_LOCAL_REGEX = Regex(
            """\b(otp|one[\s-]?time[\s-]?password|verification\s*code|cvv|mpin|upi\s*pin|debited|credited|a/c\s*xx|acct\s*xx|bank\s*alert|sensitive\s*notification\s*content\s*hidden)\b""",
            RegexOption.IGNORE_CASE
        )

        fun isPermissionGranted(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ).orEmpty()
            return enabled.contains(context.packageName)
        }

        fun getUnreadDigest(appFilter: String = "", limit: Int = 8): List<UnreadDigestItem> {
            val f = appFilter.trim().lowercase()
            val list = if (f.isEmpty()) {
                digestItems.toList()
            } else {
                digestItems.filter {
                    it.appLabel.lowercase().contains(f) ||
                        it.sender.lowercase().contains(f) ||
                        it.packageName.lowercase().contains(f)
                }
            }
            return list.take(limit)
        }

        fun formatDigestForSpeech(appFilter: String = ""): String {
            val items = getUnreadDigest(appFilter, limit = 6)
            if (items.isEmpty()) {
                return if (isConnected) "You have no unread messages right now."
                else "Enable Notification Access in Aagna settings to read or reply to notifications."
            }
            return items.joinToString(". ") { item ->
                val replyHint = if (item.canDirectReply) "" else ""
                "${item.appLabel} from ${item.sender}: ${item.message.take(100)}$replyHint"
            }
        }

        /**
         * Executes an instant background reply via Android's RemoteInput PendingIntent
         * without opening WhatsApp or interrupting the foreground app.
         */
        fun sendDirectReply(context: Context, senderOrAppQuery: String, replyText: String): Pair<Boolean, String> {
            val q = senderOrAppQuery.trim().lowercase()
            if (replyText.isBlank()) return false to "Reply message is empty"
            val handle = replyHandles.values
                .sortedByDescending { it.item.timestampMs }
                .firstOrNull {
                    q.isEmpty() ||
                        it.item.sender.lowercase().contains(q) ||
                        it.item.appLabel.lowercase().contains(q)
                }
                ?: return false to "No replyable notification found for '$senderOrAppQuery'"

            return try {
                val fillIn = Intent()
                val bundle = Bundle().apply {
                    putCharSequence(handle.remoteInput.resultKey, replyText)
                }
                RemoteInput.addResultsToIntent(arrayOf(handle.remoteInput), fillIn, bundle)
                handle.action.actionIntent.send(context, 0, fillIn)
                true to "Replied to ${handle.item.sender} on ${handle.item.appLabel}"
            } catch (e: Exception) {
                false to "Direct reply failed: ${e.message}"
            }
        }
    }
}
