package io.github.ninbyo02.lami.spaces

import org.json.JSONObject

internal enum class SpaceRuntimeErrorKind { EXCEPTION, REJECTION, MODULE_LOAD }

internal data class SpaceRuntimeError(
    val kind: SpaceRuntimeErrorKind,
    val message: String?,
    val line: Int?,
    val column: Int?,
) {
    companion object {
        private const val PREFIX = "LAMI_SPACE_ERROR "
        private const val MAX_MESSAGE_LENGTH = 320

        fun fromConsole(text: String): SpaceRuntimeError? {
            if (!text.startsWith(PREFIX) || text.length > 4_096) return null
            val payload = runCatching { JSONObject(text.substring(PREFIX.length)) }.getOrNull() ?: return null
            val kind = when (payload.optString("kind")) {
                "exception" -> SpaceRuntimeErrorKind.EXCEPTION
                "rejection" -> SpaceRuntimeErrorKind.REJECTION
                "module" -> SpaceRuntimeErrorKind.MODULE_LOAD
                else -> return null
            }
            val message = payload.optString("message").take(MAX_MESSAGE_LENGTH)
                .map { if (it.isISOControl()) ' ' else it }.joinToString("").trim().takeIf(String::isNotEmpty)
            return SpaceRuntimeError(
                kind,
                message,
                payload.optInt("line").takeIf { it > 0 },
                payload.optInt("column").takeIf { it > 0 },
            )
        }
    }
}
