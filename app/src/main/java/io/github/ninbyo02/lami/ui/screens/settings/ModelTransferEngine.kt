package io.github.ninbyo02.lami.ui.screens.settings

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import io.github.ninbyo02.lami.models.DownloadedModelFile
import io.github.ninbyo02.lami.models.ModelDownloadProgress
import io.github.ninbyo02.lami.models.ModelPackage
import io.github.ninbyo02.lami.models.PinnedModelDownloader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Dns
import java.net.InetAddress

internal fun modelDownloadDirectory(app: Context, model: ModelPackage): java.io.File {
    val root = app.noBackupFilesDir.canonicalFile
    val expected = root.resolve("model-downloads/${model.id}/${model.revision}")
    check(expected.canonicalFile == expected) { "無効なダウンロード保存先です" }
    return expected
}

/** No network I/O is started until the scheduler assigns a network to the confirmed request. */
internal object ModelTransferEngine {
    private val transferLock = Mutex()

    suspend fun run(
        app: Context, request: ModelDownloadRequest, network: Network,
        onProgress: (ModelDownloadProgress) -> Unit,
    ) = transferLock.withLock {
        withContext(Dispatchers.IO) {
            val model = request.model
            val prefs = SettingsPreferences(app)
            val downloader = PinnedModelDownloader(PinnedModelDownloader.clientBuilder()
                .socketFactory(network.socketFactory)
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> = network.getAllByName(hostname).toList()
                }).build())
            val files = model.files(request.withProjector)
            val total = files.sumOf { it.bytes }
            val staging = modelDownloadDirectory(app, model)
            check(staging.isDirectory || staging.mkdirs()) { "ダウンロード保存先を作成できません" }
            val body = app.filesDir.resolve("local_models/geniex/${model.body.sha256}.gguf")
            val reused = if (body.isFile && body.length() == model.body.bytes) {
                onProgress(ModelDownloadProgress(0, total, "既存モデルを検証中"))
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
                else downloader.fetch(model, pin, staging, { checkNetwork(app, network, request.unmeteredOnly) }) { bytes, phase ->
                    onProgress(ModelDownloadProgress(completed + bytes, total, phase))
                }
                completed += pin.bytes
                result
            }
            onProgress(ModelDownloadProgress(total, total, "互換性を検証して登録中"))
            LocalModelImport.registerDownload(app, prefs, model, downloads)

        }
    }

    suspend fun discard(app: Context, model: ModelPackage) = transferLock.withLock {
        val directory = modelDownloadDirectory(app, model)
        for (pin in model.artifacts) {
            val part = directory.resolve(pin.name + ".part")
            check(part.canonicalFile == part.absoluteFile) { "無効な途中ファイルです" }
            if (part.exists()) check(part.delete()) { "途中ファイルを削除できません" }
        }
    }

    private fun checkNetwork(app: Context, network: Network, unmeteredOnly: Boolean) {
        val manager = app.getSystemService(ConnectivityManager::class.java)
        val capabilities = manager?.getNetworkCapabilities(network)
        check(capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true) { "通信に接続してください" }
        check(!unmeteredOnly || capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) {
            "従量制ではない通信に接続してください。途中ファイルから再開できます"
        }
    }
}
