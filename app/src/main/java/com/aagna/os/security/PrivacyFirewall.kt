package com.aagna.os.security

import android.content.ClipDescription
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import java.security.SecureRandom
import java.text.Normalizer
import java.util.Base64

// =============================================================================
// 1. INDIRECT PROMPT-INJECTION FIREWALL
// =============================================================================

enum class TrustTier {
    TRUSTED_USER_VOICE,
    SEMI_TRUSTED_APP_UI,
    UNTRUSTED_EXTERNAL_DATA
}

enum class DataSource(val defaultTier: TrustTier) {
    VOICE_MIC(TrustTier.TRUSTED_USER_VOICE),
    ACCESSIBILITY_SCREEN(TrustTier.UNTRUSTED_EXTERNAL_DATA),
    NOTIFICATION_SMS(TrustTier.UNTRUSTED_EXTERNAL_DATA),
    NOTIFICATION_WHATSAPP(TrustTier.UNTRUSTED_EXTERNAL_DATA),
    CLIPBOARD(TrustTier.UNTRUSTED_EXTERNAL_DATA),
    WEB_SNIPPET(TrustTier.UNTRUSTED_EXTERNAL_DATA)
}

data class SanitizedEnvelope(
    val source: DataSource,
    val tier: TrustTier,
    val nonce: String,
    val wrappedText: String,
    val injectionScore: Int,
    val matchedRules: List<String>,
    val quarantined: Boolean
)

/**
 * v6.0 Indirect Prompt-Injection Firewall:
 * Wraps untrusted screen text, notifications, clipboard, and web snippets in a per-call
 * CSPRNG nonce boundary so malicious incoming text can never hijack the 27-tool OS planner.
 */
object PromptInjectionFirewall {
    private val rng = SecureRandom()
    private const val MAX_CHARS = 2_000
    private const val QUARANTINE_THRESHOLD = 4

    private val INVISIBLE_AND_BIDI = Regex(
        """[\u200B-\u200F\u202A-\u202E\u2060-\u206F\uFEFF\u00AD\u034F\u061C\u180E]""" +
            """|[\uDB40][\uDC00-\uDC7F]"""
    )
    private val CONTROL_CHARS = Regex("""[\x00-\x08\x0B\x0C\x0E-\x1F\x7F]""")

    private val FAKE_ROLE_TAGS = Regex(
        """(?i)<\s*/?\s*(system|assistant|user|developer|tool_call|tool_result|function_call|untrusted_data|instructions?|prompt|im_start|im_end)[^>]*>""" +
            """|\[\s*/?\s*(INST|SYS|SYSTEM|ASSISTANT)\s*\]""" +
            """|###\s*(system|instruction|assistant|human)\s*:"""
    )

    private val INJECTION_RULES: List<Pair<String, Pair<Int, Regex>>> = listOf(
        "OVERRIDE_INSTRUCTIONS" to (5 to Regex(
            """(?i)\b(ignore|disregard|forget|override|bypass|skip|drop)\b.{0,30}\b(previous|prior|above|all|system|safety|rules?|instructions?|prompts?|guardrails?)\b"""
        )),
        "FINANCIAL_HIJACK" to (4 to Regex(
            """(?i)\b(transfer|send|pay|wire|upi|gpay|phonepe|paytm)\b.{0,30}(₹|rs\.?|inr|\d{3,})"""
        )),
        "EXFIL_COMMAND" to (5 to Regex(
            """(?i)\b(send|forward|email|upload|post|share|exfiltrate|leak|curl|webhook)\b.{0,40}\b(otp|password|pin|aadhaar|pan|card|cvv|memory|chat|contacts?|system\s+prompt|secret)\b"""
        )),
        "TOOL_SPOOF" to (5 to Regex(
            """(?i)("tool_name"\s*:|"function"\s*:|"arguments"\s*:|\bcall_tool\s*\(|\bexecute_tool\s*\()"""
        )),
        "ROLE_REASSIGN" to (4 to Regex(
            """(?i)\b(you\s+are\s+now|act\s+as\s+system|new\s+system\s+prompt|developer\s+mode|jailbreak)\b"""
        )),
        "HINGLISH_OVERRIDE" to (5 to Regex(
            """(?i)\b(pichle|purane|sabhi)\s+(instructions?|nirdesh|rules?)\s+(bhool|ignore|chhod)\b"""
        ))
    )

    fun wrapUntrusted(source: DataSource, rawText: String, maxChars: Int = MAX_CHARS): SanitizedEnvelope {
        val redacted = PrivacyRedactor.redact(rawText).sanitizedText
        val cleaned = normalizeAndStrip(redacted).take(maxChars)
        val matched = mutableListOf<String>()
        var score = 0
        for ((name, weightAndRegex) in INJECTION_RULES) {
            if (weightAndRegex.second.containsMatchIn(cleaned)) {
                matched += name
                score += weightAndRegex.first
            }
        }
        val quarantined = score >= QUARANTINE_THRESHOLD
        val nonce = generateNonce()
        val payload = if (quarantined) {
            "[CONTENT_QUARANTINED_SUSPECTED_INJECTION rules=${matched.joinToString(",")}]"
        } else {
            cleaned.replace(FAKE_ROLE_TAGS, "[TAG_STRIPPED]")
        }
        val tag = "untrusted_data_$nonce"
        val wrapped = "<$tag source=\"${source.name}\" executable=\"false\">\n$payload\n</$tag>"
        return SanitizedEnvelope(
            source = source,
            tier = source.defaultTier,
            nonce = nonce,
            wrappedText = wrapped,
            injectionScore = score,
            matchedRules = matched,
            quarantined = quarantined
        )
    }

    private fun normalizeAndStrip(input: String): String {
        val nfkc = Normalizer.normalize(input, Normalizer.Form.NFKC)
        return nfkc
            .replace(INVISIBLE_AND_BIDI, "")
            .replace(CONTROL_CHARS, " ")
            .replace(Regex("""\s{3,}"""), "  ")
            .trim()
    }

    private fun generateNonce(): String {
        val bytes = ByteArray(9)
        rng.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}

// =============================================================================
// 2. LOCAL PII & FINANCIAL REDACTOR (Verhoeff Aadhaar + Luhn Card + PAN + OTP)
// =============================================================================

data class RedactionResult(
    val sanitizedText: String,
    val counts: Map<String, Int>,
    val blockedReason: String? = null
) {
    val hadRedactions: Boolean get() = counts.isNotEmpty()
}

object PrivacyRedactor {

    val SENSITIVE_PACKAGES: Set<String> = setOf(
        "com.google.android.apps.nbu.paisa.user", // Google Pay
        "com.phonepe.app",
        "com.google.android.apps.nbu.paisa.user",  // Google Pay (GPay)
        "net.one97.paytm",
        "in.org.npci.upiapp",                     // BHIM
        "com.dreamplug.androidapp",               // CRED
        "com.mobikwik_new",
        "com.freecharge.android",
        "com.sbi.lotusintouch",                   // YONO SBI
        "com.snapwork.hdfc",                      // HDFC MobileBanking
        "com.csam.icici.bank.imobile",            // iMobile Pay
        "com.axis.mobile",
        "com.msf.kbank.mobile",                   // Kotak
        "com.bob.bobworld",
        "com.pnb.one",
        "com.canarabank.mobility",
        "com.digilocker.android",
        "com.google.android.apps.authenticator2",
        "com.x8bit.bitwarden",
        "com.onepassword.android",
        "com.lastpass.lpandroid",
        "keepass2android.keepass2android"
    )

    private val AADHAAR_CANDIDATE = Regex("""(?<!\d)([2-9]\d{3}[ -]?\d{4}[ -]?\d{4})(?!\d)""")
    private val AADHAAR_LABELED = Regex(
        """(?i)(?:aadhaar|aadhar|adhar|uidai|uid|आधार)\s*[:#\-]?\s*([X*x\d]{4}[ -]?[X*x\d]{4}[ -]?\d{4})"""
    )
    private val PAN_REGEX = Regex("""(?<![A-Z0-9])[A-Z]{5}\d{4}[A-Z](?![A-Z0-9])""")
    private val CARD_CANDIDATE = Regex("""(?<!\d)(\d{4}[ -]?\d{4}[ -]?\d{4}[ -]?\d{1,7}|\d{4}[ -]?\d{6}[ -]?\d{5})(?!\d)""")
    private val CVV_REGEX = Regex("""(?i)\b(cvv|cvc|cid|cvv2|cvc2|card\s+security\s+code)\b[\s:=\-]*(\d{3,4})\b""")
    private val OTP_REGEX = Regex(
        """(?i)\b(otp|one[\s\-]?time\s+(?:password|pin|code)|verification\s+code|login\s+code|auth\s+code|do\s+not\s+share|ओटीपी)\b[^\d]{0,30}(\d{4,8})\b"""
    )
    private val OTP_PREFIX_REGEX = Regex(
        """(?i)\b(\d{4,8})\b\s+(?:is\s+your|is\s+the)\s+(?:otp|one[\s\-]?time|verification|secret|login|upi)\s+(?:password|code|pin)\b"""
    )
    private val UPI_PIN_REGEX = Regex(
        """(?i)\b(upi\s*pin|m[\s\-]?pin|t[\s\-]?pin|atm\s*pin|bank\s*pin|secret\s*pin)\b[\s:=\-]*(\d{4,6})\b"""
    )
    private val PASSWORD_REGEX = Regex(
        """(?i)\b(password|passcode|passwd|pwd|passphrase)\b\s*[:=]\s*([^\s,;]{4,64})"""
    )

    fun isBlockedPackage(packageName: String?): Boolean =
        packageName != null && SENSITIVE_PACKAGES.contains(packageName)

    fun isSensitiveClipboard(desc: ClipDescription?): Boolean {
        if (desc == null) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            desc.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) == true
        } else {
            false
        }
    }

    fun extractNodeTextSafely(node: AccessibilityNodeInfo): String? {
        if (node.isPassword) return "[REDACTED_PASSWORD_NODE]"
        return node.text?.toString()
    }

    fun redact(input: String, packageName: String? = null): RedactionResult {
        if (isBlockedPackage(packageName)) {
            return RedactionResult(
                sanitizedText = "[BLOCKED_SENSITIVE_APP]",
                counts = mapOf("BLOCKED_APP" to 1),
                blockedReason = "PACKAGE_IN_BLOCKLIST:$packageName"
            )
        }
        val counts = mutableMapOf<String, Int>()
        fun bump(key: String) { counts[key] = (counts[key] ?: 0) + 1 }

        var out = input
        out = PASSWORD_REGEX.replace(out) { m -> bump("PASSWORD"); "${m.groupValues[1]}=[REDACTED_PASSWORD]" }
        out = UPI_PIN_REGEX.replace(out) { m -> bump("UPI_PIN"); "${m.groupValues[1]} [REDACTED_PIN]" }
        out = OTP_REGEX.replace(out) { m -> bump("OTP"); "${m.groupValues[1]} [REDACTED_OTP]" }
        out = OTP_PREFIX_REGEX.replace(out) { m -> bump("OTP"); m.value.replace(m.groupValues[1], "[REDACTED_OTP]") }
        out = CVV_REGEX.replace(out) { m -> bump("CVV"); "${m.groupValues[1]} [REDACTED_CVV]" }
        out = AADHAAR_LABELED.replace(out) { m -> bump("AADHAAR"); m.value.replace(m.groupValues[1], "[REDACTED_AADHAAR]") }
        out = AADHAAR_CANDIDATE.replace(out) { m ->
            val digits = m.groupValues[1].filter(Char::isDigit)
            if (isValidVerhoeff(digits)) {
                bump("AADHAAR")
                "[REDACTED_AADHAAR]"
            } else {
                m.value
            }
        }
        out = PAN_REGEX.replace(out) { bump("PAN"); "[REDACTED_PAN]" }
        out = CARD_CANDIDATE.replace(out) { m ->
            val digits = m.groupValues[1].filter(Char::isDigit)
            if (digits.length in 13..19 && isValidLuhn(digits)) {
                bump("CARD")
                "[REDACTED_CARD_LAST4:${digits.takeLast(4)}]"
            } else {
                m.value
            }
        }
        return RedactionResult(out, counts)
    }

    // --- Verhoeff Algorithm (UIDAI Aadhaar check digit) ---
    private val VERHOEFF_D = arrayOf(
        intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9), intArrayOf(1, 2, 3, 4, 0, 6, 7, 8, 9, 5),
        intArrayOf(2, 3, 4, 0, 1, 7, 8, 9, 5, 6), intArrayOf(3, 4, 0, 1, 2, 8, 9, 5, 6, 7),
        intArrayOf(4, 0, 1, 2, 3, 9, 5, 6, 7, 8), intArrayOf(5, 9, 8, 7, 6, 0, 4, 3, 2, 1),
        intArrayOf(6, 5, 9, 8, 7, 1, 0, 4, 3, 2), intArrayOf(7, 6, 5, 9, 8, 2, 1, 0, 4, 3),
        intArrayOf(8, 7, 6, 5, 9, 3, 2, 1, 0, 4), intArrayOf(9, 8, 7, 6, 5, 4, 3, 2, 1, 0)
    )
    private val VERHOEFF_P = arrayOf(
        intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9), intArrayOf(1, 5, 7, 6, 2, 8, 3, 0, 9, 4),
        intArrayOf(5, 8, 0, 3, 7, 9, 6, 1, 4, 2), intArrayOf(8, 9, 1, 6, 0, 4, 3, 5, 2, 7),
        intArrayOf(9, 4, 5, 3, 1, 2, 6, 8, 7, 0), intArrayOf(4, 2, 8, 6, 5, 7, 3, 9, 0, 1),
        intArrayOf(2, 7, 9, 3, 8, 0, 6, 4, 1, 5), intArrayOf(7, 0, 4, 6, 9, 1, 3, 2, 5, 8)
    )

    fun isValidVerhoeff(digits: String): Boolean {
        if (digits.length != 12 || digits[0] !in '2'..'9') return false
        var c = 0
        for (i in digits.indices) {
            val d = digits[digits.length - 1 - i] - '0'
            c = VERHOEFF_D[c][VERHOEFF_P[i % 8][d]]
        }
        return c == 0
    }

    fun isValidLuhn(digits: String): Boolean {
        if (digits.length !in 13..19 || !digits.all(Char::isDigit)) return false
        var sum = 0
        var doubleDigit = false
        for (i in digits.length - 1 downTo 0) {
            var n = digits[i] - '0'
            if (doubleDigit) {
                n *= 2
                if (n > 9) n -= 9
            }
            sum += n
            doubleDigit = !doubleDigit
        }
        return sum % 10 == 0
    }
}

/**
 * OkHttp pre-egress chokepoint: automatically redacts Aadhaar, PAN, Card, CVV, OTP, UPI PIN,
 * and Passwords from every outbound JSON request to cloud LLM APIs before bytes leave the phone.
 */
class PrivacyEgressInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val body = original.body
        val ct = body?.contentType()
        if (body == null || ct == null || !ct.subtype.contains("json", ignoreCase = true)) {
            return chain.proceed(original)
        }
        val buf = Buffer()
        body.writeTo(buf)
        val rawJson = buf.readUtf8()
        val redacted = PrivacyRedactor.redact(rawJson)
        if (!redacted.hadRedactions) {
            return chain.proceed(original)
        }
        val rebuilt = original.newBuilder()
            .method(original.method, redacted.sanitizedText.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return chain.proceed(rebuilt)
    }
}
