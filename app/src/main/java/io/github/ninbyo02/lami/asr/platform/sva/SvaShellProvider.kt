package io.github.ninbyo02.lami.asr.platform.sva

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle

/** Receives a single DSP binder from the shell process for a pending LAMI launch. */
class SvaShellProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (Binder.getCallingUid() != 2000) throw SecurityException("SVA requires ADB shell identity")
        if (method != "connect" || arg == null) throw IllegalArgumentException("Invalid SVA handshake")
        val service = extras?.getBinder("service") ?: throw IllegalArgumentException("Missing SVA binder")
        val lifetime = SvaLocalShell.accept(arg, service) ?: throw SecurityException("No pending SVA launch")
        return Bundle().apply { putBinder("lifetime", lifetime) }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
}
