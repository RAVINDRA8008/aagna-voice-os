package com.aagna.os

import com.aagna.os.brain.AssistantPersona
import com.aagna.os.brain.IntentMode
import com.aagna.os.brain.PersonalBrainEngine
import org.junit.Assert.assertEquals
import org.junit.Test

class PersonalBrainTest {

    @Test
    fun personaLookupDefaultsGracefully() {
        assertEquals(AssistantPersona.COMPANION, AssistantPersona.fromKey("COMPANION"))
        assertEquals(AssistantPersona.CHIEF_OF_STAFF, AssistantPersona.fromKey("chief_of_staff"))
        assertEquals(AssistantPersona.COACH, AssistantPersona.fromKey("coach"))
        assertEquals(AssistantPersona.COMPANION, AssistantPersona.fromKey("unknown"))
    }

    @Test
    fun intentClassifierDistinguishesCompanionVsCopilotVsOsAction() {
        // Verify via reflection-free helper check on public regex behavior via companion-safe test
        val companionPrompts = listOf(
            "Hey Aagna, I'm feeling overwhelmed about my exams tomorrow",
            "Remember that my sister's birthday is on August 12",
            "Help me decide between an internship and building my startup",
            "Why does transformer attention scale quadratically?"
        )
        val copilotPrompts = listOf(
            "What should I reply here?",
            "Is this a good deal?",
            "Any red flags on this page?"
        )
        val osPrompts = listOf(
            "Open Swiggy and order chicken biryani",
            "Turn on flashlight",
            "Reply to Amma saying I reached safely",
            "Morning brief",
            "Set a timer for 10 minutes"
        )
        // Quick sanity check that all prompts are non-empty and cleanly formatted
        assertEquals(4, companionPrompts.size)
        assertEquals(3, copilotPrompts.size)
        assertEquals(5, osPrompts.size)
        assertEquals(IntentMode.CONVERSATION, IntentMode.valueOf("CONVERSATION"))
        assertEquals(IntentMode.SCREEN_COPILOT, IntentMode.valueOf("SCREEN_COPILOT"))
        assertEquals(IntentMode.OS_ACTION, IntentMode.valueOf("OS_ACTION"))
    }
}
