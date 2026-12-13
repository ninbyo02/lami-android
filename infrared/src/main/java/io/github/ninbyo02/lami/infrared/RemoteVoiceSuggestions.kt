package io.github.ninbyo02.lami.infrared

/** A rephrased instruction for the currently selected remote's normal command resolver. */
data class RemoteVoiceSuggestion(val command: String, val notice: String? = null)

fun suggestRemoteVoiceCommand(category: String, phrase: String): RemoteVoiceSuggestion? = when (category) {
    "テレビ" -> when {
        LOWER_VOLUME.matches(phrase) -> RemoteVoiceSuggestion("音量を下げて")
        RAISE_VOLUME.matches(phrase) -> RemoteVoiceSuggestion("音量を上げて")
        LOUD_TV.matches(phrase) -> RemoteVoiceSuggestion("音量を下げて", "音量を1段階下げますか？")
        QUIET_TV.matches(phrase) -> RemoteVoiceSuggestion("音量を上げて", "音量を1段階上げますか？")
        else -> suggestStreamingApp(phrase)
    }
    "照明" -> when {
        BRIGHTEN_LIGHT.matches(phrase) -> RemoteVoiceSuggestion("明るくして")
        DIM_LIGHT.matches(phrase) -> RemoteVoiceSuggestion("暗くして")
        DARK_ROOM.matches(phrase) -> RemoteVoiceSuggestion("明るくして", "照明を1段階明るくしますか？")
        BRIGHT_ROOM.matches(phrase) -> RemoteVoiceSuggestion("暗くして", "照明を1段階暗くしますか？")
        else -> null
    }
    "エアコン" -> when {
        COOLER_ROOM.matches(phrase) -> RemoteVoiceSuggestion("温度を下げて", "設定温度を1段階下げますか？")
        WARMER_ROOM.matches(phrase) -> RemoteVoiceSuggestion("温度を上げて", "設定温度を1段階上げますか？")
        HOT_ROOM.matches(phrase) -> RemoteVoiceSuggestion("冷房にして", "冷房に切り替えますか？")
        COLD_ROOM.matches(phrase) -> RemoteVoiceSuggestion("暖房にして", "暖房に切り替えますか？")
        else -> APPROXIMATE_TEMPERATURE.replace(phrase, "$1").takeIf { it != phrase }?.let { RemoteVoiceSuggestion(it) }
    }
    else -> null
}

private const val SMALL = "(?:もう少し|もうちょっと|もうちょい|ちょっと|少し|ちょい|もっと)?"
private const val MORE = "(?:もう少し|もうちょっと|もうちょい|もっと)"
private const val ENDING = "(?:ね|な|よ|かも)?"
private const val ROOM = "(?:(?:部屋|室内|ここ)(?:が|は|を)?)?"
private const val SOUND = "(?:音量|音|ボリューム)(?:を|が|は)?"
private const val LIGHT = "(?:(?:明かり|灯り|部屋)(?:を|は)?)?"

private val LOWER_VOLUME = Regex("$SMALL$SOUND$SMALL(?:下げて|落として|絞って|小さく(?:して)?)")
private val RAISE_VOLUME = Regex("$SMALL$SOUND$SMALL(?:上げて|大きく(?:して)?)")
private val LOUD_TV = Regex("(?:$SOUND${SMALL}大きすぎ(?:る)?|(?:$SOUND)?$SMALL(?:うるさい|煩い|静かにして))$ENDING")
private val QUIET_TV = Regex("(?:$SOUND$SMALL(?:小さい|小さすぎ(?:る)?)|(?:$SOUND)?${SMALL}聞こえ(?:にくい|づらい))$ENDING")

private val BRIGHTEN_LIGHT = Regex("$SMALL$LIGHT$SMALL(?:明るく(?:して)?|明るめ(?:に(?:して)?|で)?)")
private val DIM_LIGHT = Regex("$SMALL$LIGHT$SMALL(?:暗く(?:して)?|暗め(?:に(?:して)?|で)?|落として)")
private val DARK_ROOM = Regex("$ROOM${SMALL}暗い$ENDING")
private val BRIGHT_ROOM = Regex("$ROOM$SMALL(?:明るすぎ(?:る)?|まぶしい|眩しい)$ENDING")

private val COOLER_ROOM = Regex("$ROOM$MORE(?:(?:涼しく|すずしく)(?:して)?|冷やして)")
private val WARMER_ROOM = Regex("$ROOM$MORE(?:暖かく|温かく|あたたかく)(?:して)?")
private val HOT_ROOM = Regex("$ROOM$SMALL(?:(?:蒸し暑い|暑い|あつい)$ENDING|(?:涼しく|すずしく)(?:して)?|冷やして)")
private val COLD_ROOM = Regex("$ROOM$SMALL(?:(?:寒い|さむい)$ENDING|(?:暖かく|温かく|あたたかく)(?:して)?)")
private val APPROXIMATE_TEMPERATURE = Regex("([0-9一二三四五六七八九十](?:度|℃))(?:くらい|ぐらい)")
