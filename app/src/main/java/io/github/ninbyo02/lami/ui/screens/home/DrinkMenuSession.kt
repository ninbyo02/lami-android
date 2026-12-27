package io.github.ninbyo02.lami.ui.screens.home

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import androidx.camera.core.ImageProxy
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.ninbyo02.lami.skills.menu.DrinkBrandAdvice
import io.github.ninbyo02.lami.skills.menu.DrinkMenuItem
import io.github.ninbyo02.lami.skills.menu.DrinkMenuLine
import io.github.ninbyo02.lami.skills.menu.MenuDish
import io.github.ninbyo02.lami.skills.menu.brandServingAdvice
import io.github.ninbyo02.lami.skills.menu.readDrinkMenu
import io.github.ninbyo02.lami.skills.web.WebSearchHit
import io.github.ninbyo02.lami.skills.web.WebSearchPageClient
import io.github.ninbyo02.lami.skills.web.WebSearchSnapshot
import io.github.ninbyo02.lami.skills.web.WebSearchSource
import io.github.ninbyo02.lami.skills.web.webSearchLooksSensitive
import io.github.ninbyo02.lami.util.recognizeJapaneseTextOwned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class DrinkMenuReview(val photo: Bitmap, val items: List<DrinkMenuItem>)

internal sealed interface DrinkMenuLookup {
    data class Searching(val item: DrinkMenuItem, val brand: String) : DrinkMenuLookup
    data class Reading(val search: Searching, val hits: List<WebSearchHit>) : DrinkMenuLookup
    data class Ready(val item: DrinkMenuItem, val result: DrinkBrandAdvice) : DrinkMenuLookup
    data class Failed(val message: String) : DrinkMenuLookup
}

/** A meeting lives in the Home view model store, without saved state, files, or chat history. */
internal class DrinkMenuSession : ViewModel() {
    var active by mutableStateOf(false)
        private set
    var readingPhoto by mutableStateOf(false)
        private set
    var photoError by mutableStateOf<String?>(null)
        private set
    var review by mutableStateOf<DrinkMenuReview?>(null)
        private set
    var items by mutableStateOf<List<DrinkMenuItem>>(emptyList())
        private set
    var dish by mutableStateOf<MenuDish?>(null)
    var nonAlcoholicOnly by mutableStateOf(false)
    var lookup by mutableStateOf<DrinkMenuLookup?>(null)
        private set
    private var photoJob: Job? = null
    private var sourceJob: Job? = null

    fun open() {
        active = true
    }

    fun readCapture(image: ImageProxy) {
        if (!active || readingPhoto || review != null) {
            image.close()
            return
        }
        readingPhoto = true
        photoError = null
        // Enter image.use before dispatching so cancellation still closes the camera image.
        photoJob = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val bitmap = image.use { withContext(Dispatchers.Default) { image.toMenuBitmap() } }
                review = readDrinkMenuPhoto(bitmap)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                photoError = "写真を読み取れませんでした。文字が大きく写るように撮り直してください。"
            } finally {
                if (isActive) readingPhoto = false
            }
        }
    }

    fun keepReview(reviewed: DrinkMenuReview, selected: Set<DrinkMenuItem>) {
        if (review !== reviewed || selected.isEmpty()) return
        items = (items + reviewed.items.filter { it in selected }).distinct()
        review = null
    }

    fun discardReview() {
        review = null
    }

    fun startLookup(item: DrinkMenuItem) {
        if (!active || item !in items) return
        val brand = item.brandName?.takeUnless(::webSearchLooksSensitive) ?: return
        cancelLookup()
        lookup = DrinkMenuLookup.Searching(item, brand)
    }

    fun acceptResults(search: DrinkMenuLookup.Searching, snapshot: WebSearchSnapshot) {
        if (lookup !== search || snapshot.query != search.brand) return
        lookup = DrinkMenuLookup.Reading(search, snapshot.hits)
    }

    fun readSources(search: DrinkMenuLookup.Searching) {
        val request = (lookup as? DrinkMenuLookup.Reading)?.takeIf { it.search === search } ?: return
        sourceJob = viewModelScope.launch {
            val sources = coroutineScope {
                request.hits.mapIndexed { index, hit ->
                    async {
                        if (index >= 2) WebSearchSource(hit) else {
                            try {
                                WebSearchPageClient.shared.read(hit, search.brand)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                WebSearchSource(hit)
                            }
                        }
                    }
                }.awaitAll()
            }
            if (lookup === request) {
                lookup = DrinkMenuLookup.Ready(search.item, brandServingAdvice(search.item, search.brand, sources))
            }
        }
    }

    fun lookupFailed(search: DrinkMenuLookup.Searching) {
        if (lookup === search) {
            lookup = DrinkMenuLookup.Failed("銘柄検索に接続できませんでした。通信状態を確認して再度お試しください。")
        }
    }

    fun cancelLookup() {
        sourceJob?.cancel()
        sourceJob = null
        lookup = null
    }

    fun finish() {
        active = false
        photoJob?.cancel()
        photoJob = null
        cancelLookup()
        readingPhoto = false
        photoError = null
        review = null
        items = emptyList()
        dish = null
        nonAlcoholicOnly = false
    }

    override fun onCleared() {
        finish()
    }
}

internal suspend fun readDrinkMenuPhoto(bitmap: Bitmap): DrinkMenuReview {
    val photo = try {
        withContext(Dispatchers.Default) {
            val scale = minOf(0.75f, 1440f / maxOf(bitmap.width, bitmap.height))
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1),
                true,
            ).let { if (it === bitmap) checkNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, false)) else it }
        }
    } catch (failure: Throwable) {
        bitmap.recycle()
        throw failure
    }
    val text = recognizeJapaneseTextOwned(bitmap)
    val lines = text.textBlocks.flatMap { block ->
        block.lines.map { line ->
            val box = line.boundingBox
            DrinkMenuLine(line.text, box?.left ?: 0, box?.top ?: 0, box?.right ?: 0, box?.bottom ?: 0)
        }
    }
    return DrinkMenuReview(photo, readDrinkMenu(lines))
}

private fun ImageProxy.toMenuBitmap(): Bitmap {
    val original = toBitmap()
    var transformed: Bitmap? = null
    try {
        val crop = Rect(cropRect)
        check(crop.intersect(0, 0, original.width, original.height))
        val scale = minOf(1f, 2400f / maxOf(crop.width(), crop.height()))
        val rotationAndScale = Matrix().apply {
            setRotate(imageInfo.rotationDegrees.toFloat())
            postScale(scale, scale)
        }
        val result = Bitmap.createBitmap(
            original, crop.left, crop.top, crop.width(), crop.height(), rotationAndScale, true,
        )
        transformed = result
        return result
    } finally {
        if (transformed !== original) original.recycle()
    }
}
