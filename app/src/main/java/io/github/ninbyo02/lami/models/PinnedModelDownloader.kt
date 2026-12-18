package io.github.ninbyo02.lami.models

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.Request

internal data class DownloadedModelFile(val pin: PinnedModelFile, val file: File)
internal data class ModelDownloadProgress(val received: Long, val total: Long, val phase: String)

/** Private resumable staging. No downloaded bytes are published before full size + digest verification. */
internal class PinnedModelDownloader(
    private val client: OkHttpClient = clientBuilder().build(),
) {
    suspend fun fetch(
        model: PinnedModelSource,
        pin: PinnedModelFile,
        directory: File,
        allowNetwork: () -> Unit,
        onProgress: (Long, String) -> Unit,
    ): DownloadedModelFile {
        require(pin in model.artifacts)
        check(directory.isDirectory || directory.mkdirs()) { "ダウンロード保存先を作成できません" }
        check(directory.canonicalFile == directory.absoluteFile) { "無効な保存先です" }
        val file = directory.resolve(pin.name + ".part")
        check(file.canonicalFile == file.absoluteFile) { "無効な保存先です" }
        if (file.length() > pin.bytes) check(file.delete()) { "不正な途中ファイルを削除できません" }
        if (file.length() == pin.bytes) {
            onProgress(pin.bytes, "SHA-256を検証中")
            if (sha256(file) == pin.sha256) return DownloadedModelFile(pin, file)
            check(file.delete()) { "不正な途中ファイルを削除できません" }
        }
        val offset = file.length()
        check(pin.bytes - offset <= directory.usableSpace) { "モデルを保存する空き容量がありません" }
        allowNetwork()
        currentCoroutineContext().ensureActive()
        val request = Request.Builder().url(model.url(pin))
            .header("Accept-Encoding", "identity")
            .apply { if (offset > 0) header("Range", "bytes=$offset-") }
            .build()
        check(request.url.isHttps) { "HTTPS以外の取得先は使用できません" }
        coroutineScope {
            val call = client.newCall(request)
            val cancellation = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { call.cancel() }
            }
            try {
                call.execute().use { response ->
                    check(response.request.url.isHttps) { "HTTPS以外の取得先は使用できません" }
                    val start = when {
                        response.code == 200 -> 0L // Server did not honor Range: safely restart.
                        response.code == 206 && offset > 0 -> {
                            check(response.header("Content-Range") == "bytes $offset-${pin.bytes - 1}/${pin.bytes}") {
                                "再開位置が配布ファイルと一致しません"
                            }
                            offset
                        }
                        else -> throw IOException("モデル配布サーバーから取得できません (HTTP ${response.code})")
                    }
                    val body = response.body ?: throw IOException("配布データがありません")
                    val remaining = pin.bytes - start
                    check(body.contentLength() == -1L || body.contentLength() == remaining) { "配布サイズが一致しません" }
                    RandomAccessFile(file, "rw").use { output ->
                        output.setLength(start)
                        output.seek(start)
                        var received = start
                        var reported = start
                        onProgress(received, "ダウンロード中")
                        body.byteStream().use { input ->
                            val buffer = ByteArray(1024 * 1024)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                allowNetwork()
                                val count = input.read(buffer)
                                if (count < 0) break
                                check(count.toLong() <= pin.bytes - received) { "配布サイズを超過しました" }
                                output.write(buffer, 0, count)
                                received += count
                                if (received - reported >= 4L * buffer.size) {
                                    onProgress(received, "ダウンロード中")
                                    reported = received
                                }
                            }
                        }
                        output.fd.sync()
                        check(received == pin.bytes) { "ダウンロードが途中で終了しました。再開できます" }
                    }
                }
            } catch (failure: IOException) {
                // Cancelling an active OkHttp call wakes the blocking read with IOException.
                // Keep coroutine cancellation distinct from a real transport failure.
                currentCoroutineContext().ensureActive()
                throw failure
            } finally { cancellation.cancel() }
        }
        onProgress(pin.bytes, "SHA-256を検証中")
        if (sha256(file) != pin.sha256) {
            check(file.delete()) { "検証失敗ファイルを削除できません" }
            throw IOException("SHA-256が一致しません。配布ファイルを登録しませんでした")
        }
        return DownloadedModelFile(pin, file)
    }

    companion object {
        fun clientBuilder(): OkHttpClient.Builder = OkHttpClient.Builder()
            .followSslRedirects(false)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)

        suspend fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(1024 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
