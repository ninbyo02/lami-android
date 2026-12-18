package io.github.ninbyo02.lami.ui.screens.settings

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import io.github.ninbyo02.lami.models.DownloadedModelFile
import io.github.ninbyo02.lami.models.ModelCenterCatalog
import io.github.ninbyo02.lami.models.ModelDownloadProgress
import io.github.ninbyo02.lami.models.ModelPackage
import io.github.ninbyo02.lami.models.PinnedModelDownloader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class ModelCenterState(
    val running: Boolean = false,
    val progress: ModelDownloadProgress? = null,
    val message: String? = null,
    val failed: Boolean = false,
)

/** Keeps work alive across settings lazy-list scrolling; leaving settings pauses it.
 * Serialized across controller instances, with disk staging surviving app/process restarts.
 */
internal class ModelCenterController(
    context: Context,
    private val scope: CoroutineScope,
    private val prefs: SettingsPreferences,
) {
    private val app = context.applicationContext
    private val downloader = PinnedModelDownloader()
    private val mutableState = MutableStateFlow(ModelCenterState())
    val state = mutableState.asStateFlow()
    private var job: Job? = null

    private fun directory(model: ModelPackage): java.io.File {
        val root = app.noBackupFilesDir.canonicalFile
        val expected = root.resolve("model-downloads/${model.id}/${model.revision}")
        check(expected.canonicalFile == expected) { "無効なダウンロード保存先です" }
        return expected
    }

    fun download(model: ModelPackage, withProjector: Boolean, unmeteredOnly: Boolean) {
        if (job?.isCompleted == false || model !in ModelCenterCatalog.packages) return
        mutableState.value = ModelCenterState(running = true)
        job = scope.launch {
            try {
                transferLock.withLock {
                    withContext(Dispatchers.IO) {
                        val files = model.files(withProjector)
                        val total = files.sumOf { it.bytes }
                        val staging = directory(model)
                        check(staging.isDirectory || staging.mkdirs()) { "ダウンロード保存先を作成できません" }
                        val body = app.filesDir.resolve("local_models/geniex/${model.body.sha256}.gguf")
                        val reused = if (body.isFile && body.length() == model.body.bytes) {
                            mutableState.value = ModelCenterState(true, ModelDownloadProgress(0, total, "既存モデルを検証中"))
                            check(PinnedModelDownloader.sha256(body) == model.body.sha256) {
                                "既存モデルのSHA-256が一致しません。上書きしません"
                            }
                            true
                        } else false
                        val required = files.sumOf { pin ->
                            if (pin == model.body && reused) 0L
                            else (pin.bytes - staging.resolve(pin.name + ".part").length().coerceAtMost(pin.bytes))
                        }
                        check(required <= staging.usableSpace) { "モデルを保存する空き容量がありません" }
                        var completed = 0L
                        val downloads = files.map { pin ->
                            val result = if (pin == model.body && reused) DownloadedModelFile(pin, body)
                            else downloader.fetch(model, pin, staging, { checkNetwork(unmeteredOnly) }) { bytes, phase ->
                                mutableState.value = ModelCenterState(true, ModelDownloadProgress(completed + bytes, total, phase))
                            }
                            completed += pin.bytes
                            result
                        }
                        mutableState.value = ModelCenterState(true, ModelDownloadProgress(total, total, "互換性を検証して登録中"))
                        LocalModelImport.registerDownload(app, prefs, model, downloads)
                        mutableState.value = ModelCenterState(message = "登録しました。「GenieXモデル」の選択から利用できます。")
                    }
                }
            } catch (cancelled: CancellationException) {
                mutableState.value = ModelCenterState(message = "処理を停止しました。登録状態を確認し、未完了なら同じモデルを選択して再開できます。")
                throw cancelled
            } catch (failure: Exception) {
                mutableState.value = ModelCenterState(
                    message = when (failure) {
                        is IllegalStateException, is IllegalArgumentException -> failure.message?.take(160) ?: "登録に失敗しました"
                        is java.io.IOException -> "取得または検証に失敗しました。通信と空き容量を確認して再開してください。"
                        else -> "モデルの取得に失敗しました。"
                    },
                    failed = true,
                )
            }
        }
    }

    fun availableBytes(): Long = app.filesDir.usableSpace

    fun pause() { job?.cancel() }

    fun discard(model: ModelPackage) {
        if (job?.isCompleted == false || model !in ModelCenterCatalog.packages) return
        mutableState.value = ModelCenterState(running = true)
        job = scope.launch {
            try {
                transferLock.withLock {
                    withContext(Dispatchers.IO) {
                        // Only catalogued partial files; never touch installed models.
                        val directory = directory(model)
                        for (pin in model.files(model.projector != null)) {
                            val part = directory.resolve(pin.name + ".part")
                            if (part.exists()) check(part.delete()) { "途中ファイルを削除できません" }
                        }
                    }
                }
                mutableState.value = ModelCenterState(message = "途中ファイルを削除しました。")
            } catch (cancelled: CancellationException) {
                mutableState.value = ModelCenterState()
                throw cancelled
            } catch (_: Exception) {
                mutableState.value = ModelCenterState(message = "途中ファイルを削除できませんでした。", failed = true)
            }
        }
    }

    private fun checkNetwork(unmeteredOnly: Boolean) {
        val network = app.getSystemService(ConnectivityManager::class.java)
        val capabilities = network?.let { manager -> manager.activeNetwork?.let(manager::getNetworkCapabilities) }
        check(capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true) {
            "通信に接続してください"
        }
        check(!unmeteredOnly || capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) {
            "従量制ではない通信に接続してください。途中ファイルから再開できます"
        }
    }

    private companion object { val transferLock = Mutex() }
}
