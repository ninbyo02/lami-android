package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.content.pm.PackageManager
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeContentPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.ContextCompat
import io.github.ninbyo02.lami.skills.menu.DrinkMenuItem
import io.github.ninbyo02.lami.skills.menu.MenuDish
import io.github.ninbyo02.lami.skills.menu.menuServingAdvice
import io.github.ninbyo02.lami.skills.menu.recommendMenuDrinks
import io.github.ninbyo02.lami.skills.web.publicWebSearchUrl
import io.github.ninbyo02.lami.skills.web.webSearchLooksSensitive

@Composable
internal fun DrinkMenuDialog(session: DrinkMenuSession) {
    val context = LocalContext.current
    var camera by remember { mutableStateOf(false) }
    var permissionError by remember { mutableStateOf<String?>(null) }
    val requestPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (session.active) {
            camera = granted
            permissionError = if (granted) null else "メニューを撮影するにはカメラへのアクセスを許可してください。"
        }
    }

    fun startCamera() {
        permissionError = null
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            camera = true
        } else {
            requestPermission.launch(Manifest.permission.CAMERA)
        }
    }

    Dialog(
        onDismissRequest = {
            when {
                camera -> camera = false
                session.lookup != null -> session.cancelLookup()
                session.review != null -> session.discardReview()
                else -> session.finish()
            }
        },
        properties = DialogProperties(
            dismissOnClickOutside = false,
            securePolicy = SecureFlagPolicy.SecureOn,
        ),
    ) {
        // Use the platform window bounds so full-screen controls stay above the navigation bar.
        val window = (LocalView.current.parent as DialogWindowProvider).window
        SideEffect {
            if (window.attributes.width != MATCH_PARENT || window.attributes.height != MATCH_PARENT) {
                window.setLayout(MATCH_PARENT, MATCH_PARENT)
            }
        }
        Surface(Modifier.fillMaxSize().testTag("drink-menu-session")) {
            Column(Modifier.fillMaxSize().safeContentPadding()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(
                        start = if (camera) 4.dp else 16.dp,
                        end = 16.dp,
                        top = 4.dp,
                        bottom = 4.dp,
                    ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (camera) {
                        IconButton(onClick = { camera = false }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "メニューに戻る")
                        }
                    }
                    Text(
                        text = if (camera) "メニュー撮影" else "飲み物メニュー",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextButton(onClick = session::finish, modifier = Modifier.testTag("drink-menu-finish")) { Text("会を終了") }
                }
                HorizontalDivider()
                val review = session.review
                val lookup = session.lookup
                val body = Modifier.weight(1f).padding(horizontal = 16.dp, vertical = 12.dp)
                when {
                    camera -> DrinkMenuCamera(
                        onPhoto = { image ->
                            session.readCapture(image)
                            camera = false
                        },
                        modifier = Modifier.weight(1f),
                    )
                    review != null -> DrinkMenuReviewContent(
                        review = review,
                        onUse = { selected -> session.keepReview(review, selected) },
                        onRetake = {
                            session.discardReview()
                            startCamera()
                        },
                        onBack = session::discardReview,
                        modifier = body,
                    )
                    lookup != null -> DrinkMenuLookupContent(session, lookup, body)
                    else -> DrinkMenuContent(session, permissionError, ::startCamera, body)
                }
            }
        }
    }
}

@Composable
private fun DrinkMenuReviewContent(
    review: DrinkMenuReview,
    onUse: (Set<DrinkMenuItem>) -> Unit,
    onRetake: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier,
) {
    var selected by remember(review) { mutableStateOf(review.items.toSet()) }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("読み取った候補を確認", style = MaterialTheme.typography.titleMedium)
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Image(
                    bitmap = review.photo.asImageBitmap(),
                    contentDescription = "撮影したメニュー",
                    modifier = Modifier.fillMaxWidth().heightIn(max = 264.dp),
                )
            }
            if (review.items.isEmpty()) {
                item { Text("候補を読み取れませんでした。品名と値段が大きく写るように撮り直してください。") }
            } else {
                item { Text("店のメニューと照らし合わせ、誤っている候補のチェックを外してください。") }
            }
            items(review.items) { item ->
                val checked = item in selected
                Row(
                    Modifier.fillMaxWidth().toggleable(
                        value = checked,
                        role = Role.Checkbox,
                        onValueChange = { selected = if (it) selected + item else selected - item },
                    ).padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Checkbox(checked = checked, onCheckedChange = null)
                    DrinkMenuItemLabel(item)
                }
            }
        }
        Button(
            onClick = { onUse(selected) },
            enabled = selected.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().testTag("drink-menu-use"),
        ) { Text("選んだ候補を使う") }
        Row {
            TextButton(onClick = onRetake) { Text("撮り直す") }
            TextButton(onClick = onBack) { Text("戻る") }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DrinkMenuContent(
    session: DrinkMenuSession,
    permissionError: String?,
    onCamera: () -> Unit,
    modifier: Modifier,
) {
    val recommendations = recommendMenuDrinks(session.items, session.dish, session.nonAlcoholicOnly)

    LazyColumn(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (session.items.isEmpty()) {
            item {
                Text("メニューを撮ると、ラミィがその店の飲み物を提案します。写真と候補はこの会の間だけ使います。")
            }
        }
        item {
            Button(
                onClick = onCamera,
                enabled = !session.readingPhoto,
                modifier = Modifier.testTag("drink-menu-start-camera"),
            ) { Text(if (session.items.isEmpty()) "メニューを撮る" else "メニューを追加撮影") }
            if (session.readingPhoto) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("メニューを読み取り中…")
            }
            (permissionError ?: session.photoError)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
        if (session.items.isNotEmpty()) {
            item {
                Text("合わせる料理", style = MaterialTheme.typography.titleMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = session.dish == null, onClick = { session.dish = null }, label = { Text("指定なし") })
                    for (dish in MenuDish.entries) {
                        FilterChip(selected = session.dish == dish, onClick = { session.dish = dish }, label = { Text(dish.label) })
                    }
                }
                FilterChip(
                    selected = session.nonAlcoholicOnly,
                    onClick = { session.nonAlcoholicOnly = !session.nonAlcoholicOnly },
                    label = { Text("ノンアルのみ") },
                )
            }
            item { Text("ラミィのおすすめ", style = MaterialTheme.typography.titleLarge) }
            if (recommendations.isEmpty()) {
                item { Text("確認した候補にノンアルコールの飲み物はありません。") }
            }
            items(recommendations) { item ->
                Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceVariant) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        DrinkMenuItemLabel(item)
                        val advice = menuServingAdvice(item)
                        if (advice != null) {
                            Text("合う料理　${advice.food}")
                            Text("おすすめの飲み方　${advice.serving}")
                        } else {
                            Text("種類や飲み方は店員さんに確認してください。")
                        }
                    }
                }
            }
            item {
                HorizontalDivider()
                Text("確認したメニュー", style = MaterialTheme.typography.titleMedium)
                if (session.items.any { it.brandName != null }) {
                    Text("銘柄を調べると、ボタンに表示した銘柄名をDuckDuckGoに送信します。")
                }
            }
            items(session.items) { item ->
                Column(Modifier.fillMaxWidth()) {
                    DrinkMenuItemLabel(item)
                    item.brandName?.takeUnless(::webSearchLooksSensitive)?.let { brand ->
                        TextButton(onClick = { session.startLookup(item) }) { Text("「$brand」を検索") }
                    }
                }
            }
        }
    }
}

@Composable
private fun DrinkMenuItemLabel(item: DrinkMenuItem) {
    Column {
        Text(item.name, style = MaterialTheme.typography.titleSmall)
        val price = item.priceYen?.let { "${it}円" } ?: "価格未確認"
        Text("${item.kind.label} · $price", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun DrinkMenuLookupContent(session: DrinkMenuSession, lookup: DrinkMenuLookup, modifier: Modifier) {
    val uriHandler = LocalUriHandler.current
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (lookup) {
            is DrinkMenuLookup.Searching -> key(lookup) {
                var needsConfirmation by remember { mutableStateOf(false) }
                Text("「${lookup.brand}」を検索中", style = MaterialTheme.typography.titleMedium)
                if (needsConfirmation) Text("検索を続けるには、DuckDuckGoの画面で確認してください。")
                DuckDuckGoSearchView(
                    query = lookup.brand,
                    onResults = { session.acceptResults(lookup, it) },
                    onConfirmation = { needsConfirmation = true },
                    onFailure = { session.lookupFailed(lookup) },
                    onReleased = { session.readSources(lookup) },
                    modifier = Modifier.fillMaxWidth().height(if (needsConfirmation) 280.dp else 124.dp),
                    acceptEmpty = true,
                    privateQuery = true,
                )
            }
            is DrinkMenuLookup.Reading -> {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("銘柄の資料を確認中…")
            }
            is DrinkMenuLookup.Ready -> {
                DrinkMenuItemLabel(lookup.item)
                val result = lookup.result
                result.advice?.let { advice ->
                    Text("合う料理　${advice.food}")
                    Text("おすすめの飲み方　${advice.serving}")
                }
                val source = result.source
                if (source == null || result.excerpt == null) {
                    Text("料理と飲み方は、メニューにあるお酒の種類から提案しています。")
                }
                result.excerpt?.let { excerpt ->
                    Text("資料の記述", style = MaterialTheme.typography.titleSmall)
                    Text(excerpt)
                }
                source?.let { hit ->
                    publicWebSearchUrl(hit.url)?.let { url ->
                        TextButton(onClick = { runCatching { uriHandler.openUri(url.toString()) } }) {
                            if (result.bodyRead) Text(hit.title) else Text("${hit.title}（検索結果）")
                        }
                    }
                }
            }
            is DrinkMenuLookup.Failed -> Text(lookup.message, color = MaterialTheme.colorScheme.error)
        }
        TextButton(onClick = session::cancelLookup) { Text("メニューに戻る") }
    }
}
