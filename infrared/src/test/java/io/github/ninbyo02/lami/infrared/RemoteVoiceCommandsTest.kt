package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal
import org.junit.Assert.*
import org.junit.Test

class RemoteVoiceCommandsTest {
    @Test fun zentoHomophoneOnlySelectsAVerifiedFullOnSignalOnTheSelectedLight() {
        for (text in listOf("全頭", "全頭にして", "全頭して", "照明を全頭にしてください。")) {
            assertLight(text, PanasonicLightingOperation.FULL_ON)
            assertUnsupported(text, television)
        }
        for (text in listOf("照明を全頭にしないで", "照明を全頭にしてもいい？", "照明を全頭にしてから消して")) {
            assertUnsupported(text, lighting)
        }
        val fullOn = light(PanasonicLightingOperation.FULL_ON)
        val duplicate = lighting.copy(actions = listOf(fullOn, fullOn.copy(id = "other-full-on")))
        assertTrue(resolveRemoteVoiceCommand("全頭にして", duplicate) is RemoteVoiceResolution.Ambiguous)
    }

    private val television = IrRemoteDevice("tv", "リビングTV", "テレビ", SONY_TV_OPERATIONS.map(::sony))
    private val lighting = IrRemoteDevice("light", "照明", "照明", PanasonicLightingOperation.values().map(::light))

    @Test
    fun volumeAliasesResolveOneRegisteredOperationWithoutSendingOrRenaming() {
        val before = television.copy(actions = television.actions.toList())
        listOf("音量を上げて", "音量アップ", "音を大きくして", "ボリュームを上げて", "音量＋").forEach {
            assertSony(it, SonyTvOperation.VOLUME_UP)
        }
        listOf("音量を下げて", "音量ダウン", "音を小さくして", "ボリュームを下げて", "音量－").forEach {
            assertSony(it, SonyTvOperation.VOLUME_DOWN)
        }
        assertEquals(before, television)
    }

    @Test
    fun channelMovementIsDifferentFromPlaybackPreviousAndNext() {
        listOf("次のチャンネル", "チャンネル上げて", "チャンネルを次に").forEach { assertSony(it, SonyTvOperation.CHANNEL_UP) }
        listOf("前のチャンネル", "チャンネル下げて", "チャンネルを前に").forEach { assertSony(it, SonyTvOperation.CHANNEL_DOWN) }
        assertSony("次", SonyTvOperation.NEXT)
        assertSony("前", SonyTvOperation.PREVIOUS)
    }

    @Test
    fun channelNumbersAcceptOnlyOneThroughTwelveAndNormalizeFullWidthAndKanji() {
        for (number in 1..12) {
            val op = SonyTvOperation.valueOf("NUMBER_$number")
            listOf("${number}チャンネル", "チャンネルを${number}にして", "${number}番にして", "$number", "${number}を押して").forEach { assertSony(it, op) }
        }
        assertSony("５チャンネルにして", SonyTvOperation.NUMBER_5)
        assertSony("五チャンネル", SonyTvOperation.NUMBER_5)
        assertSony("十一にして", SonyTvOperation.NUMBER_11)
        assertSony("十二番", SonyTvOperation.NUMBER_12)
        listOf("0チャンネル", "13チャンネル", "999999999999999999999チャンネル", "二十チャンネル").forEach { assertUnsupported(it) }
    }

    @Test
    fun navigationAndInputAliasesReferToTheirSpecificButtons() {
        mapOf("上に移動して" to SonyTvOperation.UP, "下へ" to SonyTvOperation.DOWN,
            "左に" to SonyTvOperation.LEFT, "右へ移動して" to SonyTvOperation.RIGHT,
            "決定して" to SonyTvOperation.CONFIRM, "戻って" to SonyTvOperation.BACK,
            "ホームを開いて" to SonyTvOperation.HOME, "番組表を出して" to SonyTvOperation.GUIDE,
            "入力を切り替えて" to SonyTvOperation.INPUT, "テレビにして" to SonyTvOperation.TV,
            "テレビに戻って" to SonyTvOperation.TV).forEach { (phrase, op) -> assertSony(phrase, op) }
    }

    @Test
    fun allPhysicalInfraredLabelsResolveToTheirOwnRegisteredButton() {
        SONY_TV_OPERATIONS.forEach { op -> assertSony(op.displayName, op) }
    }

    @Test
    fun streamingNamesHaveExplicitAliasesWithoutFuzzyMatches() {
        assertSony("ネットフリックスを開いて", SonyTvOperation.NETFLIX)
        assertSony("ユーチューブ", SonyTvOperation.YOUTUBE)
        assertSony("フールー", SonyTvOperation.HULU)
        for (text in listOf("ユーネクストを開いて", "U NEXTを開いて", "U−NEXTを起動して", "Uネクスト開いて",
                "ユウネクスト", "ゆーねくすとをひらいて", "You Nextを開いて", "ユーNEXTつけて")) {
            assertSony(text, SonyTvOperation.U_NEXT)
        }
        assertSony("アベマを開いて", SonyTvOperation.ABEMA)
        assertUnsupported("ネットの映画をつけて")
        assertUnsupported("U NEXTを開かないで")
        assertUnsupported("ユーネクストを開いてからテレビを切って")
    }

    @Test
    fun recognitionHintsPrioritizeRegisteredStreamingAppNames() {
        val tv = television.copy(actions = listOf(sony(SonyTvOperation.GUIDE), sony(SonyTvOperation.U_NEXT)))
        val hints = remoteVoiceHints(tv)
        assertEquals(listOf("U-NEXT", "ユーネクスト", "ユーネクストを開いて"), hints.take(3))
        assertTrue("番組表" in hints)
        assertFalse("YouTube" in hints)
    }

    @Test
    fun streamingSuggestionsAcceptViewingRequestsAndConfirmNearSpelling() {
        assertEquals(RemoteVoiceSuggestion("U-NEXTを開いて"), suggestRemoteVoiceCommand("テレビ", "ユーネクストが見たい"))
        for (text in listOf("ユネクストを開いて", "ゆーねくすを開いて", "ユーネクストトが見たい")) {
            assertEquals(RemoteVoiceSuggestion("U-NEXTを開いて", "「U-NEXT」を開きますか？"),
                suggestRemoteVoiceCommand("テレビ", text))
        }
        for (text in listOf("ゆーねっとを開いて", "ユーネクスト以外が見たい", "ユネクストを開かないで", "ユーネクストとYouTubeが見たい")) {
            assertNull(suggestRemoteVoiceCommand("テレビ", text))
        }
    }

    @Test
    fun suggestionsUseTheSelectedCategoryAndDistinguishRequestsFromInferences() {
        assertEquals(RemoteVoiceSuggestion("暗くして"), suggestRemoteVoiceCommand("照明", "少し落として"))
        assertEquals(RemoteVoiceSuggestion("音量を下げて"), suggestRemoteVoiceCommand("テレビ", "音をもうちょい絞って"))
        assertEquals(RemoteVoiceSuggestion("明るくして", "照明を1段階明るくしますか？"),
            suggestRemoteVoiceCommand("照明", "部屋が少し暗い"))
        assertEquals(RemoteVoiceSuggestion("冷房にして", "冷房に切り替えますか？"),
            suggestRemoteVoiceCommand("エアコン", "部屋が暑い"))
        assertEquals(RemoteVoiceSuggestion("温度を下げて", "設定温度を1段階下げますか？"),
            suggestRemoteVoiceCommand("エアコン", "もう少し涼しくして"))
        assertEquals(RemoteVoiceSuggestion("冷房26.5度で運転して"),
            suggestRemoteVoiceCommand("エアコン", "冷房26.5度くらいで運転して"))
        assertNull(suggestRemoteVoiceCommand("テレビ", "部屋が暑い"))
        assertNull(suggestRemoteVoiceCommand("照明", "もっと暗くしないで"))
    }

    @Test
    fun powerRequestsProposeOnlyToggleAndExplainThatStateCannotBeKnown() {
        listOf("テレビの電源", "テレビをつけて", "テレビ消して", "電源を入れて", "電源を切って", "電源オフ", "TVの電源をオンにして").forEach {
            val result = assertSony(it, SonyTvOperation.POWER)
            assertTrue(result.notice.orEmpty().contains("ON/OFF"))
            assertTrue(result.notice.orEmpty().contains("確認できません"))
            assertEquals("リビングTV / 電源", result.description)
        }
    }

    @Test
    fun bsCsIsAnExplicitSingleToggleRatherThanAClaimToSetAnExactBand() {
        listOf("BS/CS", "BSCS", "BSにして", "CSにして").forEach {
            val result = assertSony(it, SonyTvOperation.BS_CS)
            assertTrue(result.notice.orEmpty().contains("切替ボタンを1回"))
        }
        assertSony("地デジにして", SonyTvOperation.TERRESTRIAL_DIGITAL)
        assertSony("10キー", SonyTvOperation.TEN_KEY)
    }

    @Test
    fun lightingOnAndFullBrightnessRemainDifferentOperations() {
        listOf("照明をつけて", "電気つけて", "点灯", "普段の明るさ").forEach { assertLight(it, PanasonicLightingOperation.PREFERRED_ON) }
        listOf("全灯", "全点灯にして", "照明の全灯").forEach { assertLight(it, PanasonicLightingOperation.FULL_ON) }
        listOf("照明を消して", "ライト切って", "消灯").forEach { assertLight(it, PanasonicLightingOperation.OFF) }
    }

    @Test
    fun lightingBrightnessAndNightLightResolveOnePressOnly() {
        assertLight("照明を明るくして", PanasonicLightingOperation.BRIGHTER)
        assertLight("電気を暗くして", PanasonicLightingOperation.DIMMER)
        assertLight("豆電球にして", PanasonicLightingOperation.NIGHT_LIGHT)
        assertUnsupported("暗くなるまで押して", lighting)
    }

    @Test
    fun timerExplainsThatTheSameButtonTogglesSettingAndCancellation() {
        val result = assertLight("おやすみ30分", PanasonicLightingOperation.SLEEP_30)
        assertTrue(result.notice.orEmpty().contains("設定と解除"))
        assertTrue(result.notice.orEmpty().contains("確認できません"))
    }

    @Test
    fun exactUnknownLearnedNamesAreAllowedWithoutSubstringOrSemanticGuessing() {
        val raw = RemoSignal("us", 38, listOf(9000, 4500, 560))
        val action = IrRemoteAction("wind", "風量　強", raw)
        val fan = IrRemoteDevice("fan", "扇風機", "扇風機", listOf(action))
        val result = resolveRemoteVoiceCommand(" 風量 強。 ", fan) as RemoteVoiceResolution.Match
        assertEquals("wind", result.actionId)
        assertEquals("扇風機 / 風量　強", result.description)
        assertUnsupported("風量", fan)
        assertUnsupported("風量を強くして", fan)
        assertEquals(raw, action.signal)
    }

    @Test
    fun unknownLearnedPowerLabelDoesNotImplyMeaningForAStateChangingPhrase() {
        val raw = RemoSignal("us", 38, listOf(9000, 4500, 560))
        val tv = television.copy(actions = listOf(IrRemoteAction("unknown", "電源", raw)))
        assertUnsupported("電源を入れて", tv)
        val exact = resolveRemoteVoiceCommand("電源", tv) as RemoteVoiceResolution.Match
        assertEquals("unknown", exact.actionId)
        assertTrue(exact.notice.orEmpty().contains("確認できません"))
    }

    @Test
    fun renamedVerifiedSignalsResolveByCommandAndNotTheirDisplayName() {
        val known = sony(SonyTvOperation.VOLUME_DOWN).copy(name = "いつもの小さな音")
        val tv = television.copy(actions = listOf(known))
        val result = resolveRemoteVoiceCommand("音量を下げて", tv) as RemoteVoiceResolution.Match
        assertEquals(known.id, result.actionId)
        assertEquals("リビングTV / いつもの小さな音", result.description)
    }

    @Test
    fun realLearnedPowerCaptureKeepsItsIdAndDataWhenResolved() {
        val raw = javaClass.getResourceAsStream("/remo/sony-tv-power-capture.json")!!.bufferedReader().use { RemoSignal.parse(it.readText()) }
        val action = IrRemoteAction("working-power", "いつもの電源", raw, IrPlaybackMode.SHORT_PRESS)
        val tv = television.copy(actions = listOf(action))
        val before = raw.toJson()
        val result = resolveRemoteVoiceCommand("電源を切って", tv) as RemoteVoiceResolution.Match
        assertEquals("working-power", result.actionId)
        assertEquals(before, action.signal.toJson())
    }

    @Test
    fun multipleVerifiedMatchesRequireAnExplicitButtonChoice() {
        val first = sony(SonyTvOperation.VOLUME_UP)
        val second = first.copy(id = "second-volume", name = "予備")
        val tv = television.copy(actions = listOf(first, second))
        val result = resolveRemoteVoiceCommand("音量を上げて", tv) as RemoteVoiceResolution.Ambiguous
        assertEquals(listOf(first.id, second.id), result.actionIds)
    }

    @Test
    fun duplicateUnknownNamesAlsoRequireChoiceAndNeverPickFirst() {
        val raw = RemoSignal("us", 38, listOf(9000, 4500, 560))
        val tv = television.copy(actions = listOf(IrRemoteAction("a", "予備", raw), IrRemoteAction("b", "予備", raw)))
        val result = resolveRemoteVoiceCommand("予備", tv) as RemoteVoiceResolution.Ambiguous
        assertEquals(listOf("a", "b"), result.actionIds)
    }

    @Test
    fun foreignDeviceRequestsNeverOperateTheCurrentlySelectedDevice() {
        listOf("照明をつけて", "ライト消して", "電気を明るくして", "エアコンの電源", "扇風機の電源", "寝室のテレビをつけて").forEach { assertUnsupported(it) }
        listOf("テレビをつけて", "テレビの電源", "TVのホーム").forEach { assertUnsupported(it, lighting) }
        assertUnsupported("テレビの照明を消して")
    }

    @Test
    fun selectedFullDeviceNameAndPoliteSpeechAreNormalizedWithoutChangingTheTarget() {
        assertSony("リビングＴＶの音量を下げてください。", SonyTvOperation.VOLUME_DOWN)
        assertSony("　音量を下げて、お願いします！　", SonyTvOperation.VOLUME_DOWN)
        val named = lighting.copy(name = "テレビ台ライト")
        val result = resolveRemoteVoiceCommand("テレビ台ライトをつけて", named) as RemoteVoiceResolution.Match
        assertEquals(light(PanasonicLightingOperation.PREFERRED_ON).id, result.actionId)
    }

    @Test
    fun quantitiesContinuousSpeechAndMacrosAreNeverExpandedIntoTransmissions() {
        listOf("音量3つ上げて", "音量を3回上げて", "音量を十段階上げて", "連続で音量上げて", "長押しして", "ずっと上へ", "何回もチャンネル上げて",
            "電源を入れてから音量を下げて", "電源と音量を両方", "テレビと照明を同時につけて").forEach { assertUnsupported(it) }
        assertUnsupported("3回暗くして", lighting)
    }

    @Test
    fun voiceSearchIsNotPretendedToBeAnInfraredCommandEvenIfAnActionHasThatName() {
        val tv = television.copy(actions = television.actions + sony(SonyTvOperation.APPS).copy(id = "bad-microphone", name = "音声検索"))
        listOf("音声検索", "音声入力", "検索して", "テレビの音声検索").forEach { phrase ->
            val result = resolveRemoteVoiceCommand(phrase, tv) as RemoteVoiceResolution.Unsupported
            assertTrue(result.message.contains("TVの音声検索"))
        }
    }

    @Test
    fun lightingConfigurationIsNotAvailableThroughVoiceNameFallback() {
        assertUnsupported("チャンネル確定（設定用）", lighting)
    }

    @Test
    fun generatedProfilesCannotBeUsedThroughAForeignDeviceCategory() {
        val mismatch = television.copy(category = "照明")
        assertUnsupported("音量アップ", mismatch)
        assertUnsupported("音量を上げて", mismatch)
        val reverse = lighting.copy(category = "テレビ")
        assertUnsupported("全灯", reverse)
    }

    @Test
    fun emptyUnknownMissingAndOversizedInputsHaveNoCandidate() {
        assertUnsupported("")
        assertUnsupported("　？！")
        assertUnsupported("こんにちは")
        assertUnsupported("あ".repeat(257))
        assertUnsupported("音量アップ", television.copy(actions = emptyList()))
        assertUnsupported("音量アップ", television.copy(actions = listOf(sony(SonyTvOperation.POWER))))
    }

    private fun assertSony(text: String, operation: SonyTvOperation): RemoteVoiceResolution.Match {
        val result = resolveRemoteVoiceCommand(text, television)
        assertTrue("$text -> $result", result is RemoteVoiceResolution.Match)
        return (result as RemoteVoiceResolution.Match).also { assertEquals("sony-${operation.name}", it.actionId) }
    }

    private fun assertLight(text: String, operation: PanasonicLightingOperation): RemoteVoiceResolution.Match {
        val result = resolveRemoteVoiceCommand(text, lighting)
        assertTrue("$text -> $result", result is RemoteVoiceResolution.Match)
        return (result as RemoteVoiceResolution.Match).also { assertEquals("light-${operation.name}", it.actionId) }
    }

    private fun assertUnsupported(text: String, device: IrRemoteDevice = television) {
        val result = resolveRemoteVoiceCommand(text, device)
        assertTrue("$text -> $result", result is RemoteVoiceResolution.Unsupported)
    }

    private fun sony(op: SonyTvOperation) = IrRemoteAction("sony-${op.name}", op.displayName, sonyTvSignal(op),
        IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.SONY_TV_COMPATIBLE)

    private fun light(op: PanasonicLightingOperation) = IrRemoteAction("light-${op.name}", op.label, panasonicLightingSignal(op, 1, 38),
        IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)
}
