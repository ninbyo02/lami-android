package io.github.ninbyo02.lami.ui.screens.settings

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.ninbyo02.lami.geniex.GENIEX_NPU_COMPATIBILITY_REVISION
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GenieXNpuCompatibilityMigrationTest {
    @Test
    fun refreshesModelImportedByAnOlderAppEvenAfterAnEarlierMigration() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val root = context.filesDir.resolve("local_models/geniex").apply { mkdirs() }
        val file = root.resolve("gemma3.gguf").apply { writeBytes(gemma3Fixture()) }
        val modelsKey = stringPreferencesKey("geniex_models")
        val selectionKey = stringPreferencesKey("geniex_selected_model_path")
        val entry = JSONObject().put("path", file.path).put("displayName", file.name)
            .put("canRequestNpu", false)
        val previous = preferencesOf(
            modelsKey to JSONObject().put(file.path, entry).toString(),
            selectionKey to file.path,
            booleanPreferencesKey("geniex_npu_gemma3_k_quant_migrated") to true,
        )
        try {
            val migration = GenieXNpuCompatibilityMigration(context)
            assertTrue(migration.shouldMigrate(previous))
            val migrated = migration.migrate(previous)
            val actual = JSONObject(requireNotNull(migrated[modelsKey])).getJSONObject(file.path)
            assertTrue(actual.getBoolean("canRequestNpu"))
            assertEquals(GENIEX_NPU_COMPATIBILITY_REVISION, actual.getInt("npuCompatibilityRevision"))
            assertEquals(file.path, migrated[selectionKey])
            assertFalse(migration.shouldMigrate(migrated))
        } finally {
            file.delete()
        }
    }

    private fun gemma3Fixture(): ByteArray = ByteArrayOutputStream().apply {
        fun int(value: Int) = write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array())
        fun long(value: Long) = write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array())
        fun string(value: String) {
            val bytes = value.toByteArray()
            long(bytes.size.toLong())
            write(bytes)
        }

        write("GGUF".toByteArray())
        int(3)
        long(1)
        long(2)
        string("general.architecture")
        int(8)
        string("gemma3")
        string("general.file_type")
        int(4)
        int(15)
        string("weight")
        int(1)
        long(256)
        int(12)
        long(0)
        write(ByteArray((32 - size() % 32) % 32))
        write(ByteArray(144))
    }.toByteArray()
}
