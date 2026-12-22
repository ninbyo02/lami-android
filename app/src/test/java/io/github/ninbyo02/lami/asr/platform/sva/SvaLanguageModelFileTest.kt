package io.github.ninbyo02.lami.asr.platform.sva

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class SvaLanguageModelFileTest {
    private val model = "LMFORUDK test data".toByteArray()

    private fun archive(includeModel: Boolean): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("classes.dex"))
            zip.write(byteArrayOf(1, 2, 3))
            zip.closeEntry()
            if (includeModel) {
                zip.putNextEntry(ZipEntry(SvaLanguageModelFile.ASSET_PATH))
                zip.write(model)
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    @Test fun `raw language model and apk asset have the same import representation`() {
        assertArrayEquals(model, SvaLanguageModelFile.read(ByteArrayInputStream(model)))
        assertArrayEquals(model, SvaLanguageModelFile.read(ByteArrayInputStream(archive(true))))
        val apk = File.createTempFile("sva-language-", ".apk")
        try {
            apk.writeBytes(archive(true))
            assertArrayEquals(model, SvaLanguageModelFile.read(apk))
            assertArrayEquals(model, SvaLanguageModelFile.readApk(apk))
            apk.writeBytes(archive(false))
            assertNull(SvaLanguageModelFile.readApk(apk))
            assertThrows(IllegalStateException::class.java) { SvaLanguageModelFile.read(apk) }
        } finally { apk.delete() }
    }
}
