package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import org.json.JSONArray
import org.json.JSONObject

internal data class SparkLightingApprovalTarget(
    val deviceId: String,
    val actionId: String,
    val deviceRevision: String,
    val deviceName: String,
    val operationLabel: String,
)

/** The catalog revision binds the approval to the saved signal and Nature Remo destination. */
internal class SparkLightingApprovalStore(context: Context) {
    private val file = AtomicFile(File(context.applicationContext.filesDir, "laya-lighting-approvals.json"))

    fun isAllowed(target: SparkLightingApprovalTarget): Boolean = synchronized(lock) {
        runCatching { read().any { it.matches(target) } }.getOrDefault(false)
    }

    fun allow(target: SparkLightingApprovalTarget): Boolean = synchronized(lock) {
        runCatching {
            val current = read()
            if (current.any { it == target }) return@synchronized true
            write(current.filterNot { it.deviceId == target.deviceId && it.actionId == target.actionId } + target)
            read().any { it.matches(target) }
        }.getOrDefault(false)
    }

    fun approvals(): List<SparkLightingApprovalTarget> = synchronized(lock) { read() }

    fun revoke(target: SparkLightingApprovalTarget): Boolean = synchronized(lock) {
        runCatching {
            val current = read()
            val remaining = current.filterNot { it.matches(target) }
            if (remaining.size != current.size) write(remaining)
            read().none { it.matches(target) }
        }.getOrDefault(false)
    }

    private fun read(): List<SparkLightingApprovalTarget> {
        val bytes = try { file.readFully() } catch (_: FileNotFoundException) { return emptyList() }
        val root = JSONObject(bytes.toString(Charsets.UTF_8))
        check(root.getInt("version") == 1)
        val entries = root.getJSONArray("approvals")
        return List(entries.length()) { index ->
            val entry = entries.getJSONObject(index)
            SparkLightingApprovalTarget(
                entry.getString("device_id"), entry.getString("action_id"), entry.getString("revision"),
                entry.getString("device_name"), entry.getString("operation_label"),
            )
        }
    }

    private fun write(entries: List<SparkLightingApprovalTarget>) {
        val approvals = JSONArray(entries.map { entry ->
            JSONObject().put("device_id", entry.deviceId).put("action_id", entry.actionId)
                .put("revision", entry.deviceRevision).put("device_name", entry.deviceName)
                .put("operation_label", entry.operationLabel)
        })
        val bytes = JSONObject().put("version", 1).put("approvals", approvals).toString().toByteArray(Charsets.UTF_8)
        val output = file.startWrite()
        try {
            output.write(bytes)
            file.finishWrite(output)
        } catch (failure: Exception) {
            file.failWrite(output)
            throw failure
        }
    }

    private fun SparkLightingApprovalTarget.matches(other: SparkLightingApprovalTarget): Boolean =
        deviceId == other.deviceId && actionId == other.actionId && deviceRevision == other.deviceRevision

    private companion object {
        val lock = Any()
    }
}
