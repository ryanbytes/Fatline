package dev.scanrelay.app.playback

import org.junit.Assert.*
import org.junit.Test

class AudioEngineRecoveryPolicyTest {
    @Test fun repeatedErrorsEscalateButNeverLoop() {
        val p = AudioEngineRecoveryPolicy()
        assertFalse(p.recordError(1000, true))
        assertTrue(p.recordError(2000, true))
        assertFalse(p.recordError(3000, true))
        assertFalse(p.recordError(4000, true))
        assertFalse(p.recordError(65000, true))
        assertTrue(p.recordError(66000, true))
    }
    @Test fun playbackAndIntentionalPauseResetErrorStreak() {
        val p = AudioEngineRecoveryPolicy()
        assertFalse(p.recordError(1000, true))
        p.recordProgress()
        assertFalse(p.recordError(2000, true))
        assertFalse(p.recordError(3000, false))
        assertFalse(p.recordError(4000, true))
        assertTrue(p.recordError(5000, true))
    }
    @Test fun playerErrorCodeAndResetAreSafeDiagnosticEvents() {
        val journal = PlaybackDeliveryJournal()
        journal.record("player_error_code", "code=5001")
        journal.record("audio_engine_reset", "reason=manual queued=2 resume=true")
        journal.record("audio_engine_reset_failed")
        journal.record("decoded_pcm_level", "samples=100 peak=0 rms=0")
        assertTrue(journal.reportSince(0).contains("player_error_code code=5001"))
    }
}
