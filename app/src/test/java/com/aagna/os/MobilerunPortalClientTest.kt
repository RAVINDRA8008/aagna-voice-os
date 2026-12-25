package com.aagna.os

import com.aagna.os.portal.MobilerunPortalClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MobilerunPortalClientTest {

    @Test
    fun buildsBearerAuthHeaderAndUrls() {
        val client = MobilerunPortalClient(
            httpPort = 8080,
            wsPort = 8081,
            tokenProvider = { "  test-token-123  " }
        )
        assertEquals("http://127.0.0.1:8080", client.httpBaseUrl)
        assertEquals("ws://127.0.0.1:8081/?token=test-token-123", client.wsUrl)
        assertEquals("Bearer test-token-123", client.buildAuthHeader())
    }

    @Test
    fun parsesPortalStateAndDropsAds() {
        val raw = """
            {
              "status": "success",
              "result": {
                "phone_state": { "packageName": "com.google.android.youtube", "keyboardVisible": false },
                "a11y_tree": [
                  {
                    "index": 0,
                    "text": "Sponsored Visit advertiser",
                    "clickable": true,
                    "boundsInScreen": { "left": 0, "top": 200, "right": 1080, "bottom": 600 }
                  },
                  {
                    "index": 1,
                    "text": "OM Namo Bhagavate Song",
                    "clickable": true,
                    "resourceId": "com.google.android.youtube:id/title",
                    "boundsInScreen": { "left": 40, "top": 640, "right": 1040, "bottom": 820 }
                  }
                ]
              }
            }
        """.trimIndent()

        val client = MobilerunPortalClient(tokenProvider = { "tok" })
        val state = client.parseUiStateJson(raw)
        assertEquals("com.google.android.youtube", state.packageName)
        assertFalse(state.isKeyboardVisible)
        assertEquals(1, state.elements.size)
        assertEquals("OM Namo Bhagavate Song", state.elements.first().text)
        assertNotNull(state.stateHash)
        assertTrue(state.stateHash.length == 8)
    }
}
