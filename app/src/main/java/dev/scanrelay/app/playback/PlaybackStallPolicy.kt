package dev.scanrelay.app.playback

/**
 * Recognize a queued media item stalled while playback is explicitly wanted.
 * A failed player can be idle with a queue, or ready without advancing.
 * No recovery while paused, suppressed, actually progressing, or between calls.
 * Rate-limit retry attempts for the same item to avoid repeated player resets.
 */
internal class PlaybackStallPolicy(
    private val stallAfterMs: Long = 15_000L,
    private val retryAfterMs: Long = 120_000L
) {
    private var waitingMediaId: String? = null
    private var waitingSinceMs: Long? = null
    private var lastPositionMs: Long? = null
    private var lastRetryMediaId: String? = null
    private var lastRetryAtMs: Long = 0L

    fun shouldRecover(
        nowMs: Long,
        mediaId: String?,
        playWhenReady: Boolean,
        isPlaying: Boolean,
        isBuffering: Boolean,
        playbackSuppressed: Boolean,
        isIdle: Boolean = false,
        isReady: Boolean = false,
        positionMs: Long? = null
    ): Boolean {
        val monitor = isIdle || isBuffering || (isReady && (!isPlaying || positionMs != null))
        if (mediaId == null || !playWhenReady || !monitor || playbackSuppressed) {
            waitingMediaId = null
            waitingSinceMs = null
            lastPositionMs = null
            return false
        }
        if (waitingMediaId != mediaId || waitingSinceMs == null || nowMs < waitingSinceMs!!) {
            waitingMediaId = mediaId
            waitingSinceMs = nowMs
            lastPositionMs = positionMs
            return false
        }
        // Position movement (including explicit seeking) is evidence the queue is
        // not stranded. Restart the timer instead of interrupting a healthy call.
        val moved = positionMs != null && lastPositionMs != null && positionMs != lastPositionMs
        lastPositionMs = positionMs
        if (moved) {
            waitingSinceMs = nowMs
            return false
        }
        if (nowMs - waitingSinceMs!! < stallAfterMs) return false
        if (lastRetryMediaId == mediaId && nowMs >= lastRetryAtMs &&
            nowMs - lastRetryAtMs < retryAfterMs
        ) return false
        lastRetryMediaId = mediaId
        lastRetryAtMs = nowMs
        waitingSinceMs = nowMs
        return true
    }
}
