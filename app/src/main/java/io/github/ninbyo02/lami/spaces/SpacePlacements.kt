package io.github.ninbyo02.lami.spaces

import org.json.JSONArray
import org.json.JSONObject

internal enum class SpaceLocation { SIDEBAR, TAB }

internal data class SpacePlacements(
    val sidebar: List<String> = emptyList(),
    val tabs: List<String> = emptyList(),
) {
    operator fun get(location: SpaceLocation): List<String> = when (location) {
        SpaceLocation.SIDEBAR -> sidebar
        SpaceLocation.TAB -> tabs
    }

    fun withOrder(location: SpaceLocation, ids: List<String>): SpacePlacements = when (location) {
        SpaceLocation.SIDEBAR -> copy(sidebar = ids)
        SpaceLocation.TAB -> copy(tabs = ids)
    }

    fun toJson(): JSONObject = JSONObject()
        .put("sidebar", JSONArray(sidebar))
        .put("tabs", JSONArray(tabs))

    companion object {
        fun fromJson(json: JSONObject) = SpacePlacements(
            sidebar = json.optJSONArray("sidebar").spaceIds(),
            tabs = json.optJSONArray("tabs").spaceIds(),
        )

        private fun JSONArray?.spaceIds(): List<String> {
            if (this == null) return emptyList()
            return List(length()) { optString(it) }.filter(::isSpaceId).distinct()
        }
    }
}

internal data class SpaceCatalog(val spaces: List<SpaceVersion>, val placements: SpacePlacements) {
    private val byId = spaces.associateBy(SpaceVersion::id)

    operator fun get(id: String): SpaceVersion? = byId[id]

    fun pinned(location: SpaceLocation): List<SpaceVersion> = placements[location].mapNotNull(byId::get)
}
