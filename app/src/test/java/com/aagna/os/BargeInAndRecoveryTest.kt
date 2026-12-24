package com.aagna.os

import com.aagna.os.accessibility.PrunedNode
import com.aagna.os.accessibility.PrunedScreen
import com.aagna.os.agent.LoopRecoveryState
import com.aagna.os.voice.DuplexVoiceManager
import com.aagna.os.voice.WsOpenStagger
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BargeInAndRecoveryTest {

    @Test
    fun monotonicTurnIdBargeInFlushesAndCancels() {
        var flushed = false
        var closed = false
        val mgr = DuplexVoiceManager(
            onFlushAudio = { flushed = true },
            onCloseTtsWs = { closed = true }
        )
        val t1 = mgr.nextTurnId()
        assertTrue(mgr.isCurrentTurn(t1))

        val (aborted, next) = mgr.triggerBargeIn()
        assertEquals(t1, aborted)
        assertEquals(t1 + 1, next)
        assertFalse(mgr.isCurrentTurn(t1))
        assertTrue(mgr.isCurrentTurn(next))
        assertTrue(flushed)
        assertTrue(closed)
    }

    @Test
    fun wsOpenStaggerEnforces300msGap() = runTest {
        val stagger = WsOpenStagger(minGapMs = 300L)
        stagger.acquireSlot()
        val waited = stagger.acquireSlot()
        assertTrue("Expected >= 250ms stagger, got ${waited}ms", waited >= 250L)
    }

    @Test
    fun tagStrippingAndRetryableCodes() {
        assertEquals("आपका order हो गया", DuplexVoiceManager.stripTtsTags("<b>आपका</b> [warm] **order** हो गया", stripBrackets = true))
        assertTrue(DuplexVoiceManager.isRetryableCode(429))
        assertTrue(DuplexVoiceManager.isRetryableCode(1006))
        assertFalse(DuplexVoiceManager.isRetryableCode(400))
        assertFalse(DuplexVoiceManager.isRetryableCode(422))
    }

    @Test
    fun orderedStuckLoopRecovery() {
        val dismiss = PrunedNode(0, "Button", "C", "Skip", "#skip", 800, 200, 1000, 300, 3, true, false, false, false)
        val s = PrunedScreen("in.swiggy.android", ".Main", listOf(dismiss), "", "samehash", 0.5, dismissCandidate = dismiss)
        val loop = LoopRecoveryState()
        loop.observe(s)
        loop.observe(s)
        loop.observe(s)
        assertEquals(2, loop.sameHashCount)

        assertEquals("down", loop.nextRecovery(s).direction)
        assertEquals("down", loop.nextRecovery(s).direction)
        assertEquals("up", loop.nextRecovery(s).direction)
        assertTrue(loop.nextRecovery(s).reason.startsWith("dismiss_modal"))
        assertEquals("key_back", loop.nextRecovery(s).kind)
        assertEquals("handoff", loop.nextRecovery(s).kind)
    }
}
