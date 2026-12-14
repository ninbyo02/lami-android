package io.github.ninbyo02.lami.math

/** A dimension expressed in powers of volts and amperes. */
internal data class ElectricalDimension(val voltage: Int, val current: Int) {
    operator fun plus(other: ElectricalDimension) =
        ElectricalDimension(voltage + other.voltage, current + other.current)

    operator fun minus(other: ElectricalDimension) =
        ElectricalDimension(voltage - other.voltage, current - other.current)

    companion object {
        val SCALAR = ElectricalDimension(0, 0)
        val VOLTAGE = ElectricalDimension(1, 0)
        val CURRENT = ElectricalDimension(0, 1)
        val RESISTANCE = ElectricalDimension(1, -1)
        val POWER = ElectricalDimension(1, 1)
    }
}

internal enum class ElectricalUnit(
    val symbol: String,
    val japanese: String,
    val dimension: ElectricalDimension,
    val scalePower: Int = 0,
) {
    VOLT("V", "ボルト", ElectricalDimension.VOLTAGE),
    MILLIVOLT("mV", "ミリボルト", ElectricalDimension.VOLTAGE, -3),
    MICROVOLT("µV", "マイクロボルト", ElectricalDimension.VOLTAGE, -6),
    KILOVOLT("kV", "キロボルト", ElectricalDimension.VOLTAGE, 3),
    AMPERE("A", "アンペア", ElectricalDimension.CURRENT),
    MILLIAMPERE("mA", "ミリアンペア", ElectricalDimension.CURRENT, -3),
    MICROAMPERE("µA", "マイクロアンペア", ElectricalDimension.CURRENT, -6),
    KILOAMPERE("kA", "キロアンペア", ElectricalDimension.CURRENT, 3),
    OHM("Ω", "オーム", ElectricalDimension.RESISTANCE),
    MILLIOHM("mΩ", "ミリオーム", ElectricalDimension.RESISTANCE, -3),
    KILOOHM("kΩ", "キロオーム", ElectricalDimension.RESISTANCE, 3),
    MEGOHM("MΩ", "メガオーム", ElectricalDimension.RESISTANCE, 6),
    WATT("W", "ワット", ElectricalDimension.POWER),
    MILLIWATT("mW", "ミリワット", ElectricalDimension.POWER, -3),
    KILOWATT("kW", "キロワット", ElectricalDimension.POWER, 3),
    ;

    companion object {
        private val symbols = entries.associateBy(ElectricalUnit::symbol)
        private val baseUnits = entries.filter { it.scalePower == 0 }.associateBy(ElectricalUnit::dimension)
        private val alternatives = symbols.keys.sortedByDescending(String::length).joinToString("|", transform = Regex::escape)
        private val pattern = Regex("""\s*($alternatives)(?![\p{L}\p{N}_])""")
        private val ohm = Regex("""\\Omega(?![A-Za-z])""")
        private val micro = Regex("""\\mu\s*(?=[VAW](?![A-Za-z]))""")
        private val styledUnit = Regex("""\\(?:text|textrm|mathrm)\{\s*([^{}]+?)\s*\}""")

        fun base(dimension: ElectricalDimension): ElectricalUnit? = baseUnits[dimension]

        /** Matches a unit suffix after a numeric literal. */
        fun matchAt(source: String, offset: Int): Pair<ElectricalUnit, Int>? {
            val match = pattern.matchAt(source, offset) ?: return null
            return symbols.getValue(match.groupValues[1]) to match.range.last + 1
        }

        fun normalizeTex(source: String): String {
            val symbolsInTex = source.replace(ohm, "Ω").replace(micro, "µ").replace('Ω', 'Ω').replace('μ', 'µ')
            return styledUnit.replace(symbolsInTex) { match ->
                val symbol = match.groupValues[1].trim()
                if (symbol in symbols) symbol else match.value
            }
        }
    }
}
