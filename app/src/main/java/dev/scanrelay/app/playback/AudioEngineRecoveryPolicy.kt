package dev.scanrelay.app.playback

/** Bounded escalation for repeated player errors, not intentional pauses or normal silence. */
internal class AudioEngineRecoveryPolicy(
    private val windowMs: Long = 30_000L,
    private val cooldownMs: Long = 60_000L
) {
    private var firstError: Long? = null
    private var count = 0
    private var lastReset: Long? = null

    fun recordError(nowMs: Long, wanted: Boolean): Boolean {
        if (!wanted) {
            recordProgress()
            return false
        }
        val first = firstError
        if (first == null || nowMs < first || nowMs - first > windowMs) {
            firstError = nowMs
            count = 1
        } else count++
        val last = lastReset
        if (count < 2 || (last != null && nowMs >= last && nowMs - last < cooldownMs)) return false
        recordReset(nowMs)
        return true
    }

    fun recordProgress() {
        firstError = null
        count = 0
    }

    fun recordReset(nowMs: Long) {
        lastReset = nowMs
        recordProgress()
    }
}
