package com.aagna.os

import com.aagna.os.accessibility.RawUiNode
import com.aagna.os.accessibility.UiTreePruner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UiTreePrunerTest {

    private fun make1000NodeTree(): RawUiNode {
        val children = (0 until 999).map { i ->
            val top = 100 + (i % 40) * 50
            val isBtn = i % 10 == 0
            RawUiNode(
                className = if (isBtn) "android.widget.Button" else "android.widget.TextView",
                resourceId = "in.swiggy.android:id/item_$i",
                text = if (isBtn) "Item $i ₹199" else "Label $i",
                left = 20, top = top, right = 500, bottom = top + 45,
                clickable = isBtn
            )
        }
        return RawUiNode(
            className = "androidx.recyclerview.widget.RecyclerView",
            resourceId = "in.swiggy.android:id/feed_list",
            left = 0, top = 0, right = 1080, bottom = 2400,
            scrollable = true,
            children = children
        )
    }

    @Test
    fun prunerMeetsSpeedCapAndCompactLimits() {
        val tree = make1000NodeTree()
        // Warm up JVM JIT before measuring median
        repeat(40) { UiTreePruner.prune(tree, "in.swiggy.android") }
        val samples = (0 until 15).map { UiTreePruner.prune(tree, "in.swiggy.android").elapsedMs }.sorted()
        val medianMs = samples[samples.size / 2]
        val screen = UiTreePruner.prune(tree, "in.swiggy.android")
        assertTrue("Too slow (median of 15): ${medianMs}ms", medianMs < 12.0)
        assertTrue(screen.nodes.size <= UiTreePruner.MAX_NODES)
        assertTrue(screen.compactText.length <= UiTreePruner.MAX_OUTPUT_CHARS)
        assertTrue(screen.nodes.any { it.scrollable })
    }

    @Test
    fun redactsAllSensitivePatterns() {
        assertEquals("[PWD_REDACTED]", UiTreePruner.redactText("secret", isPassword = true))
        assertEquals("[SENSITIVE_REDACTED]", UiTreePruner.redactText("482910", attrBlob = "upi_pin_input"))
        assertTrue(UiTreePruner.redactText("Your OTP code is 482910").contains("[OTP_REDACTED]"))
        assertTrue(UiTreePruner.redactText("Card 4111 1111 1111 1234").contains("[CARD_REDACTED]"))
        assertTrue(UiTreePruner.redactText("Aadhaar 2345 6789 0123").contains("[AADHAAR_REDACTED]"))
        assertTrue(UiTreePruner.redactText("PAN ABCDE1234F").contains("[PAN_REDACTED]"))
        assertTrue(UiTreePruner.redactText("Pay ravi@okhdfcbank").contains("[UPI_REDACTED]"))
    }

    @Test
    fun detectsFlagSecureAndOtpHandoff() {
        val emptyPay = UiTreePruner.prune(null, "com.phonepe.app")
        assertEquals("FLAG_SECURE_OR_EMPTY_TREE", emptyPay.handoffReason)

        val otpNode = RawUiNode(
            className = "android.widget.TextView",
            text = "Enter UPI PIN to pay",
            left = 100, top = 400, right = 900, bottom = 500
        )
        val screen = UiTreePruner.prune(otpNode, "com.google.android.apps.nbu.paisa.user")
        assertEquals("AUTH_CREDENTIAL_OR_OTP_SCREEN", screen.handoffReason)
    }
}
