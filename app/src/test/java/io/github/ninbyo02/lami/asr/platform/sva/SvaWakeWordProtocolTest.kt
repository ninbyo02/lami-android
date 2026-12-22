package io.github.ninbyo02.lami.asr.platform.sva

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SvaWakeWordProtocolTest {
    @Test fun `a rearmed model rejects duplicate and stale callbacks`() {
        val cycle = SvaSoundTrigger.RecognitionCycle()
        val oldToken = Any()
        val nextToken = Any()
        cycle.arm(oldToken, false)
        assertFalse(cycle.canRearm())
        assertEquals(SvaSoundTrigger.RecognitionCycle.Event.ACCEPT, cycle.onEvent(oldToken))
        assertTrue(cycle.canRearm())
        assertEquals(SvaSoundTrigger.RecognitionCycle.Event.IGNORE, cycle.onEvent(oldToken))
        cycle.stop()
        assertEquals(SvaSoundTrigger.RecognitionCycle.Event.IGNORE, cycle.onEvent(oldToken))
        cycle.arm(nextToken, true)
        assertEquals(SvaSoundTrigger.RecognitionCycle.Event.IGNORE, cycle.onEvent(oldToken))
        assertFalse(cycle.canRearm())
        assertEquals(SvaSoundTrigger.RecognitionCycle.Event.ACCEPT, cycle.onEvent(nextToken))
        assertTrue(cycle.canRearm())
    }

    @Test fun `legacy callbacks work once but cannot reuse the model`() {
        val cycle = SvaSoundTrigger.RecognitionCycle()
        cycle.arm(null, false)
        assertEquals(SvaSoundTrigger.RecognitionCycle.Event.ACCEPT, cycle.onEvent(null))
        assertFalse(cycle.canRearm())
        cycle.stop()
        cycle.arm(Any(), false)
        assertEquals(SvaSoundTrigger.RecognitionCycle.Event.ACCEPT, cycle.onEvent(null))
        assertFalse(cycle.canRearm())
        cycle.stop()
        cycle.arm(Any(), true)
        assertEquals(SvaSoundTrigger.RecognitionCycle.Event.LOST, cycle.onEvent(null))
        assertFalse(cycle.canRearm())
    }

    @Test fun `first stage recognition requests history and preroll at the chosen confidence`() {
        val config = ByteBuffer.wrap(SvaSoundTrigger.recognitionData(40)).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0, config.int)
        val confidenceSize = config.int
        assertEquals(5588, confidenceSize)
        assertEquals(1, config.int)
        assertEquals(1, config.int)
        assertEquals(1, config.int)
        assertEquals(1, config.int)
        assertEquals(40, config.get().toInt())
        assertEquals(0, config.int)
        config.position(8 + confidenceSize)
        assertEquals(1, config.int)
        assertEquals(12, config.int)
        assertEquals(2, config.int)
        assertEquals(2000, config.int)
        assertEquals(1000, config.int)
        assertEquals(0, config.remaining())
    }

    @Test fun `recognition event reports actual confidence and keyword end in samples`() {
        val event = ByteBuffer.allocate(8 + 5588 + 8 + 12).order(ByteOrder.LITTLE_ENDIAN)
        event.putInt(0).putInt(5588)
        event.putInt(0).putInt(1).putInt(1).putInt(1).put(42.toByte())
        event.position(8 + 5588)
        event.putInt(2).putInt(12).putInt(1).putInt(32000).putInt(42240)

        val metadata = SvaSoundTrigger.candidateMetadata(event.array())
        assertEquals(42, metadata.confidence)
        assertEquals(21120, metadata.keywordEndSamples)

        val truncated = SvaSoundTrigger.candidateMetadata(event.array().copyOf(event.capacity() - 1))
        assertEquals(42, truncated.confidence)
        assertEquals(0, truncated.keywordEndSamples)
    }
}
