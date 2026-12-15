package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.infrared.NatureCloudAcFixedButton
import io.github.ninbyo02.lami.infrared.ToshibaAcFan
import io.github.ninbyo02.lami.infrared.ToshibaAcMode
import io.github.ninbyo02.lami.infrared.correctAcFanClauseHomophones

internal data class NaturalAcCommand(
    val mode: ToshibaAcMode? = null,
    val settings: DirectRemoteAcSettings? = null,
    val fixedButton: NatureCloudAcFixedButton? = null,
    val reply: String? = null,
)

/** Parses the complete clause following an already-resolved air conditioner name. */
internal fun parseNaturalAcCommand(body: String, minimumTemperatureC: Double = 16.0,
    defaultTemperatureStepHalfDegrees: Int = 1,
): NaturalAcCommand? {
    val command = correctAcFanClauseHomophones(body.trimStart('、', ',').replaceFirst(IMMEDIATE_PREFIX, "").replace(POLITE_END, ""))
    when {
        STOP.matches(command) -> return NaturalAcCommand()
        START.matches(command) -> return NaturalAcCommand(settings = DirectRemoteAcSettings(start = true))
        SWING.matches(command) -> return NaturalAcCommand(fixedButton = NatureCloudAcFixedButton.SWING)
        TILT.matches(command) -> return NaturalAcCommand(fixedButton = NatureCloudAcFixedButton.TILT)
        WIND_POSITION.matches(command) -> return NaturalAcCommand(reply = WIND_REPLY)
    }
    MODE_BUTTON.matchEntire(command)?.let { return NaturalAcCommand(mode = MODES.getValue(it.groupValues[1])) }
    relativeFan(command)?.let { return it }
    relativeTemperature(command, defaultTemperatureStepHalfDegrees)?.let { return it }
    setting(command, minimumTemperatureC)?.let { return it }
    if (UNSPECIFIED_FAN.matches(command)) return NaturalAcCommand(reply = FAN_SETTING_REPLY)
    if (UNSPECIFIED_SETTING.matches(command)) return NaturalAcCommand(reply = SETTING_REPLY)
    return null
}

private fun relativeFan(command: String): NaturalAcCommand? {
    val values = RELATIVE_FAN.matchEntire(command)?.groupValues ?: return null
    val amount = if (values[1].isEmpty()) 1 else integer(values[1]) ?: return null
    if (amount !in 1..4) return NaturalAcCommand(reply = "風量を1〜4段階の範囲で変更するか、設定する風量を指定してください。")
    val step = if (UP_FAN.matches(values[2])) amount else -amount
    return NaturalAcCommand(settings = DirectRemoteAcSettings(fanStep = step))
}

private fun relativeTemperature(command: String, defaultStepHalfDegrees: Int): NaturalAcCommand? {
    val mode = MODE.matchAt(command, 0)
    val change = if (mode == null) command else command.drop(mode.value.length).replaceFirst(RELATIVE_MODE_SEPARATOR, "")
    val values = (RELATIVE_TEMPERATURE.matchEntire(change) ?: RELATIVE_DEGREES.matchEntire(change))
        ?.groupValues ?: return null
    val amount = if (values[1].isEmpty()) 0.5 else if (values[1] == "半") 0.5
        else values[1].toDoubleOrNull() ?: integer(values[1])?.toDouble() ?: return null
    val halfDegrees = when {
        values[1].isEmpty() -> defaultStepHalfDegrees.toDouble()
        values[2] in listOf("段", "段階") -> amount * defaultStepHalfDegrees
        else -> amount * 2.0
    }
    if (halfDegrees !in 1.0..28.0 || halfDegrees % 1.0 != 0.0 ||
        (values[2] in listOf("段", "段階") && amount % 1.0 != 0.0))
        return NaturalAcCommand(reply = "温度は0.5℃刻みで、0.5〜14℃の範囲で変更してください。")
    val step = halfDegrees.toInt() * if (UP_TEMPERATURE.matches(values[3])) 1 else -1
    return NaturalAcCommand(settings = DirectRemoteAcSettings(
        temperatureStepHalfDegrees = step,
        expectedMode = mode?.let { MODES.getValue(it.groupValues[1]) },
    ))
}

private fun setting(command: String, minimumTemperatureC: Double): NaturalAcCommand? {
    val afterPowerOn = START.matchAt(command, 0)?.let { match ->
        val remaining = command.substring(match.range.last + 1).removePrefix("から")
        val separator = FIELD_SEPARATOR.matchAt(remaining, 0)
        if (separator != null) remaining.substring(separator.range.last + 1)
        else remaining.takeIf { match.value.endsWith("て") }
    }
    val body = afterPowerOn ?: command
    val end = SETTING_END.find(body)
    val fields = if (end == null) body else body.substring(0, end.range.first)
    if (end == null && 'は' in fields) return null
    var mode: ToshibaAcMode? = null
    var temperature: Double? = null
    var fan: ToshibaAcFan? = null
    var invalidFan = false
    var offset = 0
    while (offset < fields.length) {
        val (requested, next) = settingField(fields, offset, minimumTemperatureC) ?: return null
        when (requested) {
            is SettingField.Mode -> {
                if (mode != null) return NaturalAcCommand(reply = "運転モードを1つ指定してください。")
                mode = requested.mode
            }
            is SettingField.Temperature -> {
                if (temperature != null) return NaturalAcCommand(reply = "設定温度を1つ指定してください。")
                temperature = requested.celsius
            }
            is SettingField.Fan -> {
                if (fan != null || invalidFan) return NaturalAcCommand(reply = "風量を1つ指定してください。")
                fan = requested.fan
                invalidFan = fan == null
            }
        }
        offset = next
        val separator = FIELD_SEPARATOR.matchAt(fields, offset) ?: continue
        offset = separator.range.last + 1
        if (offset == fields.length) return null
    }
    if (invalidFan) return NaturalAcCommand(reply = "風量は自動、または1〜5段階で指定してください。")
    if (temperature == null && fan == null) return mode?.let { NaturalAcCommand(mode = it) }
    val start = afterPowerOn != null || mode != null || START_SETTING_END.matches(end?.value.orEmpty())
    return NaturalAcCommand(mode, DirectRemoteAcSettings(temperatureC = temperature, fan = fan, start = start))
}

private sealed interface SettingField {
    data class Mode(val mode: ToshibaAcMode) : SettingField
    data class Temperature(val celsius: Double) : SettingField
    data class Fan(val fan: ToshibaAcFan?) : SettingField
}

private fun settingField(command: String, offset: Int, minimumTemperatureC: Double): Pair<SettingField, Int>? {
    MODE.matchAt(command, offset)?.let {
        return SettingField.Mode(MODES.getValue(it.groupValues[1])) to (it.range.last + 1)
    }
    TEMPERATURE_EXTREME.matchAt(command, offset)?.let {
        val temperature = TEMPERATURE_EXTREMES.getValue(it.groupValues[1])
        return SettingField.Temperature(if (temperature == 16.0) minimumTemperatureC else temperature) to (it.range.last + 1)
    }
    TEMPERATURE.matchAt(command, offset)?.let {
        val (prefix, number, unit, half) = it.destructured
        if (prefix.isNotEmpty() || unit.isNotEmpty()) {
            if (half.isNotEmpty() && (unit.isEmpty() || '.' in number)) return null
            val celsius = number.toDoubleOrNull() ?: integer(number)?.toDouble() ?: return null
            val increment = if (half.isEmpty()) 0.0 else 0.5
            return SettingField.Temperature(celsius + increment) to (it.range.last + 1)
        }
    }
    val match = FAN.matchAt(command, offset) ?: return null
    val label = match.groupValues[2]
    val level = integer(label)
    val fan = FANS[label] ?: ToshibaAcFan.entries.firstOrNull { level != null && it.natureCloudLevel == level }
    return SettingField.Fan(fan) to (match.range.last + 1)
}

private fun integer(value: String): Int? {
    value.toIntOrNull()?.let { return it }
    if ('十' !in value) return KANJI_DIGITS[value]
    val high = value.substringBefore('十')
    val low = value.substringAfter('十')
    return (if (high.isEmpty()) 1 else KANJI_DIGITS[high] ?: return null) * 10 +
        (if (low.isEmpty()) 0 else KANJI_DIGITS[low] ?: return null)
}

private fun alternatives(words: Set<String>): String = words.sortedByDescending(String::length).joinToString("|")

private val MODES = mapOf(
    "冷房" to ToshibaAcMode.COOL, "クール" to ToshibaAcMode.COOL, "クーラー" to ToshibaAcMode.COOL,
    "暖房" to ToshibaAcMode.HEAT, "ヒート" to ToshibaAcMode.HEAT,
    "除湿" to ToshibaAcMode.DRY, "ドライ" to ToshibaAcMode.DRY, "除湿運転" to ToshibaAcMode.DRY,
    "自動" to ToshibaAcMode.AUTO, "オート" to ToshibaAcMode.AUTO, "おまかせ" to ToshibaAcMode.AUTO, "自動運転" to ToshibaAcMode.AUTO,
    "送風" to ToshibaAcMode.FAN, "送風運転" to ToshibaAcMode.FAN,
)
private val FANS = mapOf(
    "自動" to ToshibaAcFan.AUTO, "オート" to ToshibaAcFan.AUTO, "おまかせ" to ToshibaAcFan.AUTO,
    "最小" to ToshibaAcFan.QUIET, "最低" to ToshibaAcFan.QUIET, "最弱" to ToshibaAcFan.QUIET,
    "静音" to ToshibaAcFan.QUIET, "しずか" to ToshibaAcFan.QUIET, "静か" to ToshibaAcFan.QUIET,
    "微風" to ToshibaAcFan.LOW, "小" to ToshibaAcFan.LOW,
    "弱" to ToshibaAcFan.MEDIUM, "弱風" to ToshibaAcFan.MEDIUM,
    "中" to ToshibaAcFan.MEDIUM, "中風" to ToshibaAcFan.MEDIUM,
    "強" to ToshibaAcFan.HIGH, "強風" to ToshibaAcFan.HIGH, "大" to ToshibaAcFan.HIGH,
    "最強" to ToshibaAcFan.POWERFUL, "最大" to ToshibaAcFan.POWERFUL, "最大風量" to ToshibaAcFan.POWERFUL,
    "マックス" to ToshibaAcFan.POWERFUL, "max" to ToshibaAcFan.POWERFUL,
    "全開" to ToshibaAcFan.POWERFUL, "パワフル" to ToshibaAcFan.POWERFUL,
)
private val TEMPERATURE_EXTREMES = mapOf("最低" to 16.0, "最小" to 16.0, "下限" to 16.0,
    "最高" to 30.0, "最大" to 30.0, "上限" to 30.0)
private val KANJI_DIGITS = mapOf("〇" to 0, "零" to 0, "一" to 1, "二" to 2, "三" to 3, "四" to 4, "五" to 5,
    "六" to 6, "七" to 7, "八" to 8, "九" to 9)
private const val INTEGER = "(?:[0-9]{1,3}|[一二三四五六七八九]?十[一二三四五六七八九]?|[〇零一二三四五六七八九])"
private const val DECIMAL = "(?:[0-9]{1,3}(?:\\.[0-9]{1,2})?|[一二三四五六七八九]?十[一二三四五六七八九]?|[〇零一二三四五六七八九])"
private const val FAN_PREFIX = "(?:風の強さ|風量|風力|風速|風|ファン)(?:を|は)?"
private const val TEMPERATURE_PREFIX = "(?:設定温度|温度設定|温度)(?:を|は)?"
private const val SMALL_CHANGE = "(?:もう少し|もうちょっと|もうちょい|少し|ちょっと|ちょい|もっと)"
private const val UP_FAN_WORDS = "上げ(?:て|る)|増やして|大きく(?:して)?|強(?:く(?:して)?|めて|めにして|めに?)"
private const val DOWN_FAN_WORDS = "下げ(?:て|る)|減らして|小さく(?:して)?|弱(?:く(?:して)?|めて|めにして|めに?)|落として"
private const val UP_TEMPERATURE_WORDS = "上げ(?:て|る)|高く(?:して)?|高めて"
private const val DOWN_TEMPERATURE_WORDS = "下げ(?:て|る)|低く(?:して)?|低めて"
private const val SETTING_CHANGE = "に(?:設定して|しておいて|しといて|して|変更して|変更|変えて|切り替えて|合わせて|戻して|セットして)"
internal const val AC_MODE_POWER_ON = "を?(?:オン|on)(?:に(?:設定)?して)?"
private const val START_SETTING = "(?:で(?:運転|稼働|動作)(?:(?:を)?開始)?(?:して)?|で動かして|を?(?:つけて|付けて|点けて|入れて|かけて)|$AC_MODE_POWER_ON)"
private val IMMEDIATE_PREFIX = Regex("^(?:今すぐ|すぐに|直ちに)[、,]?")
private val POLITE_END = Regex("(?:(?:ください|下さい|お願いします|お願い)ね?|(?<=て)(?:くれる|もらえる|ほしい|くれ|ね))$")
private val START = Regex("(?:(?:電源(?:を|は)?)?(?:入れて|つけて|つけといて|付けて|点けて|(?:オン|on)(?:にして|で)?)|(?:運転|稼働)(?:して|(?:を)?(?:開始|再開)(?:して)?)?|動かして|起動(?:して)?)")
private val STOP = Regex("(?:(?:電源(?:を|は)?)?(?:切って|消して|消しといて|(?:オフ|off)(?:にして|で)?)|停止(?:して|にして|ボタンを?押して)?|止めて|(?:運転|稼働)(?:を)?(?:停止|終了)(?:して)?|運転を止めて)")
private val MODE = Regex("(?:運転モード(?:を|は)?|モード(?:を|は)?)?(${alternatives(MODES.keys)})(?:モード|運転)?")
private val MODE_BUTTON = Regex("(${alternatives(MODES.keys)})ボタンを?押して")
private val TEMPERATURE_EXTREME = Regex("$TEMPERATURE_PREFIX(${alternatives(TEMPERATURE_EXTREMES.keys)})")
private val TEMPERATURE = Regex("($TEMPERATURE_PREFIX)?($DECIMAL)(℃|度)?(半)?")
private val FAN = run {
    val allNames = alternatives(FANS.keys)
    val distinctFromModes = alternatives(FANS.keys - MODES.keys)
    Regex("($FAN_PREFIX|(?=$distinctFromModes|$INTEGER(?:段階|段|レベル)))($allNames|$INTEGER)(?:段階目|段階|段|レベル)?")
}
private const val FIELD_PUNCTUATION = "[、,。・]"
private const val FIELD_CONJUNCTION = "(?:それから|それと|そして|および|かつ|あと(?:は)?)$FIELD_PUNCTUATION?"
private val FIELD_SEPARATOR = Regex(
    "(?:(?:$SETTING_CHANGE(?:から)?|[にへで])?$FIELD_PUNCTUATION|$SETTING_CHANGE(?:から)?|で|と)" +
        "(?:$FIELD_CONJUNCTION)?|$FIELD_CONJUNCTION",
)
private val SETTING_END = Regex("(?:$SETTING_CHANGE|$START_SETTING|運転して|で|に|へ)$")
private val START_SETTING_END = Regex("$START_SETTING|運転して")
private val RELATIVE_FAN = Regex("(?:$SMALL_CHANGE)?$FAN_PREFIX(?:$SMALL_CHANGE)?(?:($INTEGER)(?:段階|段|レベル|つ)(?:だけ)?)?($UP_FAN_WORDS|$DOWN_FAN_WORDS)")
private val RELATIVE_TEMPERATURE = Regex("(?:$SMALL_CHANGE)?$TEMPERATURE_PREFIX(?:$SMALL_CHANGE)?(?:($DECIMAL|半)(℃|度|段階|段)(?:だけ)?)?($UP_TEMPERATURE_WORDS|$DOWN_TEMPERATURE_WORDS)")
private val RELATIVE_DEGREES = Regex("($DECIMAL|半)(℃|度)(?:だけ)?($UP_TEMPERATURE_WORDS|$DOWN_TEMPERATURE_WORDS)")
private val RELATIVE_MODE_SEPARATOR = Regex("^[、,]*(?:の|で|を)?[、,]*")
private val UP_FAN = Regex(UP_FAN_WORDS)
private val UP_TEMPERATURE = Regex(UP_TEMPERATURE_WORDS)
private val SWING = Regex("(?:スイング|スウィング)(?:(?:を|は)?(?:切り替えて|切替|切り替え|トグルして)|ボタン(?:を)?押して)")
private val TILT = Regex("(?:上下の)?(?:風向き?|ルーバー)(?:(?:を|は)?(?:(?:一|1)段)?(?:変えて|切り替えて|進めて|動かして)|ボタン(?:を)?押して)")
private val WIND_POSITION = Regex("(?:(?:上下|左右)の)?(?:風向き?|ルーバー|スイング|スウィング).*(?:して|止めて|入れて|切って|上げて|下げて|押して|に|で)")
private val UNSPECIFIED_SETTING = Regex("(?:[1-5]にして|快適にして|(?:$SMALL_CHANGE)?(?:涼しくして|冷やして|暖かくして|温かくして|暖めて|弱めて|強めて|弱くして|強くして))")
private val UNSPECIFIED_FAN = Regex("$FAN_PREFIX(?:調整して|変えて|変更して|切り替えて)")
private const val FAN_SETTING_REPLY = "風量を指定してください。『エアコンの風量を強にして』『エアコンの風量を3にして』『エアコンの風量を1段上げて』のように言えます。"
private const val SETTING_REPLY = "温度か風量を指定してください。『エアコンを26℃にして』『エアコンを微風にして』のように言えます。"
private const val WIND_REPLY = "風向は1段ずつ、スイングは現在の状態から切り替えられます。『エアコンの風向を変えて』または『エアコンのスイングを切り替えて』と指定してください。"
