package com.aagna.os

import com.aagna.os.brain.BackgroundMemoryDistiller
import com.aagna.os.voice.WakeWordMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V7WakeAndMemoryTest {

    @Test
    fun wakeWordMatcherHandlesHeyAagnaAccentsAndSingleBreathCommands() {
        val h1 = WakeWordMatcher.match("Hey Aagna")
        assertNotNull(h1)
        assertEquals("", h1!!.trailingCommand)

        val h2 = WakeWordMatcher.match("Hey Aagna, turn on flashlight")
        assertNotNull(h2)
        assertEquals("turn on flashlight", h2!!.trailingCommand)

        val h3 = WakeWordMatcher.match("Ok Agna call Amma")
        assertNotNull(h3)
        assertEquals("call Amma", h3!!.trailingCommand)

        val h4 = WakeWordMatcher.match("Aagna what is on my plate today")
        assertNotNull(h4)
        assertEquals("what is on my plate today", h4!!.trailingCommand)

        val h5 = WakeWordMatcher.match("ఆజ్ఞ అలారం పెట్టు")
        assertNotNull(h5)

        val h6 = WakeWordMatcher.match("आज्ञा लाइट ऑन करो")
        assertNotNull(h6)

        assertNull(WakeWordMatcher.match("Let's meet for coffee at 6 PM"))
    }

    @Test
    fun backgroundDistillerNoiseGateSkipsCommandsAndCatchesPersonalFacts() {
        assertFalse(BackgroundMemoryDistiller.shouldConsiderForDistillation("torch on"))
        assertFalse(BackgroundMemoryDistiller.shouldConsiderForDistillation("open whatsapp"))
        assertFalse(BackgroundMemoryDistiller.shouldConsiderForDistillation("set timer 5 minutes"))
        assertTrue(BackgroundMemoryDistiller.shouldConsiderForDistillation("I'm shifting to Bangalore next month for my new job"))
        assertTrue(BackgroundMemoryDistiller.shouldConsiderForDistillation("My roommate Rohan loves biryani on weekends"))
    }
}
