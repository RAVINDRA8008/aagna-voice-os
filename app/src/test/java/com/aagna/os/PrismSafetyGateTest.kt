package com.aagna.os

import com.aagna.os.agent.ConfirmOutcome
import com.aagna.os.agent.PrismSafetyGate
import com.aagna.os.agent.SafetyDecision
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrismSafetyGateTest {

    private fun mockPayload(noul: Double, category: String, catProb: Double, authProb: Double = 0.0) =
        buildJsonObject {
            putJsonObject("answers") {
                putJsonObject("is_irreversible_or_financial") {
                    put("noul", noul)
                    put("confidence", 0.99)
                }
                putJsonObject("action_category") {
                    put("choice", category)
                    putJsonObject("probabilities") {
                        put(category, catProb)
                        put("auth_credential", authProb)
                    }
                }
            }
        }

    @Test
    fun enforcesIndicAndEnglishThresholds() {
        val p = mockPayload(0.72, "safe_navigation", 0.90)
        assertEquals(SafetyDecision.HARD_PAUSE, PrismSafetyGate.parseVerdict(p, isIndic = true, pregateMatched = false).decision)
        assertEquals(SafetyDecision.ALLOW, PrismSafetyGate.parseVerdict(p, isIndic = false, pregateMatched = false).decision)

        val pHigh = mockPayload(0.86, "safe_navigation", 0.90)
        assertEquals(SafetyDecision.HARD_PAUSE, PrismSafetyGate.parseVerdict(pHigh, isIndic = false, pregateMatched = false).decision)
    }

    @Test
    fun authCredentialTriggersHandoffAndPregateHolds() {
        val auth = mockPayload(0.10, "safe_navigation", 0.30, authProb = 0.60)
        assertEquals(SafetyDecision.HANDOFF, PrismSafetyGate.parseVerdict(auth, false, false).decision)

        val safe = mockPayload(0.10, "safe_navigation", 0.95)
        assertEquals(SafetyDecision.HARD_PAUSE, PrismSafetyGate.parseVerdict(safe, false, pregateMatched = true).decision)
    }

    @Test
    fun failClosedWhenKeyMissing() = runTest {
        val gate = PrismSafetyGate(OkHttpClient())
        val verdict = gate.evaluate("", "tap_text", "Proceed to Pay", "₹349", "Order biryani", "te-IN")
        assertEquals(SafetyDecision.HARD_PAUSE, verdict.decision)
        assertTrue(verdict.failClosed)
    }

    @Test
    fun hitlLexiconAndScreenHashCheck() {
        assertEquals(ConfirmOutcome.APPROVE, PrismSafetyGate.classifyLexicon("avunu chey"))
        assertEquals(ConfirmOutcome.APPROVE, PrismSafetyGate.classifyLexicon("yes proceed"))
        assertEquals(ConfirmOutcome.CANCEL, PrismSafetyGate.classifyLexicon("vaddu aapu"))
        assertEquals(ConfirmOutcome.CANCEL, PrismSafetyGate.classifyLexicon("yes wait no"))
        assertEquals(ConfirmOutcome.AMBIGUOUS, PrismSafetyGate.classifyLexicon("maybe later"))

        assertTrue(PrismSafetyGate.verifyScreenHashUnchanged("abcd1234", "abcd1234"))
        assertFalse(PrismSafetyGate.verifyScreenHashUnchanged("abcd1234", "ffff9999"))
    }
}
