package com.lorelog.collect

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceBatchingTest {
    private val enough = 16000 * 20 // 말소리 20초

    @Test
    fun aPauseOfTwentySecondsClosesABatchWithEnoughSpeech() {
        assertFalse(VoiceBatching.closeAfterSilence(VoiceBatching.PAUSE_FRAMES - 1, enough))
        assertTrue(VoiceBatching.closeAfterSilence(VoiceBatching.PAUSE_FRAMES, enough))
    }

    @Test
    fun aShortBatchWaitsForTheNextWordsAsBefore() {
        val short = 16000 * 10 // 말소리 10초: 띄엄띄엄 한 몇 마디는 예전처럼 묶는다
        assertFalse(VoiceBatching.closeAfterSilence(VoiceBatching.PAUSE_FRAMES * 5, short))
        assertTrue(VoiceBatching.closeAfterSilence(VoiceBatching.IDLE_FRAMES, short))
    }

    @Test
    fun theFramesAreTheTimesTheyClaim() {
        assertTrue(VoiceBatching.PAUSE_FRAMES * VoiceBatching.FRAME_MS == 20_000)
        assertTrue(VoiceBatching.IDLE_FRAMES * VoiceBatching.FRAME_MS == 180_000)
    }
}
