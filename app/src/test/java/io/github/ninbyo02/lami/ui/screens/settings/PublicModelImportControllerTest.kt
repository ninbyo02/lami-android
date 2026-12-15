package io.github.ninbyo02.lami.ui.screens.settings

import android.net.Uri
import io.github.ninbyo02.lami.models.PublicModelBundle
import io.github.ninbyo02.lami.models.PublicModelImportStatus
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class PublicModelImportControllerTest {
    @Test
    fun cancellationAfterCommitResynchronizesInstalledState() = runTest {
        var committed = false
        val controller = controller(
            readInstalled = { committed },
            performImport = { committed = true; awaitCancellation() },
        )
        controller.refresh()
        runCurrent()
        assertFalse(controller.installed())

        controller.importZip(PublicModelBundle.LIGHT5, Uri.EMPTY)
        runCurrent()
        controller.cancel()
        runCurrent()

        assertTrue(controller.installed())
        assertFalse(controller.state.value.importing)
        assertFalse(controller.state.value.cancelling)
        assertEquals("取り込み処理を終了しました。保存状態をご確認ください。", controller.state.value.message)
        controller.close()
    }

    @Test
    fun errorAfterCommitKeepsTheErrorAndShowsSavedData() = runTest {
        var committed = false
        val controller = controller(
            readInstalled = { committed },
            performImport = { committed = true; throw IOException("保存先の同期に失敗しました。") },
        )
        controller.refresh()
        runCurrent()

        controller.importFolder(PublicModelBundle.LIGHT5, Uri.EMPTY)
        runCurrent()

        assertTrue(controller.installed())
        assertFalse(controller.state.value.busy)
        assertEquals("保存先の同期に失敗しました。", controller.state.value.error)
        controller.close()
    }

    @Test
    fun anotherImportCannotStartWhileCancellationIsResynchronizingStorage() = runTest {
        var waitForStatus = false
        var imports = 0
        val statusReady = CompletableDeferred<Unit>()
        val controller = controller(
            readInstalled = { if (waitForStatus) statusReady.await(); false },
            performImport = { imports++; awaitCancellation() },
        )
        controller.refresh()
        runCurrent()
        controller.importZip(PublicModelBundle.LIGHT5, Uri.EMPTY)
        runCurrent()

        waitForStatus = true
        controller.cancel()
        runCurrent()
        assertTrue(controller.state.value.importing)
        assertTrue(controller.state.value.cancelling)
        controller.importFolder(PublicModelBundle.LIGHT5, Uri.EMPTY)
        runCurrent()
        assertEquals(1, imports)

        statusReady.complete(Unit)
        runCurrent()
        assertFalse(controller.state.value.busy)
        assertFalse(controller.installed())
        controller.importFolder(PublicModelBundle.LIGHT5, Uri.EMPTY)
        runCurrent()
        assertEquals(2, imports)
        controller.close()
        runCurrent()
    }

    private fun TestScope.controller(
        readInstalled: suspend () -> Boolean,
        performImport: suspend () -> Unit,
    ) = PublicModelImportController(
        scope = this,
        readStatus = { PublicModelImportStatus(installed = readInstalled(), blockedReason = null) },
        importModel = { _, _, _, _ -> performImport() },
        withModelImport = { operation -> operation() },
        ioDispatcher = StandardTestDispatcher(testScheduler),
    )

    private fun PublicModelImportController.installed(): Boolean =
        state.value.options.single { it.bundle == PublicModelBundle.LIGHT5 }.installed == true
}
