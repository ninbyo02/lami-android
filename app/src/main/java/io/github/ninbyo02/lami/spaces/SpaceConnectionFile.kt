package io.github.ninbyo02.lami.spaces

import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import org.json.JSONObject

internal class SpaceConnectionFile(path: File) {
    private val file = AtomicFile(path)

    fun read(): JSONObject? = try {
        JSONObject(file.readFully().toString(Charsets.UTF_8))
    } catch (_: FileNotFoundException) {
        if (file.baseFile.exists()) throw SpaceConnectionFailure(SpaceConnectionIssue.STORAGE)
        null
    } catch (_: Exception) {
        throw SpaceConnectionFailure(SpaceConnectionIssue.STORAGE)
    }

    fun write(json: JSONObject) {
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        try {
            val output = file.startWrite()
            try {
                output.write(bytes)
                file.finishWrite(output)
            } catch (failure: IOException) {
                file.failWrite(output)
                throw failure
            }
            if (!file.readFully().contentEquals(bytes)) throw SpaceConnectionFailure(SpaceConnectionIssue.STORAGE)
        } catch (_: IOException) {
            throw SpaceConnectionFailure(SpaceConnectionIssue.STORAGE)
        }
    }
}
