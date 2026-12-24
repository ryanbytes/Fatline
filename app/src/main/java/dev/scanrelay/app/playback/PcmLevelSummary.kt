package dev.scanrelay.app.playback

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

/** Scalar PCM16 statistics only; no signal samples are retained or transmitted. */
internal class PcmLevelSummary(private val report: (Long, Int, Int) -> Unit) {
    private var count = 0L
    private var peak = 0
    private var squares = 0.0

    fun accept(input: ByteBuffer) {
        val data = input.asReadOnlyBuffer().order(ByteOrder.nativeOrder())
        while (data.remaining() >= 2) {
            val value = data.short.toInt()
            peak = maxOf(peak, abs(value))
            squares += value.toDouble() * value
            count++
        }
    }

    fun flush() {
        if (count > 0) report(count, peak, sqrt(squares / count).toInt())
        count = 0
        peak = 0
        squares = 0.0
    }
}
