package com.aagna.os.config

import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

data class CostSnapshot(
    val uiTreeMs: Double,
    val sttMs: Double,
    val plannerMs: Double,
    val prismMs: Double,
    val ttsTtfaMs: Double,
    val totalInr: Double
) {
    fun formatInr(): String = String.format(Locale.US, "₹%.4f", totalInr)
}

/** Exact PAYG INR cost and latency telemetry ledger (thread-safe). */
class CostTracker {
    @Volatile var uiTreeMs: Double = 0.0
    @Volatile var sttMs: Double = 0.0
    @Volatile var plannerMs: Double = 0.0
    @Volatile var prismMs: Double = 0.0
    @Volatile var ttsTtfaMs: Double = 0.0

    private var saarasSeconds: Double = 0.0
    private val llmInputTokens = AtomicLong(0L)
    private val llmCachedTokens = AtomicLong(0L)
    private val llmOutputTokens = AtomicLong(0L)
    private val prismInputTokens = AtomicLong(0L)
    private val bulbulChars = AtomicLong(0L)
    private val lock = Any()

    fun recordUiTree(ms: Double) {
        uiTreeMs = ms
    }

    fun recordStt(audioSeconds: Double, latencyMs: Double = 0.0) {
        synchronized(lock) { saarasSeconds += audioSeconds.coerceAtLeast(0.0) }
        if (latencyMs > 0.0) sttMs = latencyMs
    }

    fun recordLlm(inputTokens: Long, outputTokens: Long, cachedTokens: Long = 0L, latencyMs: Double = 0.0) {
        llmInputTokens.addAndGet(inputTokens.coerceAtLeast(0L))
        llmOutputTokens.addAndGet(outputTokens.coerceAtLeast(0L))
        llmCachedTokens.addAndGet(cachedTokens.coerceAtLeast(0L))
        if (latencyMs > 0.0) plannerMs = latencyMs
    }

    fun recordPrism(inputTokens: Long, latencyMs: Double = 0.0) {
        prismInputTokens.addAndGet(inputTokens.coerceAtLeast(0L))
        if (latencyMs > 0.0) prismMs = latencyMs
    }

    fun recordTts(charCount: Long, ttfaMs: Double = 0.0) {
        bulbulChars.addAndGet(charCount.coerceAtLeast(0L))
        if (ttfaMs > 0.0) ttsTtfaMs = ttfaMs
    }

    fun totalInr(): Double {
        val sec = synchronized(lock) { saarasSeconds }
        val saaras = (sec / 60.0) * SAARAS_PER_MIN
        val llmIn = (llmInputTokens.get() / 1_000_000.0) * LLM_INPUT_PER_1M
        val llmCached = (llmCachedTokens.get() / 1_000_000.0) * LLM_CACHED_PER_1M
        val llmOut = (llmOutputTokens.get() / 1_000_000.0) * LLM_OUTPUT_PER_1M
        val prism = (prismInputTokens.get() / 1_000_000.0) * PRISM_INPUT_PER_1M
        val bulbul = (bulbulChars.get() / 1_000.0) * BULBUL_PER_1K_CHARS
        return saaras + llmIn + llmCached + llmOut + prism + bulbul
    }

    fun snapshot(): CostSnapshot = CostSnapshot(
        uiTreeMs = uiTreeMs,
        sttMs = sttMs,
        plannerMs = plannerMs,
        prismMs = prismMs,
        ttsTtfaMs = ttsTtfaMs,
        totalInr = totalInr()
    )

    companion object {
        const val SAARAS_PER_MIN = 0.49
        const val LLM_INPUT_PER_1M = 10.0
        const val LLM_CACHED_PER_1M = 0.25
        const val LLM_OUTPUT_PER_1M = 25.0
        const val PRISM_INPUT_PER_1M = 4.0
        const val BULBUL_PER_1K_CHARS = 2.0
    }
}
