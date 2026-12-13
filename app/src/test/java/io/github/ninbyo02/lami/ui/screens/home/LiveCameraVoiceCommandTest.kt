package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.*
import org.junit.Test

class LiveCameraVoiceCommandTest {
    @Test fun clearOnRequestsHaveOneIdempotentTarget() {
        for (phrase in listOf("カメラをつけて", "カメラをオンにしてください。", "カメラオンにして", "カメラを起動して", "カメラを再開して", "ラミィ、カメラをつけて", "カメラON", "ちょっとカメラをつけて"))
            assertEquals(phrase, LiveCameraVoiceCommand(true), liveCameraVoiceCommand(phrase))
    }
    @Test fun clearOffRequestsIncludeAudioOnlyAndDoNotEndTheConversation() {
        for (phrase in listOf("カメラを切って", "カメラを止めてください", "カメラをオフにして", "音声だけにして", "声だけにして", "映さないで", "カメラOFF", "いったんカメラ切って"))
            assertEquals(phrase, LiveCameraVoiceCommand(false), liveCameraVoiceCommand(phrase))
    }
    @Test fun continuingAnExplanationIsAControlRatherThanAnotherApplianceCommand() {
        assertEquals(LiveCameraVoiceCommand(false, true), liveCameraVoiceCommand("カメラを切って、説明は続けて"))
        assertEquals(LiveCameraVoiceCommand(false, true), liveCameraVoiceCommand("音声だけで続けて"))
    }
    @Test fun visualReferencesAskBeforeEnablingTheCamera() {
        for (phrase in listOf("これ何？", "それは何ですか", "ちょっとこれ見て", "これを見て"))
            assertEquals(phrase, LiveCameraVoiceCommand(null), liveCameraVoiceCommand(phrase))
    }
    @Test fun quotationsNegationsHypothesesAndMixedApplianceCommandsCannotEnableCamera() {
        for (phrase in listOf("『カメラをつけて』と言って", "カメラをつけてと言われた", "カメラをつけないでください", "カメラをつけたらどうなりますか", "カメラをつけていいですか", "カメラをつけて、テレビも消して", "エアコンを切って", "テレビのカメラをつけて", "これを見てと言われました"))
            assertNull(phrase, liveCameraVoiceCommand(phrase))
    }
}
