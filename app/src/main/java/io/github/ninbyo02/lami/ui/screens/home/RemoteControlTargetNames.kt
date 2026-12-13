package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.infrared.RemoteControlDeviceInfo
import java.text.Normalizer
import java.util.Locale

/** Preserve a registered name such as ラミエアコン when there is no delimiter after ラミ. */
internal fun stripRemoteControlAddress(phrase: String, devices: List<RemoteControlDeviceInfo>): String {
    val addressed = phrase.replaceFirst(REMOTE_CONTROL_ACKNOWLEDGEMENT, "")
    val vocative = REMOTE_CONTROL_VOCATIVE.find(addressed) ?: return addressed
    if (vocative.groups[1] == null && devices.any { device ->
            val name = normalizedRemoteControlName(device.name)
            name.length > vocative.value.length && addressed.startsWith(name)
        }) return addressed
    return addressed.drop(vocative.value.length)
}

/** Short names inside the same occurrence of a longer formal name are not separate selections. */
internal fun remoteControlExplicitNamedDeviceIds(text: String, devices: List<RemoteControlDeviceInfo>): Set<String> {
    val phrase = normalizedRemoteControlName(text)
    val names = devices.groupBy { normalizedRemoteControlName(it.name) }.filterKeys { it.isNotEmpty() }
    val longestEnd = IntArray(phrase.length)
    fun occurrences(name: String, visit: (Int, Int) -> Unit) {
        var start = phrase.indexOf(name)
        while (start >= 0) { visit(start, start + name.length); start = phrase.indexOf(name, start + 1) }
    }
    names.keys.forEach { name -> occurrences(name) { start, end -> longestEnd[start] = maxOf(longestEnd[start], end) } }
    val before = IntArray(phrase.length)
    var maximum = 0
    longestEnd.indices.forEach { index -> before[index] = maximum; maximum = maxOf(maximum, longestEnd[index]) }
    val selected = LinkedHashSet<String>()
    names.forEach { (name, matches) ->
        var explicit = false
        occurrences(name) { start, end ->
            if (longestEnd[start] <= end && before[start] < end) explicit = true
        }
        if (explicit) selected.addAll(matches.map { it.id })
    }
    return selected
}

private fun normalizedRemoteControlName(value: String) =
    Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT).replace(Regex("\\s+"), "")

private val REMOTE_CONTROL_ACKNOWLEDGEMENT = Regex("^(?:オッケー|オーケー|ok)[!、,。:]+")
private val REMOTE_CONTROL_VOCATIVE = Regex("^(?:ラミィ|ラミー|らみぃ|らみー|ラミ|らみ|lami)([、,:!])?")
