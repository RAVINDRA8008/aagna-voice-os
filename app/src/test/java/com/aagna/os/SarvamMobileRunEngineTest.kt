package com.aagna.os

import com.aagna.os.agent.PrismSafetyGate
import com.aagna.os.agent.SarvamMobileRunEngine
import com.aagna.os.portal.MobilerunPortalClient
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SarvamMobileRunEngineTest {

    private fun makeEngine(): SarvamMobileRunEngine {
        val http = OkHttpClient()
        return SarvamMobileRunEngine(
            portal = MobilerunPortalClient(tokenProvider = { "tok" }, baseClient = http),
            safetyGate = PrismSafetyGate(http),
            httpClient = http
        )
    }

    @Test
    fun parsesLeanTenToolActionsAndNormalizesUnknown() {
        val engine = makeEngine()
        val tap = engine.parseStepJson("""{"thought":"Open video","action":"tap_index","args":{"index":3}}""")
        assertEquals("tap_index", tap.action)
        assertEquals("Open video", tap.thought)

        val unknown = engine.parseStepJson("""{"action":"hallucinated_tool","args":{}}""")
        assertEquals("wait", unknown.action)

        val bad = engine.parseStepJson("not json at all")
        assertEquals("wait", bad.action)
    }

    @Test
    fun allowedActionsStayLeanAtTenPrimitives() {
        assertEquals(10, SarvamMobileRunEngine.ALLOWED_ACTIONS.size)
        assertTrue(
            SarvamMobileRunEngine.ALLOWED_ACTIONS.containsAll(
                listOf("open_app", "tap_index", "tap_xy", "type_text", "clear_text", "swipe", "press_key", "open_deep_link", "wait", "done")
            )
        )
    }
}
