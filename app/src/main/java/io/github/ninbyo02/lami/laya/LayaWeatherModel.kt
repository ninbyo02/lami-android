package io.github.ninbyo02.lami.laya

import java.io.File
import org.json.JSONObject

/** The learned weather router shares Laya's five-logit HTP interface. */
internal class LayaWeatherModel private constructor(
    val prompt: LayaRoutingPrompt,
    private val minimumWeatherMargin: Double,
    private val maximumOtherMargin: Double,
) {
    fun classify(logits: FloatArray): Boolean? {
        if (logits.size != CHOICE_COUNT || logits.any { !it.isFinite() }) return null
        val other = (1 until CHOICE_COUNT).maxOf { logits[it] }
        val margin = logits[0].toDouble() - other
        return when {
            margin >= minimumWeatherMargin -> true
            margin <= maximumOtherMargin -> false
            else -> null
        }
    }

    companion object {
        private const val CHOICE_COUNT = 5
        private const val MAX_CONFIG_BYTES = 16_384L
        private const val INPUT_LENGTH = 256

        fun load(config: File): LayaWeatherModel {
            require(config.length() in 1L..MAX_CONFIG_BYTES) { "Missing or invalid Laya weather router configuration" }
            val json = JSONObject(config.readText())
            require(json.getInt("version") == 1) { "Unsupported Laya weather router configuration" }

            val ids = json.getJSONArray("input_ids")
            val markers = json.getJSONArray("marker_positions")
            require(ids.length() in CHOICE_COUNT until INPUT_LENGTH && markers.length() == CHOICE_COUNT)
            val inputIds = IntArray(ids.length(), ids::getInt)
            val positions = IntArray(markers.length(), markers::getInt)
            val mask = LayaRouteV2Prefix.ids[LayaRouteV2Prefix.markers.first()]
            require(inputIds.all { it >= 0 })
            require(positions.indices.all { index ->
                val position = positions[index]
                position in inputIds.indices && inputIds[position] == mask &&
                    (index == 0 || position > positions[index - 1])
            }) { "Invalid Laya weather router marker positions" }

            val minimumWeatherMargin = json.getDouble("minimum_weather_margin")
            val maximumOtherMargin = json.getDouble("maximum_other_margin")
            require(minimumWeatherMargin.isFinite() && maximumOtherMargin.isFinite() &&
                maximumOtherMargin < minimumWeatherMargin
            ) { "Invalid Laya weather router confidence margins" }

            return LayaWeatherModel(LayaRoutingPrompt(inputIds, positions), minimumWeatherMargin, maximumOtherMargin)
        }
    }
}
