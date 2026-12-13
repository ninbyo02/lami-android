package io.github.ninbyo02.lami.infrared

import java.text.Normalizer
import java.util.Locale

/** A proposed single-button operation. Resolving words never sends infrared or changes storage. */
sealed class RemoteVoiceResolution {
    data class Match(val actionId: String, val description: String, val notice: String? = null) : RemoteVoiceResolution()
    data class Ambiguous(val actionIds: List<String>, val description: String, val notice: String? = null) : RemoteVoiceResolution()
    data class Unsupported(val message: String) : RemoteVoiceResolution()
}

/**
 * Resolves a small explicit Japanese command vocabulary against the currently selected device.
 * The caller checks the selected device again, handles ambiguity and any notice, then sends at
 * most once. There is no guessing, multi-command execution, quantity expansion, or background
 * listening here. A Sony command is identified from verified SIRC; a lighting command requires
 * the generated source and exact preset. Unknown learned buttons only match their complete name.
 */
fun resolveRemoteVoiceCommand(text: String, device: IrRemoteDevice): RemoteVoiceResolution {
    if (text.length > 256) return unsupported("短い言葉で、操作を1つずつ指定してください。")
    val original = normalizeVoiceText(text)
    if (original.isEmpty()) return unsupported("操作するボタン名を話すか入力してください。")
    if (device.actions.isEmpty()) return unsupported("選択した機器には操作ボタンが登録されていません。")

    val selectedCategory = device.category
    val stripped = removeSelectedDevicePrefix(original, device)
    val phrase = removePoliteSuffix(stripped)
    if (isOtherDeviceRequest(phrase, selectedCategory)) {
        return unsupported("選択中の「${device.name}」だけを操作できます。先に対象の機器を選んでください。")
    }
    if (isContinuousOrCounted(phrase)) {
        return unsupported("音声ではボタンを1回ずつ送信します。回数指定や連続操作はボタンの長押しで操作してください。")
    }
    if (phrase in TV_SEARCH_REQUESTS) {
        return unsupported("ここではLAMIのリモコン操作を指定します。TVの音声検索へ声や検索文を送る機能ではありません。")
    }

    val intent = when (selectedCategory) {
        "テレビ" -> sonyIntent(phrase)
        "照明" -> lightingIntent(phrase)
        else -> null
    }
    if (intent != null) {
        val matching = device.actions.filter { action ->
            when (intent) {
                is VoiceButton.Sony -> identifySonyTvAction(action) == intent.operation
                is VoiceButton.Lighting -> action.signalSource == IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE &&
                    identifyPanasonicLightingPreset(action.signal)?.operation == intent.operation
            }
        }
        if (matching.isNotEmpty()) return resultFor(matching, device, intent.notice)
    }

    // Names are an exact fallback only. A phrase such as "電源を入れて" must not infer the
    // contents of an unrecognized learned signal whose label merely contains "電源".
    val exactNames = setOf(phrase, removePoliteSuffix(original))
    val named = device.actions.filter { normalizeVoiceText(it.name) in exactNames }
    if (named.any { (it.signalSource == IrSignalSource.SONY_TV_COMPATIBLE && selectedCategory != "テレビ") ||
            (it.signalSource == IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE && selectedCategory != "照明") ||
            (it.signalSource == IrSignalSource.TOSHIBA_AC_COMPATIBLE && selectedCategory != "エアコン") }) {
        return unsupported("選択した機器の種類に対応する操作を指定してください。")
    }
    if (named.any(::isLightingConfigurationAction)) {
        return unsupported("チャンネル確定は機器の設定を変える操作です。リモコンの設定用ボタンで操作してください。")
    }
    if (named.isNotEmpty()) return resultFor(named, device, intent?.notice ?: noticeForExactName(phrase, device))
    return unsupported("「${device.name}」で操作を特定できません。登録済みのボタン名を1つ指定してください。")
}

private sealed class VoiceButton(open val notice: String?) {
    data class Sony(val operation: SonyTvOperation, override val notice: String? = null) : VoiceButton(notice)
    data class Lighting(val operation: PanasonicLightingOperation, override val notice: String? = null) : VoiceButton(notice)
}

/** Maps one normalized clause to a known button label, without consulting saved button names. */
fun knownRemoteButtonLabel(category: String, phrase: String): String? = when (category) {
    "テレビ" -> sonyIntent(phrase)?.operation?.displayName
    "照明" -> lightingIntent(phrase)?.operation?.label
    else -> null
}

private fun sonyIntent(phrase: String): VoiceButton.Sony? {
    val operation = SONY_ALIASES[phrase] ?: numberOperation(phrase) ?: return null
    val notice = when (operation) {
        SonyTvOperation.POWER -> POWER_NOTICE
        SonyTvOperation.BS_CS -> "BS・CSの切替ボタンを1回送ります。現在の放送種別は確認できません。"
        else -> null
    }
    return VoiceButton.Sony(operation, notice)
}

private fun lightingIntent(phrase: String): VoiceButton.Lighting? {
    val operation = LIGHTING_ALIASES[correctLightingButtonHomophones(phrase)] ?: return null
    val notice = if (operation == PanasonicLightingOperation.SLEEP_30)
        "同じボタンで、おやすみ30分の設定と解除を切り替えます。現在の設定は確認できません。" else null
    return VoiceButton.Lighting(operation, notice)
}

private fun resultFor(actions: List<IrRemoteAction>, device: IrRemoteDevice, notice: String?): RemoteVoiceResolution {
    val candidates = actions.distinctBy { it.id }
    return if (candidates.size == 1) {
        val action = candidates.single()
        RemoteVoiceResolution.Match(action.id, "${device.name} / ${action.name}", notice)
    } else RemoteVoiceResolution.Ambiguous(candidates.map { it.id }, "「${device.name}」に候補が複数あります。送信するボタンを選んでください。", notice)
}

private fun unsupported(message: String) = RemoteVoiceResolution.Unsupported(message)

private fun normalizeVoiceText(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC)
    .lowercase(Locale.ROOT)
    .replace(Regex("[\\s、。，．,.!?！？「」『』“”\"']+"), "")

private fun removePoliteSuffix(value: String): String {
    var phrase = value
    for (suffix in listOf("お願いします", "ください", "下さい")) {
        if (phrase.endsWith(suffix)) phrase = phrase.dropLast(suffix.length)
    }
    return phrase
}

private val TELEVISION_PREFIXES = listOf("テレビ", "てれび", "tv", "ブラビア", "bravia")
private val LIGHTING_PREFIXES = listOf("照明", "しょうめい", "ライト", "電気")

private fun removeSelectedDevicePrefix(phrase: String, device: IrRemoteDevice): String {
    val categoryAliases = when (device.category) {
        "テレビ" -> TELEVISION_PREFIXES
        "照明" -> LIGHTING_PREFIXES
        else -> emptyList()
    }
    val names = (listOf(normalizeVoiceText(device.name)) + categoryAliases).distinct().sortedByDescending { it.length }
    val prefix = names.firstOrNull { it.isNotEmpty() && phrase.startsWith(it) && phrase.length > it.length } ?: return phrase
    val remainder = phrase.drop(prefix.length)
    // "テレビにして" requests the TV-input button, rather than an empty device prefix.
    if (remainder.startsWith("に")) return phrase
    return remainder.removePrefix("の").removePrefix("を")
}

private fun isOtherDeviceRequest(phrase: String, category: String): Boolean =
    (category != "テレビ" && TELEVISION_PREFIXES.any { phrase.startsWith(it) }) ||
        (category != "照明" && LIGHTING_PREFIXES.any { phrase.startsWith(it) }) ||
        (category != "エアコン" && phrase.startsWith("エアコン")) ||
        (category != "扇風機" && phrase.startsWith("扇風機"))

private fun isContinuousOrCounted(phrase: String): Boolean =
    listOf("連続", "長押し", "押しっぱなし", "ずっと", "繰り返", "何回", "何度も", "それから", "その後", "同時に", "両方", "てから", "まで")
        .any { it in phrase } ||
        Regex("(?:[0-9]+|[一二三四五六七八九十百]+)(?:回|つ|段階|ずつ)").containsMatchIn(phrase)

private fun isLightingConfigurationAction(action: IrRemoteAction): Boolean =
    action.signalSource == IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE &&
        identifyPanasonicLightingPreset(action.signal)?.operation?.isConfiguration == true

private fun noticeForExactName(phrase: String, device: IrRemoteDevice): String? =
    if (device.category == "テレビ" && phrase in setOf("電源", "power")) POWER_NOTICE else null

private const val POWER_NOTICE = "電源はON/OFFを切り替えるボタンです。現在の電源状態は確認できません。"
private val TV_SEARCH_REQUESTS = setOf("音声入力", "音声検索", "検索", "検索して", "テレビで検索", "テレビの音声検索")

private val SONY_APP_SPOKEN_NAMES = mapOf(
    SonyTvOperation.HULU to "フールー",
    SonyTvOperation.NETFLIX to "ネットフリックス",
    SonyTvOperation.YOUTUBE to "ユーチューブ",
    SonyTvOperation.ABEMA to "アベマ",
    SonyTvOperation.U_NEXT to "ユーネクスト",
)

private val STREAMING_APP_REQUEST = Regex(
    "(.+?)(?:(?:を|が)?(?:開いて|ひらいて|起動して|つけて|見たい|観たい|みたい|見せて|視聴して)|にして|(?:で|を)(?:見る|観る))",
)
private val STREAMING_APP_SEPARATORS = Regex("[-‐‑‒–—―−]")
private val STREAMING_APP_WORD = Regex("[a-z0-9ァ-ヺー]{5,}")
private val streamingAppKeys = SONY_APP_SPOKEN_NAMES.mapValues { (operation, reading) ->
    listOf(operation.displayName, reading).map(::streamingAppKey)
}

internal fun suggestStreamingApp(phrase: String): RemoteVoiceSuggestion? {
    val name = STREAMING_APP_REQUEST.matchEntire(phrase)?.groupValues?.get(1) ?: phrase
    val exact = SONY_ALIASES[normalizeVoiceText(name)]
    if (exact != null && exact in SONY_APP_SPOKEN_NAMES) return RemoteVoiceSuggestion("${exact.displayName}を開いて")

    // Compare full names of known apps. Filtering by registration first could make an
    // unregistered app sound like a different one that happens to have a button.
    val key = streamingAppKey(name)
    if (!STREAMING_APP_WORD.matches(key)) return null
    val operation = streamingAppKeys.entries.singleOrNull { (_, keys) ->
        keys.any { differsByAtMostOneEdit(key, it) }
    }?.key ?: return null
    return RemoteVoiceSuggestion("${operation.displayName}を開いて", "「${operation.displayName}」を開きますか？")
}

private fun streamingAppKey(name: String): String = buildString {
    normalizeVoiceText(name).replace(STREAMING_APP_SEPARATORS, "").forEach { letter ->
        append(if (letter in 'ぁ'..'ゖ') letter + ('ァ' - 'ぁ') else letter)
    }
}

private fun differsByAtMostOneEdit(name: String, key: String): Boolean {
    val (shorter, longer) = if (name.length <= key.length) name to key else key to name
    if (longer.length - shorter.length > 1) return false
    val difference = shorter.indices.firstOrNull { shorter[it] != longer[it] } ?: return true
    return if (shorter.length == longer.length) {
        shorter.regionMatches(difference + 1, longer, difference + 1, shorter.length - difference - 1)
    } else {
        shorter.regionMatches(difference, longer, difference + 1, shorter.length - difference)
    }
}

internal fun remoteVoiceHints(device: IrRemoteDevice): List<String> {
    val common = when (device.category) {
        "テレビ" -> listOf("番組表", "地デジ", "音量")
        "照明" -> listOf("消灯", "全灯", "常夜灯")
        "エアコン" -> listOf("冷房", "暖房", "除湿", "風量", "温度")
        else -> emptyList()
    }
    val apps = if (device.category == "テレビ") device.actions.mapNotNull(::identifySonyTvAction)
        .distinct().flatMap { operation ->
            SONY_APP_SPOKEN_NAMES[operation]?.let { listOf(operation.displayName, it, "${it}を開いて") }.orEmpty()
        } else emptyList()
    return (apps + device.name + common + device.actions.map { it.name })
        .map(String::trim).filter { it.length in 1..40 }.distinct().take(32)
}

private val SONY_ALIASES: Map<String, SonyTvOperation> = buildMap {
    fun aliases(operation: SonyTvOperation, vararg values: String) {
        values.forEach { put(normalizeVoiceText(it), operation) }
    }
    SONY_TV_OPERATIONS.forEach { operation ->
        val name = operation.displayName
        aliases(operation, name, "${name}ボタン", "${name}を押して", "${name}ボタンを押して")
    }
    aliases(SonyTvOperation.POWER, "電源を入れて", "電源入れて", "電源をつけて", "電源つけて", "電源を点けて",
        "電源を切って", "電源切って", "電源を消して", "電源消して", "電源オン", "電源オフ", "電源をオンにして", "電源をオフにして",
        "つけて", "点けて", "入れて", "オン", "オンにして", "消して", "切って", "オフ", "オフにして")
    aliases(SonyTvOperation.INPUT, "入力切替", "入力切り替え", "入力を切り替えて", "入力切り替えて")
    aliases(SonyTvOperation.VOLUME_UP, "音量上げて", "音量を上げて", "音量上", "音量プラス", "音量+", "ボリュームアップ", "ボリュームを上げて", "音を大きくして", "音を上げて")
    aliases(SonyTvOperation.VOLUME_DOWN, "音量下げて", "音量を下げて", "音量下", "音量マイナス", "音量-", "ボリュームダウン", "ボリュームを下げて", "音を小さくして", "音を下げて")
    aliases(SonyTvOperation.CHANNEL_UP, "チャンネルを上げて", "チャンネル上げて", "チャンネル上", "チャンネルを上", "チャンネルプラス", "チャンネル+", "次のチャンネル", "チャンネルを次に", "チャンネル次", "次の局")
    aliases(SonyTvOperation.CHANNEL_DOWN, "チャンネルを下げて", "チャンネル下げて", "チャンネル下", "チャンネルを下", "チャンネルマイナス", "チャンネル-", "前のチャンネル", "チャンネルを前に", "チャンネル前", "前の局")
    aliases(SonyTvOperation.MUTE, "ミュート", "ミュートにして", "消音にして", "音を消して")
    aliases(SonyTvOperation.TERRESTRIAL_DIGITAL, "地上デジタル", "地上波", "地デジにして", "地上デジタルにして")
    aliases(SonyTvOperation.BS_CS, "bscs", "bs/cs", "bs", "cs", "bsにして", "csにして", "bsに切り替えて", "csに切り替えて", "bs・cs切替")
    aliases(SonyTvOperation.TEN_KEY, "テンキー")
    aliases(SonyTvOperation.HOME, "ホームに戻って", "ホームを開いて", "ホーム画面")
    aliases(SonyTvOperation.BACK, "戻って", "前の画面", "前の画面に戻って")
    aliases(SonyTvOperation.GUIDE, "番組表を開いて", "番組表を出して", "番組表見せて")
    aliases(SonyTvOperation.CURRENT_MENU, "視聴中のメニュー", "視聴中メニューを開いて")
    aliases(SonyTvOperation.CONFIRM, "決定して", "決定を押して", "確定", "ok")
    aliases(SonyTvOperation.TV, "テレビにして", "テレビに戻って")
    aliases(SonyTvOperation.AUDIO, "音声切替", "音声切り替え", "音声を切り替えて")
    aliases(SonyTvOperation.SUBTITLES, "字幕を切り替えて", "字幕切り替え")
    aliases(SonyTvOperation.PLAY, "再生して")
    aliases(SonyTvOperation.STOP, "停止して", "止めて")
    aliases(SonyTvOperation.PAUSE, "一時停止して")
    aliases(SonyTvOperation.REWIND, "巻き戻し", "巻き戻して")
    aliases(SonyTvOperation.FAST_FORWARD, "早送りして")
    for ((operation, direction) in listOf(SonyTvOperation.UP to "上", SonyTvOperation.DOWN to "下", SonyTvOperation.LEFT to "左", SonyTvOperation.RIGHT to "右")) {
        aliases(operation, "${direction}に", "${direction}へ", "${direction}に移動", "${direction}に移動して", "${direction}へ移動して")
    }
    for ((operation, spokenName) in SONY_APP_SPOKEN_NAMES) {
        val names = listOf(operation.displayName, spokenName) + if (operation == SonyTvOperation.U_NEXT) {
            listOf("U NEXT", "U‐NEXT", "U‑NEXT", "U−NEXT", "UーNEXT", "Uネクスト", "U-ネクスト",
                "ユーNEXT", "ユウネクスト", "ゆーねくすと", "ゆうねくすと", "You Next")
        } else emptyList()
        for (name in names) {
            aliases(operation, name, "${name}を開いて", "${name}開いて", "${name}をひらいて", "${name}ひらいて",
                "${name}を起動して", "${name}起動して", "${name}をつけて", "${name}つけて", "${name}にして")
        }
    }
    aliases(SonyTvOperation.APPS, "アプリを開いて")
    aliases(SonyTvOperation.RECORDINGS, "録画一覧", "録画リストを開いて")
}

private val LIGHTING_ALIASES: Map<String, PanasonicLightingOperation> = buildMap {
    fun aliases(operation: PanasonicLightingOperation, vararg values: String) {
        values.forEach { put(normalizeVoiceText(it), operation) }
    }
    PANASONIC_LIGHTING_DAILY_OPERATIONS.forEach { operation -> aliases(operation, operation.label, "${operation.label}を押して") }
    aliases(PanasonicLightingOperation.FULL_ON, "全点灯", "全灯にして", "全灯して", "全点灯にして", "全部つけて")
    aliases(PanasonicLightingOperation.PREFERRED_ON, "点灯", "普段", "普段の明るさ", "点灯して", "つけて", "点けて", "オン", "オンにして")
    aliases(PanasonicLightingOperation.OFF, "消して", "切って", "消灯して", "オフ", "オフにして")
    aliases(PanasonicLightingOperation.NIGHT_LIGHT, "常夜灯にして", "豆電球", "豆電球にして")
    aliases(PanasonicLightingOperation.BRIGHTER, "明るく", "明るくして", "明るさを上げて")
    aliases(PanasonicLightingOperation.DIMMER, "暗く", "暗くして", "明るさを下げて")
    aliases(PanasonicLightingOperation.SLEEP_30, "おやすみ", "おやすみ30分", "30分タイマー", "おやすみタイマー")
}

private val SPOKEN_NUMBERS = mapOf("一" to 1, "二" to 2, "三" to 3, "四" to 4, "五" to 5, "六" to 6,
    "七" to 7, "八" to 8, "九" to 9, "十" to 10, "十一" to 11, "十二" to 12)

private fun numberOperation(phrase: String): SonyTvOperation? {
    val match = Regex("^(?:チャンネル(?:を)?)?([0-9]+|[一二三四五六七八九十]+)(?:(?:番|チャンネル))?(?:にして|を押して)?$").matchEntire(phrase) ?: return null
    val value = match.groupValues[1].toIntOrNull() ?: SPOKEN_NUMBERS[match.groupValues[1]] ?: return null
    if (value !in 1..12) return null
    return SonyTvOperation.valueOf("NUMBER_$value")
}
