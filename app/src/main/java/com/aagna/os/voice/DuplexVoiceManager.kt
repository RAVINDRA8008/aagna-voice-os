package com.aagna.os.voice

import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min
import kotlin.random.Random

enum class DuplexState {
    IDLE,
    LISTENING,
    THINKING,
    SPEAKING,
    BARGE_IN,
    SAFETY_HOLD,
    HANDOFF
}

/** Global Mutex enforcing >= 300 ms between ANY two Sarvam WS opens (prevents WS 1003). */
class WsOpenStagger(private val minGapMs: Long = 300L) {
    private val mutex = Mutex()
    private var lastOpenMs: Long = 0L

    suspend fun acquireSlot(): Long = mutex.withLock {
        val now = System.currentTimeMillis()
        val waitMs = if (lastOpenMs == 0L) 0L else (minGapMs - (now - lastOpenMs)).coerceAtLeast(0L)
        if (waitMs > 0L) delay(waitMs)
        lastOpenMs = System.currentTimeMillis()
        waitMs
    }
}

/**
 * Coordinates monotonic turn_id <100 ms barge-in, active buddy/TTS cancellation,
 * WS open stagger, and 4G full-jitter backoff.
 */
class DuplexVoiceManager(
    val wsStagger: WsOpenStagger = WsOpenStagger(300L),
    private val onFlushAudio: () -> Unit = {},
    private val onCloseTtsWs: () -> Unit = {},
    private val onStateChange: (DuplexState) -> Unit = {}
) {
    private val turnId = AtomicLong(0L)
    @Volatile var state: DuplexState = DuplexState.IDLE
        private set
    @Volatile private var activeBuddyJob: Job? = null

    fun currentTurnId(): Long = turnId.get()
    fun nextTurnId(): Long = turnId.incrementAndGet()
    fun isCurrentTurn(id: Long): Boolean = id == turnId.get()

    fun setState(newState: DuplexState) {
        state = newState
        onStateChange(newState)
    }

    fun registerBuddyJob(job: Job?) {
        activeBuddyJob = job
    }

    /** Exact <100 ms barge-in protocol. Returns Pair(abortedTurnId, newTurnId). */
    fun triggerBargeIn(): Pair<Long, Long> {
        val aborted = turnId.get()
        val next = turnId.incrementAndGet()
        setState(DuplexState.BARGE_IN)
        onFlushAudio()
        activeBuddyJob?.cancel()
        activeBuddyJob = null
        onCloseTtsWs()
        return aborted to next
    }

    companion object {
        private val RE_TAGS = Regex("<[^>]+>")
        private val RE_BRACKETS = Regex("\\[[^\\]]+\\]")
        private val RE_MD = Regex("[*_`#~]+")
        private val RE_WS = Regex("\\s+")

        private val RETRYABLE_CODES = setOf(429, 502, 503, 1006, 1011)
        private val NON_RETRYABLE_CODES = setOf(400, 402, 403, 422, 4000)

        fun stripTtsTags(text: String, stripBrackets: Boolean = false): String {
            var out = RE_TAGS.replace(text, "")
            if (stripBrackets) out = RE_BRACKETS.replace(out, "")
            out = RE_MD.replace(out, "")
            return RE_WS.replace(out, " ").trim()
        }

        fun isRetryableCode(code: Int?): Boolean {
            if (code == null || code in NON_RETRYABLE_CODES) return false
            return code in RETRYABLE_CODES
        }

        suspend fun <T> retryWithBackoff(
            baseMs: Long = 400L,
            capMs: Long = 8000L,
            maxRetries: Int = 4,
            block: suspend (attempt: Int) -> T
        ): T {
            var attempt = 0
            while (true) {
                try {
                    return block(attempt)
                } catch (e: Exception) {
                    if (attempt >= maxRetries) throw e
                    val maxDelay = min(capMs, baseMs * (1L shl attempt))
                    delay(Random.nextLong(0L, maxDelay + 1L))
                    attempt++
                }
            }
        }
    }
}
