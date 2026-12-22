package io.github.ninbyo02.lami.tts

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechOutputSilenceTest {
    @Test fun zeroVolumeMutedStreamAndBlockedRingerAreSilent() {
        assertTrue(isSpeechOutputSilent(0, false))
        assertTrue(isSpeechOutputSilent(7, true))
        assertTrue(isSpeechOutputSilent(7, false, ringerBlocked = true))
        assertFalse(isSpeechOutputSilent(7, false))
        assertFalse(isSpeechOutputSilent(-1, false))
    }

    @Test fun muteOfTheAudioVolumeGroupIsSilentEvenWhenTheLegacyStreamReportsAudible() {
        assertTrue(isSpeechOutputSilent(9, streamMuted = false, groupMuted = true))
        assertFalse(isSpeechOutputSilent(9, streamMuted = false, groupMuted = false))
    }

    @Test fun maskRequiresTheOptInAndIntentionalOutputSilence() {
        assertFalse(shouldShowSpriteMuteMask(false, false, true))
        assertFalse(shouldShowSpriteMuteMask(false, true, true))
        assertTrue(shouldShowSpriteMuteMask(true, false, false))
        assertTrue(shouldShowSpriteMuteMask(true, true, true))
        assertFalse(shouldShowSpriteMuteMask(true, true, false))
    }
}
