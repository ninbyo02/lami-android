package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.infrared.RemoteControlApi
import io.github.ninbyo02.lami.infrared.RemoteControlCatalogResult
import io.github.ninbyo02.lami.infrared.RemoteControlResult
import io.github.ninbyo02.lami.infrared.RemoteControlStatus
import io.github.ninbyo02.lami.infrared.ToshibaAcState

/**
 * Created once per explicit agent request. Short references reduce transcription errors without
 * changing the common API's stable identifiers or granting authority from model-generated text.
 * References survive catalog refreshes only within this instance. A changed real revision gets
 * a new reference, preserving both the agent's fresh-catalog check and the API's revision guard.
 */
internal class ApiRemoteControlChatTools(private val api: RemoteControlApi) : RemoteControlChatTools {
    private val monitor = Any()
    private val devices = LinkedHashMap<String, String>() // Real device -> scoped reference.
    private val deviceRefs = HashMap<String, String>()
    private val operations = LinkedHashMap<Operation, String>()
    private val operationRefs = HashMap<String, Operation>()
    private val revisions = LinkedHashMap<Revision, String>()
    private val revisionRefs = HashMap<String, Revision>()

    override fun catalog(): RemoteControlCatalogResult {
        val result = api.catalog()
        if (!result.ok) return result.copy(devices = emptyList())
        return synchronized(monitor) {
            result.copy(devices = result.devices.map { device ->
                val deviceRef = devices.getOrPut(device.id) {
                    "d${devices.size + 1}".also { deviceRefs[it] = device.id }
                }
                val revision = Revision(device.id, device.revision)
                val revisionRef = revisions.getOrPut(revision) {
                    "r${revisions.size + 1}".also { revisionRefs[it] = revision }
                }
                device.copy(id = deviceRef, revision = revisionRef, actions = device.actions.map { action ->
                    val operation = Operation(device.id, action.id)
                    val operationRef = operations.getOrPut(operation) {
                        "a${operations.size + 1}".also { operationRefs[it] = operation }
                    }
                    action.copy(id = operationRef, deviceRevision = revisionRef)
                })
            })
        }
    }

    override fun press(deviceId: String, operationId: String, requestId: String, revision: String): RemoteControlResult {
        val target = synchronized(monitor) {
            val realDevice = deviceRefs[deviceId] ?: return@synchronized null
            val operation = operationRefs[operationId]?.takeIf { it.deviceId == realDevice } ?: return@synchronized null
            val version = revisionRefs[revision]?.takeIf { it.deviceId == realDevice } ?: return@synchronized null
            Triple(realDevice, operation.actionId, version.value)
        } ?: return invalidReference()
        return api.press(target.first, target.second, requestId, expectedRevision = target.third)
    }

    override fun setAcState(deviceId: String, state: ToshibaAcState, requestId: String, revision: String): RemoteControlResult {
        val target = synchronized(monitor) {
            val realDevice = deviceRefs[deviceId] ?: return@synchronized null
            val version = revisionRefs[revision]?.takeIf { it.deviceId == realDevice } ?: return@synchronized null
            realDevice to version.value
        } ?: return invalidReference()
        return api.setAcState(target.first, state, requestId, expectedRevision = target.second)
    }

    private fun invalidReference() = RemoteControlResult(RemoteControlStatus.REJECTED,
        "この依頼の一覧で確認した機器・操作・版の参照を使用してください。送信は行っていません。")
    private data class Operation(val deviceId: String, val actionId: String)
    private data class Revision(val deviceId: String, val value: String)
}
