package io.github.ninbyo02.lami.asr.foundation.wake

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class WakeWordAudioHistoryTest {
    @Test fun historyReturnsOnlyRecentAudioInChronologicalOrder() {
        WakeWordAudioHistory(6).use { history ->
            history.append(floatArrayOf(1f, 2f, 3f, 4f))
            history.append(floatArrayOf(5f, 6f, 7f, 8f))
            assertArrayEquals(floatArrayOf(3f, 4f, 5f, 6f, 7f, 8f), history.recent(10), 0f)
            assertArrayEquals(floatArrayOf(6f, 7f, 8f), history.recent(3), 0f)
        }
    }

    @Test fun clearingHistoryDiscardsAudioFromThePreviousSession() {
        WakeWordAudioHistory(4).use { history ->
            history.append(floatArrayOf(1f, 2f, 3f))
            history.close()
            history.append(floatArrayOf(4f, 5f))
            assertArrayEquals(floatArrayOf(4f, 5f), history.recent(4), 0f)
        }
    }

    @Test fun leadingSilencePreservesWrappedHistoryAndEveryCapturedSample() {
        WakeWordAudioHistory(4).use { history ->
            history.append(floatArrayOf(1f, 2f, 3f))
            history.append(floatArrayOf(4f, 5f, 6f))
            assertArrayEquals(floatArrayOf(0f, 0f, 3f, 4f, 5f, 6f),
                history.recent(4, leadingPaddingSamples = 2), 0f)
            assertArrayEquals(floatArrayOf(0f, 5f, 6f),
                history.recent(2, leadingPaddingSamples = 1), 0f)
            assertArrayEquals(floatArrayOf(3f, 4f, 5f, 6f), history.recent(4), 0f)
        }
    }
}
