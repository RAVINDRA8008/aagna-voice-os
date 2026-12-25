package com.aagna.os.accessibility

import java.security.MessageDigest

/** Pure JVM tree node abstraction so pruning & unit tests run in <5 ms without Robolectric. */
data class RawUiNode(
    val className: String = "",
    val resourceId: String = "",
    val text: String = "",
    val contentDescription: String = "",
    val hint: String = "",
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val focused: Boolean = false,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val selected: Boolean = false,
    val enabled: Boolean = true,
    val visible: Boolean = true,
    val isPassword: Boolean = false,
    val children: List<RawUiNode> = emptyList()
)

data class PrunedNode(
    val idx: Int,
    val clsShort: String,
    val flags: String,
    val text: String,
    val resIdShort: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val score: Int,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val focused: Boolean
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2

    fun toCompactLine(): String {
        val clean = text.replace("|", "/").replace("\n", " ").trim().let {
            if (it.length > 80) it.substring(0, 77) + "..." else it
        }
        return "$idx|$flags|$clean|$resIdShort|$left,$top,$right,$bottom"
    }
}

data class PrunedScreen(
    val packageName: String,
    val activityName: String,
    val nodes: List<PrunedNode>,
    val compactText: String,
    val screenHash: String,
    val elapsedMs: Double,
    val handoffReason: String? = null,
    val imeOpen: Boolean = false,
    val imeTop: Int = 0,
    val dismissCandidate: PrunedNode? = null
) {
    fun nodeById(idx: Int): PrunedNode? = nodes.firstOrNull { it.idx == idx }
}

object UiTreePruner {
    const val MAX_NODES = 45
    const val MAX_OUTPUT_CHARS = 4200
    private const val TINY_ICON_PX = 28

    private val LAYOUT_WRAPPERS = setOf(
        "FrameLayout", "LinearLayout", "ConstraintLayout", "ViewGroup", "RelativeLayout",
        "android.widget.FrameLayout", "android.widget.LinearLayout",
        "androidx.constraintlayout.widget.ConstraintLayout", "android.view.ViewGroup",
        "android.widget.RelativeLayout"
    )

    private val DISMISS_KEYWORDS = setOf(
        "close", "skip", "not now", "dismiss", "cancel", "no thanks", "maybe later"
    )

    private val RIDE_PACKAGES = setOf("com.ubercab", "com.olacabs.customer")
    private val PAYMENT_PACKAGES = setOf(
        "com.phonepe.app", "com.google.android.apps.nbu.paisa.user",
        "net.one97.paytm", "in.org.npci.upiapp"
    )

    private val RE_SENSITIVE_ATTR = Regex(
        "(?i)(password|passwd|mpin|upi_pin|pin|cvv|cvc|otp|pan|aadhaar|aadhar|ifsc|account_no|card_number|card)"
    )
    private val RE_CTA = Regex(
        "(?i)(pay|send|order|confirm|search|add|next|continue|submit|delete|book|checkout|proceed|చెల్లించు|పంపు|ఆర్డర్|भुगतान|भेजें|ऑर्डर)"
    )
    private val RE_PRICE_ETA = Regex("(?i)(₹|rs\\.?\\s*\\d|\\b\\d+\\s*min|\\b\\d+\\s*hr|\\b\\d+\\s*item|\\(\\d+\\))")
    private val RE_OTP_CTX = Regex("(?i)(otp|code|pin|verify|verification)")
    private val RE_OTP_DIGITS = Regex("\\b\\d{4,8}\\b")
    private val RE_CARD = Regex("\\b(?:\\d[ -]*?){13,19}\\b")
    private val RE_AADHAAR = Regex("\\b\\d{4}[\\s-]?\\d{4}[\\s-]?\\d{4}\\b")
    private val RE_PAN = Regex("\\b[A-Z]{5}\\d{4}[A-Z]\\b")
    private val RE_UPI = Regex("(?i)\\b[a-zA-Z0-9._-]{2,}@(ybl|okaxis|oksbi|okicici|okhdfcbank|paytm|ibl|axl|upi)\\b")
    private val RE_AD_NOISE = Regex(
        "(?i)(?:\\bsponsored\\b|\\bpromoted\\b|\\bvisit advertiser\\b|\\bvisit site\\b|\\badvertisement\\b|\\bad\\s*[·•])"
    )

    private val RE_HANDOFF = Regex(
        "(?i)\\b(enter\\s+upi\\s*pin|upi\\s*pin|enter\\s+pin|enter\\s+mpin|mpin|verify\\s+you\\s+are\\s+human|enter\\s+otp|verify\\s+otp|one[ -]?time\\s+password|i\\s+am\\s+not\\s+a\\s+robot)\\b"
    )

    private fun hasHandoffHint(s: String): Boolean =
        s.contains("pin", true) || s.contains("otp", true) ||
            s.contains("robot", true) || s.contains("human", true) ||
            s.contains("one time password", true) || s.contains("one-time password", true)

    private val CTA_FAST_WORDS = arrayOf(
        "pay", "send", "order", "confirm", "search", "add", "next",
        "continue", "submit", "delete", "book", "checkout", "proceed",
        "చెల్లించు", "పంపు", "ఆర్డర్", "भुगतान", "भेजें", "ऑर्डर"
    )

    private fun hasCtaKeyword(s: String): Boolean {
        for (kw in CTA_FAST_WORDS) {
            if (s.contains(kw, ignoreCase = true)) return true
        }
        return false
    }

    fun redactText(text: String, isPassword: Boolean = false, attrBlob: String = ""): String {
        if (isPassword) return "[PWD_REDACTED]"
        if (attrBlob.isNotEmpty() && RE_SENSITIVE_ATTR.containsMatchIn(attrBlob)) {
            return "[SENSITIVE_REDACTED]"
        }
        if (text.isEmpty()) return ""
        var out = text
        var hasDigit = false
        for (c in out) {
            if (c in '0'..'9') {
                hasDigit = true
                break
            }
        }
        if (hasDigit) {
            if (out.length >= 13) out = RE_CARD.replace(out, "[CARD_REDACTED]")
            if (out.length >= 12) out = RE_AADHAAR.replace(out, "[AADHAAR_REDACTED]")
            if (out.length >= 10) out = RE_PAN.replace(out, "[PAN_REDACTED]")
            if (RE_OTP_CTX.containsMatchIn(out)) out = RE_OTP_DIGITS.replace(out, "[OTP_REDACTED]")
        }
        if (out.contains('@')) {
            out = RE_UPI.replace(out, "[UPI_REDACTED]")
        }
        return out
    }

    private fun shortClass(cls: String): String {
        if (cls.isEmpty()) return "View"
        val dot = cls.lastIndexOf('.')
        return if (dot >= 0) cls.substring(dot + 1) else cls
    }

    private fun shortResId(resId: String): String {
        if (resId.isEmpty()) return ""
        val slash = resId.lastIndexOf('/')
        if (slash >= 0) return "#" + resId.substring(slash + 1)
        val colon = resId.lastIndexOf(':')
        if (colon >= 0) return "#" + resId.substring(colon + 1)
        return "#$resId"
    }

    private fun hoistChildLabel(node: RawUiNode, maxDepth: Int = 2): String {
        if (maxDepth <= 0 || node.children.isEmpty()) return ""
        val sb = StringBuilder()
        var count = 0
        for (ch in node.children) {
            val lbl = ch.text.ifEmpty { ch.contentDescription }
            if (lbl.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(lbl.trim())
                count++
                if (count >= 3) break
            } else if (ch.children.isNotEmpty()) {
                val sub = hoistChildLabel(ch, maxDepth - 1)
                if (sub.isNotEmpty()) {
                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(sub)
                    count++
                    if (count >= 3) break
                }
            }
        }
        return sb.toString()
    }

    private data class Candidate(
        val score: Int,
        val raw: RawUiNode,
        val combinedRaw: String
    )

    fun prune(
        root: RawUiNode?,
        packageName: String = "",
        activityName: String = "",
        screenWidth: Int = 1080,
        screenHeight: Int = 2400,
        imeOpen: Boolean = false,
        imeTop: Int = 0
    ): PrunedScreen {
        val t0 = System.nanoTime()
        if (root == null) {
            val elapsed = (System.nanoTime() - t0) / 1_000_000.0
            val handoff = if (packageName in PAYMENT_PACKAGES) "FLAG_SECURE_OR_EMPTY_TREE" else null
            return PrunedScreen(
                packageName = packageName,
                activityName = activityName,
                nodes = emptyList(),
                compactText = "",
                screenHash = computeScreenHash(packageName, activityName, emptyList(), screenHeight),
                elapsedMs = elapsed,
                handoffReason = handoff,
                imeOpen = imeOpen,
                imeTop = imeTop
            )
        }

        val candidates = ArrayList<Candidate>(128)
        var handoffReason: String? = null
        var scrollableFallback: Candidate? = null
        var dismissCandidate: PrunedNode? = null

        val stackNodes = ArrayDeque<RawUiNode>()
        val stackHoisted = ArrayDeque<Boolean>()
        stackNodes.addLast(root)
        stackHoisted.addLast(false)

        while (stackNodes.isNotEmpty()) {
            val node = stackNodes.removeLast()
            val ancestorHoisted = stackHoisted.removeLast()
            if (!node.visible || !node.enabled) continue

            val w = node.right - node.left
            val h = node.bottom - node.top
            val onScreen = w > 0 && h > 0 && node.right > 0 && node.bottom > 0 &&
                node.left < screenWidth && node.top < screenHeight

            val interactive = node.clickable || node.editable || node.scrollable || node.focused || node.checkable
            var combinedRaw = node.text.ifEmpty { node.contentDescription.ifEmpty { node.hint } }
            var hoistedHere = false
            if (combinedRaw.isEmpty() && node.clickable && node.children.isNotEmpty()) {
                val hoisted = hoistChildLabel(node)
                if (hoisted.isNotEmpty()) {
                    combinedRaw = hoisted
                    hoistedHere = true
                }
            }

            // Hard-drop Sponsored & Ad cards (never let ads reach the planner even when <45 nodes!)
            // Keep "Skip" / "Skip ad" buttons so Aagna can dismiss pre-roll video ads.
            if (combinedRaw.isNotEmpty() && RE_AD_NOISE.containsMatchIn(combinedRaw)) {
                val isSkipBtn = combinedRaw.contains("skip", ignoreCase = true)
                if (!isSkipBtn) {
                    continue
                }
            }

            if (node.children.isNotEmpty()) {
                val ah = ancestorHoisted || hoistedHere
                for (i in node.children.indices.reversed()) {
                    stackNodes.addLast(node.children[i])
                    stackHoisted.addLast(ah)
                }
            }

            if (!onScreen) continue
            if (!interactive && combinedRaw.isEmpty()) continue
            if (ancestorHoisted && !interactive && node.text.isNotEmpty()) continue
            if (!interactive && combinedRaw.isEmpty() && node.className in LAYOUT_WRAPPERS) continue

            if (handoffReason == null && combinedRaw.length >= 3 && hasHandoffHint(combinedRaw)) {
                if (RE_HANDOFF.containsMatchIn(combinedRaw)) {
                    handoffReason = "AUTH_CREDENTIAL_OR_OTP_SCREEN"
                }
            }

            var score = 0
            if (node.editable || node.focused) score += 4
            if (node.clickable) {
                if (combinedRaw.isNotEmpty()) {
                    score += 3
                    if (hasCtaKeyword(combinedRaw)) score += 3
                } else if (node.resourceId.isNotEmpty() && hasCtaKeyword(node.resourceId)) {
                    score += 3
                }
            }
            if (node.checkable || node.scrollable) score += 2
            if (combinedRaw.isNotEmpty()) {
                if (combinedRaw.contains('₹') ||
                    (combinedRaw.contains("min", true) || combinedRaw.contains("hr", true) ||
                        combinedRaw.contains("item", true) || combinedRaw.contains("rs", true) ||
                        combinedRaw.contains('(')) && RE_PRICE_ETA.containsMatchIn(combinedRaw)
                ) {
                    score += 1
                }
            } else if (w < TINY_ICON_PX && h < TINY_ICON_PX) {
                score -= 2
            }

            val cand = Candidate(score, node, combinedRaw)
            candidates.add(cand)
            if (node.scrollable && scrollableFallback == null) {
                scrollableFallback = cand
            }
            if (node.clickable && dismissCandidate == null && combinedRaw.length <= 12) {
                if (combinedRaw.trim().lowercase() in DISMISS_KEYWORDS) {
                    dismissCandidate = PrunedNode(
                        idx = 0,
                        clsShort = shortClass(node.className),
                        flags = "C",
                        text = combinedRaw.trim(),
                        resIdShort = shortResId(node.resourceId),
                        left = node.left, top = node.top, right = node.right, bottom = node.bottom,
                        score = score, clickable = true, editable = false, scrollable = false, focused = false
                    )
                }
            }
        }

        val selected = if (candidates.size > MAX_NODES) {
            candidates.sortByDescending { it.score }
            val top = candidates.subList(0, MAX_NODES).toMutableList()
            if (scrollableFallback != null && top.none { it.raw.scrollable }) {
                top[top.lastIndex] = scrollableFallback
            }
            top
        } else {
            candidates
        }

        selected.sortWith(compareBy({ it.raw.top / 16 }, { it.raw.left }))

        val lines = ArrayList<String>(selected.size)
        val finalNodes = ArrayList<PrunedNode>(selected.size)
        var chars = 0

        for ((idx, cand) in selected.withIndex()) {
            val n = cand.raw
            val attrBlob = "${n.resourceId} ${n.hint} ${n.contentDescription}"
            val safeText = redactText(cand.combinedRaw.trim(), isPassword = n.isPassword, attrBlob = attrBlob)
            val fb = StringBuilder(7)
            if (n.clickable) fb.append('C')
            if (n.editable) fb.append('E')
            if (n.scrollable) fb.append('S')
            if (n.focused) fb.append('F')
            if (n.checkable) fb.append('K')
            if (n.checked) fb.append('U')
            if (n.selected) fb.append('X')

            val pn = PrunedNode(
                idx = idx,
                clsShort = shortClass(n.className),
                flags = if (fb.isEmpty()) "-" else fb.toString(),
                text = safeText,
                resIdShort = shortResId(n.resourceId),
                left = n.left, top = n.top, right = n.right, bottom = n.bottom,
                score = cand.score,
                clickable = n.clickable,
                editable = n.editable,
                scrollable = n.scrollable,
                focused = n.focused
            )
            val line = pn.toCompactLine()
            if (chars + line.length + 1 > MAX_OUTPUT_CHARS) break
            lines.add(line)
            chars += line.length + 1
            finalNodes.add(pn)
        }

        val hash = computeScreenHash(packageName, activityName, finalNodes, screenHeight)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
        return PrunedScreen(
            packageName = packageName,
            activityName = activityName,
            nodes = finalNodes,
            compactText = lines.joinToString("\n"),
            screenHash = hash,
            elapsedMs = elapsedMs,
            handoffReason = handoffReason,
            imeOpen = imeOpen,
            imeTop = imeTop,
            dismissCandidate = dismissCandidate
        )
    }

    fun computeScreenHash(
        packageName: String,
        activityName: String,
        nodes: List<PrunedNode>,
        screenHeight: Int = 2400
    ): String {
        val isRide = packageName in RIDE_PACKAGES
        val sheetCutoff = if (isRide) (screenHeight * 0.45).toInt() else 0
        val parts = ArrayList<String>(nodes.size)
        for (n in nodes) {
            if (n.top <= 80 || n.clsShort == "Toast") continue
            if (isRide && n.top < sheetCutoff) continue
            val t = if (n.text.length > 24) n.text.substring(0, 24) else n.text
            parts.add("${n.clsShort}:${n.resIdShort}:$t:${n.left / 16},${n.top / 16}")
        }
        parts.sort()
        val payload = "$packageName|$activityName|" + parts.joinToString(";")
        val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
        return digest.take(4).joinToString("") { "%02x".format(it) }
    }
}
