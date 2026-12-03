package io.github.ninbyo02.lami.ui.screens.home

import kotlin.math.abs

internal data class GroupPhotoBox(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val centerX get() = (left + right) / 2f
    val centerY get() = (top + bottom) / 2f
    val width get() = right - left
    val height get() = bottom - top
}

internal data class GroupPhotoFrame(
    val faces: List<GroupPhotoBox>,
    val people: List<GroupPhotoBox>,
    val timeMs: Long,
)

internal enum class GroupPhotoAdjustment(val message: String) {
    LEFT("カメラを少し左へ向けてください。"),
    RIGHT("カメラを少し右へ向けてください。"),
    UP("カメラを少し上へ向けてください。"),
    DOWN("カメラを少し下へ向けてください。"),
    MORE_ROOM("少し離れて、全員が画面に入るようにしてください。"),
    CLOSER("顔が小さく見えます。みなさん、少し寄ってください。"),
}

internal const val GROUP_PHOTO_MAX_FRAME_AGE_MS = 900L
internal val groupPhotoCountRange = 2..20

internal fun groupPhotoAdjustment(frame: GroupPhotoFrame, expectedCount: Int): GroupPhotoAdjustment? {
    val bounds = frame.faces.ifEmpty { frame.people }
    if (bounds.isEmpty()) return null

    val left = bounds.minOf { it.left } < 0.045f
    val right = bounds.maxOf { it.right } > 0.955f
    val top = frame.faces.any { it.top < 0.045f }
    val bottom = frame.faces.any { it.bottom > 0.955f }
    return when {
        (left && right) || (top && bottom) -> GroupPhotoAdjustment.MORE_ROOM
        left -> GroupPhotoAdjustment.LEFT
        right -> GroupPhotoAdjustment.RIGHT
        top -> GroupPhotoAdjustment.UP
        bottom -> GroupPhotoAdjustment.DOWN
        frame.faces.size == expectedCount && frame.faces.any { it.width < 0.04f || it.height < 0.05f } ->
            GroupPhotoAdjustment.CLOSER
        else -> null
    }
}

internal fun groupPhotoIsFramed(frame: GroupPhotoFrame, expectedCount: Int): Boolean =
    frame.faces.size == expectedCount && groupPhotoAdjustment(frame, expectedCount) == null &&
        !groupPhotoHasExtraPerson(frame, expectedCount)

internal fun groupPhotoHasExtraPerson(frame: GroupPhotoFrame, expectedCount: Int): Boolean =
    frame.people.size > expectedCount && frame.people.any { person ->
        frame.faces.none { face ->
            face.centerX in person.left..person.right &&
                face.centerY in (person.top - 0.04f)..(person.top + person.height * 0.65f)
        }
    }

internal class GroupPhotoStability(private val expectedCount: Int) {
    private var first: GroupPhotoFrame? = null
    private var lastTimeMs: Long? = null
    private var consecutiveFrames = 0

    fun observe(frame: GroupPhotoFrame) {
        val previousTime = lastTimeMs
        if (previousTime != null && frame.timeMs <= previousTime) return
        if (!groupPhotoIsFramed(frame, expectedCount)) {
            reset()
            return
        }
        val anchor = first
        if (anchor == null || previousTime == null || frame.timeMs - previousTime > GROUP_PHOTO_MAX_FRAME_AGE_MS ||
            !sameFraming(anchor.faces, frame.faces)
        ) {
            first = frame
            consecutiveFrames = 0
        }
        lastTimeMs = frame.timeMs
        consecutiveFrames++
    }

    fun ready(nowMs: Long): Boolean {
        val start = first?.timeMs ?: return false
        val latest = lastTimeMs ?: return false
        return consecutiveFrames >= 3 && latest - start >= 650L &&
            nowMs - latest in 0..GROUP_PHOTO_MAX_FRAME_AGE_MS
    }

    fun readyAfterCue(nowMs: Long, cueStartedMs: Long): Boolean = ready(nowMs) &&
        first?.timeMs?.let { it <= cueStartedMs } == true &&
        lastTimeMs?.let { it > cueStartedMs } == true

    fun reset() {
        first = null
        lastTimeMs = null
        consecutiveFrames = 0
    }

    private fun sameFraming(first: List<GroupPhotoBox>, current: List<GroupPhotoBox>): Boolean {
        val unmatched = current.toMutableList()
        for (face in first) {
            val match = unmatched.indexOfFirst {
                abs(face.centerX - it.centerX) <= 0.045f && abs(face.centerY - it.centerY) <= 0.045f &&
                    abs(face.width - it.width) <= 0.045f && abs(face.height - it.height) <= 0.045f
            }
            if (match < 0) return false
            unmatched.removeAt(match)
        }
        return true
    }
}

internal fun groupPhotoSpokenCount(text: String): Int? {
    val count = spokenGroupPhotoCount.find(text)?.groupValues?.get(1)
        ?: text.trim { it.isWhitespace() || it in "。．.!！?？、," }
    val number = count.map { if (it in '０'..'９') '0' + (it - '０') else it }.joinToString("").toIntOrNull()
        ?: when (count) {
            "十" -> 10
            "二十" -> 20
            else -> {
                val digit = "一二三四五六七八九".indexOf(count.lastOrNull() ?: return null) + 1
                when {
                    digit == 0 -> null
                    count.length == 1 -> digit
                    count.length == 2 && count.startsWith('十') -> 10 + digit
                    else -> null
                }
            }
        }
    return number?.takeIf { it in groupPhotoCountRange }
}

private val spokenGroupPhotoCount = Regex("(?<![\\d.．+＋−－-])([0-9０-９]+|[〇零一二三四五六七八九十百千万]+)\\s*人")
