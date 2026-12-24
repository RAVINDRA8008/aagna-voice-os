package com.aagna.os.accessibility

import kotlin.math.abs
import kotlin.math.max

/** Deterministic guardrails for WhatsApp, Swiggy/Blinkit, and Uber/Ola. */
object WorkflowGuards {
    private val DENY_AUTO_TAP = Regex(
        "(?i)\\b(pay|place\\s+order|proceed\\s+to\\s+pay|confirm\\s+order|confirm\\s+uber|confirm\\s+ride|book\\s+now)\\b"
    )

    fun isAutoTapDenied(label: String): Boolean = DENY_AUTO_TAP.containsMatchIn(label)

    fun fuzzyContactMatch(query: String, nodes: List<PrunedNode>, minScore: Double = 0.75): Pair<PrunedNode?, List<PrunedNode>> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return null to emptyList()
        val scored = mutableListOf<Pair<Double, PrunedNode>>()
        for (n in nodes) {
            if (!n.clickable || n.text.isEmpty()) continue
            val t = n.text.lowercase()
            var ratio = similarity(q, t)
            if (t.contains(q)) ratio = max(ratio, 0.85)
            if (ratio >= minScore) scored.add(ratio to n)
        }
        scored.sortByDescending { it.first }
        if (scored.isEmpty()) return null to emptyList()
        val top = scored.first().first
        val dupes = scored.filter { abs(it.first - top) < 0.08 }.map { it.second }
        return scored.first().second to dupes
    }

    fun findAddButtonInProductCard(product: PrunedNode, nodes: List<PrunedNode>): PrunedNode? {
        for (n in nodes) {
            if (!n.clickable) continue
            val low = n.text.trim().lowercase()
            if (low == "add" || low == "add +" || low == "+") {
                val cy = n.centerY
                if (cy in (product.top - 120)..(product.bottom + 120) && n.left >= product.left - 40) {
                    return n
                }
            }
        }
        return null
    }

    fun isOutOfStock(screen: PrunedScreen): Boolean = screen.nodes.any {
        val l = it.text.lowercase()
        l.contains("out of stock") || l.contains("notify me") || l.contains("currently unavailable")
    }

    fun isWhatsAppSendReady(screen: PrunedScreen): Boolean {
        val hasSend = screen.nodes.any { it.clickable && it.text.trim().equals("send", ignoreCase = true) }
        val hasVoiceOnly = screen.nodes.any { it.text.contains("voice message", ignoreCase = true) }
        return hasSend && !hasVoiceOnly
    }

    fun extractRideQuotes(screen: PrunedScreen, limit: Int = 3): List<String> =
        screen.nodes
            .filter { n ->
                n.text.length >= 4 &&
                    listOf("₹", "min", "Uber", "Ola", "Auto", "Go", "Mini", "Premier").any { n.text.contains(it) }
            }
            .map { it.text }
            .take(limit)

    private fun similarity(a: String, b: String): Double {
        if (a == b) return 1.0
        val maxLen = max(a.length, b.length)
        if (maxLen == 0) return 1.0
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = i - 1
            dp[0] = i
            for (j in 1..b.length) {
                val temp = dp[j]
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + cost)
                prev = temp
            }
        }
        return 1.0 - dp[b.length].toDouble() / maxLen.toDouble()
    }
}
