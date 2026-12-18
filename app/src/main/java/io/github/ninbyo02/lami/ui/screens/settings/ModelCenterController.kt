package io.github.ninbyo02.lami.ui.screens.settings

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import io.github.ninbyo02.lami.geniex.readGenieXDeviceCapabilities
import io.github.ninbyo02.lami.models.ModelCenterDevice
import io.github.ninbyo02.lami.models.ModelCenterCatalog
import io.github.ninbyo02.lami.models.ModelDownloadProgress
import io.github.ninbyo02.lami.models.ModelPackage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

internal data class ModelCenterState(
    val running: Boolean = false,
    val progress: ModelDownloadProgress? = null,
    val message: String? = null,
    val failed: Boolean = false,
    val activeModelId: String? = null,
    val stopping: Boolean = false,
    val activeWithProjector: Boolean? = null,
    val activeUnmeteredOnly: Boolean? = null,
)

/** Screen-owned facade; actual user-initiated transfers are owned by JobScheduler. */
internal class ModelCenterController(
    context: Context,
    private val scope: CoroutineScope,
) {
    private val app = context.applicationContext
    val state = ModelDownloadJobs.session.state
    private var discardJob: Job? = null

    init { ModelDownloadJobs.refresh(app) }

    fun download(model: ModelPackage, withProjector: Boolean, unmeteredOnly: Boolean) {
        ModelDownloadJobs.schedule(app, model, withProjector, unmeteredOnly)
    }

    fun availableBytes(): Long = app.filesDir.usableSpace

    fun deviceSnapshot(): Pair<ModelCenterDevice, Map<String, Long>> {
        val am = app.getSystemService(ActivityManager::class.java)
        val memory = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memory)
        val runtime = readGenieXDeviceCapabilities(app)
        val device = ModelCenterDevice(Build.SOC_MODEL, memory.totalMem, memory.availMem,
            am?.isLowRamDevice ?: true, availableBytes(), runtime.cpu, runtime.gpu, runtime.npu)
        // Presence is a storage estimate only: integrity is always rechecked before registration.
        val present = buildMap {
            for (model in ModelCenterCatalog.packages) {
                val staging = modelDownloadDirectory(app, model)
                for (pin in model.artifacts) {
                    val part = staging.resolve(pin.name + ".part")
                    val installed = installedModelArtifact(app.filesDir, model, pin)
                    val size = if (installed.isFile && installed.length() == pin.bytes) pin.bytes
                        else if (part.isFile && part.canonicalFile == part.absoluteFile) part.length().coerceAtMost(pin.bytes)
                        else 0L
                    put(pin.sha256, size)
                }
            }
        }
        return device to present
    }

    fun inventory(registry: ModelInventoryRegistry, checkCancellation: () -> Unit): ModelInventorySnapshot =
        ModelInventory.read(app.filesDir, app.noBackupFilesDir, registry, io.github.ninbyo02.lami.BuildConfig.DEBUG, checkCancellation)

    fun deleteRegistered(model: io.github.ninbyo02.lami.geniex.GenieXModel) {
        ModelDownloadJobs.refresh(app)
        val token = UUID.randomUUID().toString()
        val session = ModelDownloadJobs.session
        if (!session.reserve(token, "inventory-delete") ||
            !session.activate(token, "inventory-delete")) return
        discardJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            var result = ModelCenterState(message = "使用していない登録済みモデルを削除しました。")
            try {
                LocalModelImport.deleteGguf(app, SettingsPreferences(app), model)
            } catch (cancelled: CancellationException) {
                result = ModelCenterState(message = "削除処理を終了しました。保存状態を確認してください。")
                throw cancelled
            } catch (failure: Exception) {
                result = ModelCenterState(message = failure.message?.take(180) ?: "モデルを削除できませんでした。", failed = true)
            } finally {
                session.finish(token, result)
            }
        }
    }

    fun pause() {
        if (discardJob?.isActive == true) discardJob?.cancel()
        else ModelDownloadJobs.cancel(app)
    }

    fun discard(model: ModelPackage) {
        if (model !in ModelCenterCatalog.packages) return
        ModelDownloadJobs.refresh(app)
        val token = UUID.randomUUID().toString()
        val session = ModelDownloadJobs.session
        if (!session.reserve(token, model.id) || !session.activate(token, model.id)) return
        discardJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            var result = ModelCenterState(message = "途中ファイルを削除しました。")
            try {
                withContext(Dispatchers.IO) { ModelTransferEngine.discard(app, model) }
            } catch (cancelled: CancellationException) {
                result = ModelCenterState(message = "削除処理を停止しました。")
                throw cancelled
            } catch (_: Exception) {
                result = ModelCenterState(message = "途中ファイルを削除できませんでした。", failed = true)
            } finally {
                session.finish(token, result)
            }
        }
    }
}
