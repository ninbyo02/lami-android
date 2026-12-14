package io.github.ninbyo02.lami.models

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import io.github.ninbyo02.lami.BuildConfig
import io.github.ninbyo02.lami.laya.LayaChatTrial
import io.github.ninbyo02.lami.laya.LayaTrialMode
import io.github.ninbyo02.lami.tts.LamiSupertonicNpuBundle
import io.github.ninbyo02.lami.tts.LamiSupertonicStreamingRuntime
import java.io.File
import java.io.IOException
import java.util.zip.ZipException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** User-selected SAF inputs only. This API never downloads a model or changes the selected voice. */
object PublicModelImport {
    private val mutex = Mutex()

    suspend fun status(context: Context, bundle: PublicModelBundle): PublicModelImportStatus = withContext(Dispatchers.IO) {
        mutex.withLock {
            val job = currentCoroutineContext()
            val installer = installer(context)
            val installed = installer.installedDirectory(PublicModelCatalog.recipe(bundle)) { job.ensureActive() } != null
            val blocked = when (bundle) {
                PublicModelBundle.LIGHT5 -> if (!LamiSupertonicStreamingRuntime.loaded) {
                    "このアプリには Light5 の音声合成ランタイムがありません。"
                } else null
                PublicModelBundle.LIGHT5_GPU -> when {
                    !Build.MODEL.equals("NX733J", true) || !Build.SOC_MODEL.equals("SM8750", true) ->
                        "現在の GPU 追加データは NX733J / SM8750 専用です。"
                    !LamiSupertonicStreamingRuntime.gpuAvailable -> "このアプリには対応する GPU ランタイムがありません。"
                    installer.installedDirectory(PublicModelCatalog.recipe(PublicModelBundle.LIGHT5)) { job.ensureActive() } == null ->
                        "先に Light5（CPU）のモデルと音声が必要です。"
                    else -> null
                }
                PublicModelBundle.LIGHT5_NPU -> when {
                    !Build.SOC_MODEL.equals("SM8750", true) -> "NPU 追加データは SM8750 専用です。"
                    !LamiSupertonicStreamingRuntime.npuAvailable || context.applicationInfo.nativeLibraryDir == null ||
                        !LamiSupertonicNpuBundle.hasRuntimeLibraries(File(context.applicationInfo.nativeLibraryDir)) ->
                        "このアプリには QAIRT 2.44.0 対応の NPU ランタイムがありません。"
                    installer.installedDirectory(PublicModelCatalog.recipe(PublicModelBundle.LIGHT5)) { job.ensureActive() } == null ->
                        "先に Light5（CPU）のモデルと音声が必要です。"
                    else -> null
                }
                PublicModelBundle.LAYA_SM8750 -> when {
                    !BuildConfig.DEBUG -> "Laya は現在、開発版アプリのみ対応しています。"
                    !Build.SOC_MODEL.equals("SM8750", true) -> "この Laya モデルは SM8750 専用です。"
                    !LayaChatTrial.hasPackagedNativeLibraries(context) -> "このアプリには Laya のネイティブランタイムがありません。"
                    !hasLayaRuntime(context) -> "QAIRT 2.50.40 ランタイムが別途必要です。モデルの取り込みには含まれません。"
                    LayaChatTrial.mode(context) == LayaTrialMode.OFF -> "モデルを保存しても Laya は自動で有効になりません。既存の開発用設定が必要です。"
                    else -> null
                }
            }
            PublicModelImportStatus(installed, blocked)
        }
    }

    suspend fun importFolder(
        context: Context,
        bundle: PublicModelBundle,
        treeUri: Uri,
        onProgress: (PublicModelImportProgress) -> Unit = {},
    ): PublicModelImportResult = performImport(context, bundle, onProgress) { checkCancellation ->
        SafModelFolder(context.contentResolver, treeUri, checkCancellation)
    }

    suspend fun importZip(
        context: Context,
        bundle: PublicModelBundle,
        uri: Uri,
        onProgress: (PublicModelImportProgress) -> Unit = {},
    ): PublicModelImportResult = performImport(context, bundle, onProgress) {
        PublicModelZipSource { context.contentResolver.openInputStream(uri) ?: throw IOException("missing_stream") }
    }

    private suspend fun performImport(
        context: Context,
        bundle: PublicModelBundle,
        onProgress: (PublicModelImportProgress) -> Unit,
        source: (() -> Unit) -> PublicModelSource,
    ): PublicModelImportResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                if (bundle == PublicModelBundle.LAYA_SM8750 && !BuildConfig.DEBUG) {
                    throw PublicModelImportException("Laya の取り込みは現在、開発版アプリのみ対応しています。")
                }
                val job = currentCoroutineContext()
                val checkCancellation = { job.ensureActive() }
                val directory = installer(context).install(PublicModelCatalog.recipe(bundle), source(checkCancellation), checkCancellation, onProgress)
                PublicModelImportResult(bundle, directory)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (known: PublicModelImportException) {
                throw known
            } catch (_: ZipException) {
                throw PublicModelImportException("ZIP を読み取れませんでした。破損していない配布バンドルを選んでください。")
            } catch (_: SecurityException) {
                throw PublicModelImportException("選択したファイルを読み取れません。フォルダまたは ZIP を選び直してください。")
            } catch (_: IOException) {
                throw PublicModelImportException("取り込めませんでした。空き容量と、選択したファイルを読み取れるか確認してください。")
            } catch (_: ErrnoException) {
                throw PublicModelImportException("モデルを安全に保存できませんでした。空き容量を確認して再度お試しください。")
            } catch (_: IllegalArgumentException) {
                throw PublicModelImportException("選択したフォルダまたは ZIP を読み取れません。配布バンドルを選び直してください。")
            }
        }
    }

    private fun installer(context: Context) = PublicModelInstaller(
        context.applicationContext.filesDir.toPath(),
        syncDirectory = { directory ->
            val descriptor = Os.open(directory.toString(), OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
            try {
                if (!OsConstants.S_ISDIR(Os.fstat(descriptor).st_mode)) throw PublicModelImportException("保存先のフォルダを確認できません。")
                Os.fsync(descriptor)
            } finally { Os.close(descriptor) }
        },
    )

    private fun hasLayaRuntime(context: Context): Boolean {
        val root = context.filesDir.resolve("laya/qairt-2.50.40.260831/runtime")
        return listOf("libQnnHexagonSkel_dspApp.so", "libQnnHtp.so", "libQnnHtpV79.so", "libQnnHtpV79Skel.so", "libQnnHtpV79Stub.so", "libQnnSystem.so")
            .all { root.resolve(it).let { file -> file.isFile && file.length() > 0 } }
    }
}

private class SafModelFolder(
    private val resolver: ContentResolver,
    private val tree: Uri,
    private val checkCancellation: () -> Unit,
) : PublicModelSource {
    override fun visit(visitor: (PublicModelSourceEntry) -> Unit) {
        if (!DocumentsContract.isTreeUri(tree)) throw PublicModelImportException("モデルのフォルダを選んでください。")
        var count = 0
        val visitedDocuments = mutableSetOf<String>()
        fun visitDirectory(documentId: String, prefix: String, depth: Int) {
            checkCancellation()
            if (depth > MAX_SOURCE_DEPTH || !visitedDocuments.add(documentId)) {
                throw PublicModelImportException("フォルダの階層が深すぎるか、同じフォルダが重複しています。")
            }
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, documentId)
            val projection = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE)
            resolver.query(children, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    checkCancellation()
                    if (++count > MAX_SOURCE_ENTRIES) throw PublicModelImportException("フォルダに含まれるファイルが多すぎます。")
                    val id = cursor.getString(0) ?: throw PublicModelImportException("ファイルの情報を確認できません。")
                    val name = cursor.getString(1) ?: throw PublicModelImportException("ファイル名を確認できません。")
                    if ('/' in name) throw PublicModelImportException("安全でないファイル名が含まれています。")
                    val path = checkedModelPath(prefix + name)
                    if (cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                        visitDirectory(id, "$path/", depth + 1)
                    } else {
                        if (!visitedDocuments.add(id)) throw PublicModelImportException("同じファイルが重複しています。")
                        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                        val size = if (cursor.isNull(3)) null else cursor.getLong(3).takeIf { it >= 0 }
                        visitor(PublicModelSourceEntry(path, size) { resolver.openInputStream(uri) ?: throw IOException("missing_stream") })
                    }
                }
            } ?: throw PublicModelImportException("フォルダを読み取れませんでした。選び直してください。")
        }
        visitDirectory(DocumentsContract.getTreeDocumentId(tree), "", 0)
    }
}
