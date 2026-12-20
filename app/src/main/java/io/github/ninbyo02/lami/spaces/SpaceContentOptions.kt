package io.github.ninbyo02.lami.spaces

import org.jsoup.Jsoup

internal enum class SpaceNativePanel(val tag: String) {
    GMAIL("gmail"), HOTMAIL("hotmail"), DRIVE("drive"), TASKS("tasks"),
}

internal data class SpaceContentOptions(
    val calendar: Boolean = false,
    val weather: Boolean = false,
    val nativePanels: Set<SpaceNativePanel> = emptySet(),
) {
    companion object {
        fun fromPage(page: String): SpaceContentOptions {
            val document = Jsoup.parse(page)
            val requested = document.head().select("meta[name=lami-connections]")
                .flatMap { it.attr("content").lowercase().split(Regex("[,\\s]+")) }
                .toSet()
            return SpaceContentOptions(
                calendar = document.selectFirst("[$SPACE_CALENDAR_SLOT]") != null,
                weather = document.selectFirst("[$SPACE_WEATHER_SLOT]") != null,
                nativePanels = SpaceNativePanel.entries.filterTo(mutableSetOf()) { it.tag in requested },
            )
        }
    }
}
