package io.github.ninbyo02.remotest

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

enum class RemoSignalParseError { MALFORMED_JSON, INVALID_ROOT, MISSING_FIELD, INVALID_FIELD }

class RemoSignalParseException(
    message: String,
    val kind: RemoSignalParseError,
    val field: String? = null,
    cause: Throwable? = null,
    val observedFrequencyKhz: Int? = null,
) : IllegalArgumentException(message, cause)

/** A raw Nature Remo signal. Frequencies are in kHz; each data item is in microseconds. */
data class RemoSignal(val format: String, val freq: Int, val data: List<Int>) {
    init {
        if (format != "us") invalidField("format", "受信データの単位（format）が対応する us 形式ではありません。")
        if (freq !in 30..80) throw RemoSignalParseException(
            "受信データの周波数（freq）は $freq kHz で、対応範囲の 30〜80 kHz ではありません。",
            RemoSignalParseError.INVALID_FIELD,
            "freq",
            observedFrequencyKhz = freq,
        )
        if (data.isEmpty()) invalidField("data", "受信データに赤外線の時間区間がありません（data が空です）。")
        val negativeIndex = data.indexOfFirst { it < 0 }
        if (negativeIndex >= 0) invalidField("data[$negativeIndex]", "受信データの時間区間に負の値が含まれています。")
    }

    val frequencyKhz: Int get() = freq

    /** The number of alternating on/off time intervals, not the number of button presses. */
    val pulseCount: Int get() = data.size

    val prettyJson: String get() = asJsonObject().toString(2)

    fun toJson(): String = asJsonObject().toString()

    private fun asJsonObject(): JSONObject = JSONObject()
        .put("format", format)
        .put("freq", freq)
        .put("data", JSONArray(data))

    companion object {
        /** Parse and validate a complete signal. Missing or incorrectly typed fields are errors. */
        fun parse(json: String): RemoSignal {
            try {
                val tokenizer = JSONTokener(json)
                val root = tokenizer.nextValue()
                if (root !is JSONObject || tokenizer.nextClean() != '\u0000') {
                    throw RemoSignalParseException(
                        "Remo の応答が、赤外線信号を表す 1 個の JSON オブジェクトではありません。",
                        RemoSignalParseError.INVALID_ROOT,
                    )
                }
                val format = required(root, "format")
                if (format !is String) invalidField("format", "受信データの単位（format）が文字列ではありません。")
                val freq = integer(required(root, "freq"), "freq")
                val array = required(root, "data")
                if (array !is JSONArray) invalidField("data", "受信データの時間区間（data）が配列ではありません。")
                return RemoSignal(format, freq, List(array.length()) { index ->
                    integer(array.get(index), "data[$index]")
                })
            } catch (error: JSONException) {
                throw RemoSignalParseException(
                    "Remo の応答を JSON として読み取れませんでした。",
                    RemoSignalParseError.MALFORMED_JSON,
                    cause = error,
                )
            }
        }

        private fun required(root: JSONObject, key: String): Any {
            if (!root.has(key)) {
                throw RemoSignalParseException(
                    "Remo の応答に必要な項目「$key」が含まれていません。",
                    RemoSignalParseError.MISSING_FIELD,
                    key,
                )
            }
            return root.get(key)
        }

        private fun integer(value: Any, field: String): Int {
            if (value !is Int && value !is Long) invalidField(field, "受信データの「$field」が整数ではありません。")
            val number = (value as Number).toLong()
            if (number !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong())
                invalidField(field, "受信データの「$field」が整数の範囲を超えています。")
            return number.toInt()
        }

        private fun invalidField(field: String, message: String): Nothing =
            throw RemoSignalParseException(message, RemoSignalParseError.INVALID_FIELD, field)
    }
}
