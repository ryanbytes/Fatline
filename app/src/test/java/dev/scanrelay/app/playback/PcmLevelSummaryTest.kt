package dev.scanrelay.app.playback

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class PcmLevelSummaryTest {
    @Test fun levelIsScalarAndDoesNotConsumeOrChangeInput() {
        val output = mutableListOf<Triple<Long, Int, Int>>()
        val summary = PcmLevelSummary { n, peak, rms -> output.add(Triple(n, peak, rms)) }
        val source = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder())
        source.putShort(0).putShort(0).putShort(300).putShort(-400).flip()
        summary.accept(source)
        assertEquals(0, source.position())
        assertEquals(8, source.remaining())
        summary.flush()
        assertEquals(listOf(Triple(4L, 400, 250)), output)
        summary.flush()
        assertEquals(1, output.size)
        val silent = ByteBuffer.allocate(4)
        summary.accept(silent)
        summary.flush()
        assertEquals(Triple(2L, 0, 0), output.last())
    }

    @Test fun negativeFullScaleDoesNotOverflow() {
        val result = mutableListOf<Triple<Long, Int, Int>>()
        val summary = PcmLevelSummary { n, peak, rms -> result.add(Triple(n, peak, rms)) }
        val buffer = ByteBuffer.allocate(2).order(ByteOrder.nativeOrder())
        buffer.putShort(Short.MIN_VALUE).flip()
        summary.accept(buffer)
        summary.flush()
        assertEquals(Triple(1L, 32768, 32768), result.single())
    }
}
