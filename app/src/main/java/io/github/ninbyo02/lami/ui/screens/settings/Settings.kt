package io.github.ninbyo02.lami.ui.screens.settings
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.SettingsRemote
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.annotation.VisibleForTesting
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.compose.rememberNavController
import io.github.ninbyo02.lami.BuildConfig
import io.github.ninbyo02.lami.infrared.InfraredRemotesActivity
import io.github.ninbyo02.lami.ui.screens.home.LamiInfraredRemotesActivity
import io.github.ninbyo02.lami.infrared.RemoteUiPalette
import io.github.ninbyo02.lami.infrared.RemoteUiStyle
import io.github.ninbyo02.lami.navigation.Routes
import io.github.ninbyo02.lami.navigation.SettingsRoute
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.api.BaseUrlInitializationState
import io.github.ninbyo02.lami.api.bearerToken
import io.github.ninbyo02.lami.api.serverHttpClient
import io.github.ninbyo02.lami.db.entity.BaseUrl
import io.github.ninbyo02.lami.db.repository.BaseUrlRepository
import io.github.ninbyo02.lami.db.repository.ModelPreferenceRepository
import io.github.ninbyo02.lami.ui.common.LocalAppSnackbarHostState
import io.github.ninbyo02.lami.ui.theme.LamiTypographyTokens
import io.github.ninbyo02.lami.ui.common.BottomFadeOverlay
import io.github.ninbyo02.lami.ui.common.TopFadeOverlay
import io.github.ninbyo02.lami.ui.screens.home.NpuStandardRouteMode
import io.github.ninbyo02.lami.ui.screens.home.NpuStandardRoutePreferences
import io.github.ninbyo02.lami.ui.text.MarkdownStreamingMode
import io.github.ninbyo02.lami.util.DebugTraceFile
import io.github.ninbyo02.lami.util.PORT_ERROR_MESSAGE
import io.github.ninbyo02.lami.util.validateUrlFormat
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import io.github.ninbyo02.lami.viewmodels.StrataConnectionSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.IOException
import java.util.UUID

internal data class ConnectionValidationResult(
    val normalizedUrl: String,
    val isSuccess: Boolean,
    val isReachable: Boolean,
    val warningMessage: String? = null,
    val errorMessage: String? = null,
    val detectedProvider: RemoteProvider? = null,
    val attemptedProviders: List<RemoteProvider> = emptyList(),
)

internal data class ServerInput(
    val localId: String = UUID.randomUUID().toString(),
    val id: Int? = null,
    val url: String,
    val isActive: Boolean = false
)

private const val ResetSettingsScrollOnReturnFromAboutKey = "reset_settings_scroll_on_return_from_about"
private const val LocalModelFocusConsumedKey = "local_model_focus_consumed"

internal const val LEGACY_QAIRT244_DIAGNOSTIC_TITLE = "Legacy QAIRT244診断"
internal const val LEGACY_QAIRT244_DIAGNOSTIC_DESCRIPTION =
    "旧QAIRT診断経路です。S1〜S5 NPU標準ルートとは別で、通常利用は非推奨です。"

internal const val NPU_EXPERIMENTAL_BACKEND_DESCRIPTION =
    "NPU ローカル: 端末内のSM8750向けNPUモデルを使い、UI・TTS・DB保存・Markdown・擬似Streamingまで有効にします。モデル未読込時は動作しません。"

internal fun npuStandardRouteModeDisplayLabel(mode: NpuStandardRouteMode): String =
    when (mode) {
        NpuStandardRouteMode.OFF -> "OFF"
        NpuStandardRouteMode.S1_ONLY -> "S1 応答表示"
        NpuStandardRouteMode.S2_DB -> "S2 DB保存"
        NpuStandardRouteMode.S3_MARKDOWN -> "S3 Markdown"
        NpuStandardRouteMode.S4A_PSEUDO_STREAMING -> "S4 Streaming"
        NpuStandardRouteMode.FULL -> "S5 TTS"
    }

internal fun npuStandardRouteModeDescription(mode: NpuStandardRouteMode): String =
    when (mode) {
        NpuStandardRouteMode.OFF -> "無効"
        NpuStandardRouteMode.S1_ONLY -> "NPU応答を画面に表示します"
        NpuStandardRouteMode.S2_DB -> "応答をDBに保存します"
        NpuStandardRouteMode.S3_MARKDOWN -> "Markdown表示まで有効にします"
        NpuStandardRouteMode.S4A_PSEUDO_STREAMING -> "擬似Streaming表示まで有効にします"
        NpuStandardRouteMode.FULL -> "TTS読み上げまで有効にします"
    }

internal fun npuStandardRouteMaxOutputTokensDisplayLabel(maxOutputTokens: Int): String =
    maxOutputTokens.toString()

internal fun npuStandardRouteMaxOutputTokensDescription(maxOutputTokens: Int): String =
    "NPU標準ルートのmax_output_tokens=$maxOutputTokens"

fun openUrl(context: Context, url: String) {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
    context.startActivity(intent)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Settings(
    navgationController: NavController,
    onSaved: () -> Unit = {},
    settingsBackStackEntry: NavBackStackEntry? = null,
    initialChatLamiAvatarSizeDp: Int = DEFAULT_CHAT_LAMI_AVATAR_SIZE_DP,
) {
    val context = LocalContext.current
    var showSesame by remember { mutableStateOf(false) }
    if (showSesame) {
        io.github.ninbyo02.lami.sesame.SesameFeatureDialog(onClose = { showSesame = false })
    }
    val remoteColors = MaterialTheme.colorScheme
    val remotePalette = RemoteUiPalette(
        background = remoteColors.background.toArgb(), surface = remoteColors.surface.toArgb(),
        surfaceContainer = remoteColors.surfaceContainerHighest.toArgb(), onSurface = remoteColors.onSurface.toArgb(),
        onSurfaceVariant = remoteColors.onSurfaceVariant.toArgb(), primary = remoteColors.primary.toArgb(),
        onPrimary = remoteColors.onPrimary.toArgb(), primaryContainer = remoteColors.primaryContainer.toArgb(),
        onPrimaryContainer = remoteColors.onPrimaryContainer.toArgb(), outline = remoteColors.outline.toArgb(),
        outlineVariant = remoteColors.outlineVariant.toArgb(), error = remoteColors.error.toArgb(),
        onError = remoteColors.onError.toArgb(), errorContainer = remoteColors.errorContainer.toArgb(),
        onErrorContainer = remoteColors.onErrorContainer.toArgb(), isDark = remoteColors.background.luminance() < 0.5f,
    )
    val scope = rememberCoroutineScope()
    val voiceAuditionController = rememberVoiceAuditionController()
    val publicModelImportController = rememberPublicModelImportController { operation ->
        voiceAuditionController.withModelImport(operation)
    }
    val publicModelImportState by publicModelImportController.state.collectAsState()
    val snackbarHostState = LocalAppSnackbarHostState.current
    val settingsPreferences = remember { SettingsPreferences(context) }
    val settingsData by settingsPreferences.settingsData.collectAsState(initial = SettingsData())
    val diagnosticSession by DebugTraceFile.session.collectAsState()
    val savedLamiAvatarSizeDp by settingsPreferences.chatLamiAvatarSizeDpFlow
        .collectAsState(initial = initialChatLamiAvatarSizeDp)
    val localRouting by settingsPreferences.localModelRoutingSettingsFlow.collectAsState(initial = LocalModelRoutingSettings())
    val ggufConfigured = localRouting.genieX.hasSelection
    val isNpuLiteRtConfigured = isValidSavedLocalModelInfo(localRouting.npuModelDisplayName, localRouting.npuModelPath)
    val isGenericLiteRtConfigured =
        isValidSavedLocalModelInfo(localRouting.genericModelDisplayName, localRouting.genericModelPath)
    val liteRtConfigured = localRouting.npuModelPath != null || localRouting.genericModelPath != null
    val showGenieXBackendHelp = ggufConfigured &&
        (!liteRtConfigured || localRouting.selectedEngine == LocalModelEngine.GENIEX)
    val ttsEnabled by settingsPreferences.ttsEnabledFlow.collectAsState(initial = true)
    val showMuteMask by settingsPreferences.showMuteMaskFlow.collectAsState(initial = false)
    val ttsVoiceModelId by settingsPreferences.ttsVoiceModelIdFlow.collectAsState(initial = null)
    val devEnableStreamingSentenceTts by settingsPreferences.devEnableStreamingSentenceTtsFlow
        .collectAsState(initial = false)
    val effectiveSentenceStreamingTtsChecked = ttsEnabled && devEnableStreamingSentenceTts
    LaunchedEffect(Unit) {
        // 戻る履歴/再起動時の復元のため、表示開始時に最後の画面を保存する
        settingsPreferences.saveLastRoute(Routes.SETTINGS)
    }

    fun onBackRequested() {
        val popped = navgationController.popBackStack()
        if (!popped) {
            navgationController.navigate(Routes.CHAT_ROOT) {
                launchSingleTop = true
                popUpTo(Routes.CHAT_ROOT) { inclusive = true }
            }
        }
    }

    val horizontalPadding = 16.dp
    val verticalPadding = 12.dp
    val density = LocalDensity.current
    val imeBottomDp = WindowInsets.ime.asPaddingValues(density).calculateBottomPadding()
    val navBottomDp = WindowInsets.navigationBars.asPaddingValues(density).calculateBottomPadding()
    val bottomDp = (imeBottomDp - navBottomDp).coerceAtLeast(0.dp)
    val listState = rememberLazyListState()
    val voiceAuditionVisible by remember {
        derivedStateOf { listState.layoutInfo.visibleItemsInfo.any { it.key == "voice-model-status" } }
    }
    val requestedLocalModelFocus = remember(settingsBackStackEntry) {
        decodeSettingsLocalModelFocus(
            settingsBackStackEntry?.arguments?.getString("localModelFocus")
                ?.let { "localModelFocus=$it" },
        )
    }
    var highlightedLocalModelFocus by remember { mutableStateOf<SettingsLocalModelFocus?>(null) }
    val resetScrollOnReturnFromAbout by
        remember(settingsBackStackEntry) {
            settingsBackStackEntry
                ?.savedStateHandle
                ?.getStateFlow(ResetSettingsScrollOnReturnFromAboutKey, false)
                ?: flowOf(false)
        }
            .collectAsState(initial = false)
    val fadeHeight = 32.dp
    val showTopFade by remember { derivedStateOf { listState.canScrollBackward } }
    val showBottomFade by remember { derivedStateOf { listState.canScrollForward } }
    val scaffoldBg = MaterialTheme.colorScheme.background
    var previewLamiAvatarSizeDp by remember { mutableStateOf(savedLamiAvatarSizeDp.toFloat()) }

    LaunchedEffect(savedLamiAvatarSizeDp) {
        previewLamiAvatarSizeDp = savedLamiAvatarSizeDp.toFloat()
    }

    LaunchedEffect(resetScrollOnReturnFromAbout) {
        if (resetScrollOnReturnFromAbout) {
            listState.scrollToItem(0)
            settingsBackStackEntry
                ?.savedStateHandle
                ?.set(ResetSettingsScrollOnReturnFromAboutKey, false)
        }
    }

    LaunchedEffect(settingsBackStackEntry, requestedLocalModelFocus) {
        val savedStateHandle = settingsBackStackEntry?.savedStateHandle
        if (requestedLocalModelFocus == null || savedStateHandle?.get<Boolean>(LocalModelFocusConsumedKey) == true) return@LaunchedEffect
        val focus = OneShotSettingsLocalModelFocus(requestedLocalModelFocus).consume() ?: return@LaunchedEffect
        savedStateHandle?.set(LocalModelFocusConsumedKey, true)
        listState.animateScrollToItem(
            SettingsLocalModelScrollTarget.itemIndex + 3,
            with(density) { SettingsLocalModelScrollTarget.scrollOffsetDp.dp.roundToPx() },
        )
        try {
            highlightedLocalModelFocus = null
            repeat(LocalModelHighlightVisualContract.pulseCount) {
                delay(LocalModelHighlightVisualContract.offPhaseMillis.toLong())
                highlightedLocalModelFocus = focus
                delay(LocalModelHighlightVisualContract.onPhaseMillis.toLong())
                highlightedLocalModelFocus = null
            }
        } finally {
            highlightedLocalModelFocus = null
        }
    }

    Scaffold(
        modifier = Modifier.testTag("settingsScreenRoot"),
        containerColor = scaffoldBg,
        // Settings 系では Scaffold 自体は Insets を受けず、topBar/content の座標だけを返す
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                // 上端余白の責務は Scaffold/content に寄せ、TopAppBar 自身は 0 inset に固定する
                windowInsets = WindowInsets(0, 0, 0, 0),
                navigationIcon = {
                    Box(
                        modifier = Modifier
                            .width(56.dp)
                            .fillMaxHeight()
                            .wrapContentHeight(Alignment.CenterVertically),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        IconButton(onClick = { onBackRequested() }) {
                            Icon(
                                painterResource(R.drawable.back),
                                "exit",
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    }
                },
                title = {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .wrapContentHeight(Alignment.CenterVertically)
                    ) {
                        Text("Settings")
                    }
                },
                modifier = Modifier
                    // [dp] 縦: TopAppBar 本体の描画領域は従来どおり 48.dp に保つ
                    .fillMaxWidth()
                    .height(48.dp)
            )
        }
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                // Scaffold の描画領域（TopAppBar 下）に座標系を統一する
                .padding(paddingValues)
                // Scaffold の Insets はこの階層で消費し、子で二重適用しない
                .consumeWindowInsets(paddingValues)
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    // 下: IME とナビゲーションバーの差分だけを適用し、キーボードとの隙間をなくす
                    .padding(bottom = bottomDp),
                // 上: 視認性維持のため最小限の top padding、下: 表示領域最大化のため 0dp
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    start = horizontalPadding,
                    end = horizontalPadding,
                    top = 0.dp,
                    bottom = 0.dp
                ),
                verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            item(key = "assistant-settings") { Card { AssistantSettingsRow() } }
            item(key = "wake-word-settings") { Card { WakeWordSettingsSection() } }
            item(key = "bluetooth-assistant-settings") { Card { BluetoothHeadsetSettingsRow() } }
            item(key = "usb-assistant-settings") { Card { UsbHeadsetSettingsRow() } }
            item {
                CardSectionHeader(
                    title = "家電リモコン",
                    modifier = Modifier.padding(bottom = 8.dp),
                    topPadding = 20.dp
                )
                Card {
                    SettingsNavRowItem(
                        headline = "リモコンを開く",
                        supporting = null,
                        leadingIcon = Icons.Filled.SettingsRemote,
                        modifier = Modifier.heightIn(min = 48.dp),
                        testTag = "settings-open-appliance-remotes",
                        onClick = { context.startActivity(RemoteUiStyle.withPalette(
                            LamiInfraredRemotesActivity.operationIntent(context, offerChatPermission = true), remotePalette,
                        )) }
                    )
                }
            }
            item {
                NatureRemoSettingsSection()
            }
            item(key = "sesame-settings") {
                Card {
                    SettingsNavRowItem(
                        headline = "セサミの鍵",
                        supporting = "WiFiモジュール2・状態確認と施解錠",
                        leadingIcon = Icons.Filled.SettingsRemote,
                        testTag = "settings-open-sesame",
                        onClick = { showSesame = true },
                    )
                }
            }
            item {
                Card {
                    SettingsNavRowItem(
                        headline = "機器の登録・学習",
                        supporting = "リモコンやボタンを追加・編集",
                        leadingIcon = Icons.Filled.Add,
                        onClick = { context.startActivity(RemoteUiStyle.withPalette(InfraredRemotesActivity.learningIntent(context), remotePalette)) }
                    )
                }
            }
            item {
                SparkLightingApprovalSettingsSection()
            }
            item {
                CardSectionHeader(
                    title = "デバッグツール",
                    description = "スプライト関連の挙動を確認・調整するためのツールです",
                    modifier = Modifier.padding(bottom = 2.dp),
                    topPadding = 20.dp
                )
                Card {
                    SettingsNavRowItem(
                        headline = "Sprite Settings",
                        supporting = "スプライト画像を表示します",
                        leadingIcon = Icons.Filled.BugReport,
                        onClick = { navgationController.navigate(SettingsRoute.SpriteSettings.route) }
                    )
                }
                // 同一セクション内の Sprite カード同士だけ 2dp の間隔を確保
                Spacer(modifier = Modifier.height(2.dp))
                Card {
                    SettingsNavRowItem(
                        headline = "Sprite Editor",
                        supporting = "スプライト画像の編集・書き出しを行います",
                        leadingIcon = Icons.Filled.BugReport,
                        onClick = { navgationController.navigate(SettingsRoute.SpriteEditor.route) }
                    )
                }
            }
            item {
                CardSectionHeader(
                    title = "表示設定",
                    description = "テーマカラーなどの外観設定を変更できます",
                    modifier = Modifier.padding(bottom = 2.dp)
                )
                LauncherIconSettingsCard()
                Spacer(modifier = Modifier.height(2.dp))
                Card(
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            // カード高さを最小化しつつ可読性を維持する
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "キャラクター表示サイズ",
                                style = MaterialTheme.typography.titleMedium
                            )
                            Text(
                                text = "${previewLamiAvatarSizeDp.toInt()}dp",
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                        ) {
                            val activeTrackColor = MaterialTheme.colorScheme.primary
                            val inactiveTrackColor =
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.32f)
                            val defaultMarkerColor = inactiveTrackColor

                            Slider(
                                value = previewLamiAvatarSizeDp,
                                onValueChange = { value ->
                                    val snappedValue = value.toInt()
                                        .coerceIn(
                                            MIN_CHAT_LAMI_AVATAR_SIZE_DP,
                                            MAX_CHAT_LAMI_AVATAR_SIZE_DP
                                        )
                                    previewLamiAvatarSizeDp = snappedValue.toFloat()
                                },
                                onValueChangeFinished = {
                                    val sizeDp = previewLamiAvatarSizeDp.toInt()
                                    scope.launch {
                                        settingsPreferences.setChatLamiAvatarSizeDp(sizeDp)
                                    }
                                },
                                valueRange =
                                    MIN_CHAT_LAMI_AVATAR_SIZE_DP.toFloat()..
                                        MAX_CHAT_LAMI_AVATAR_SIZE_DP.toFloat(),
                                colors = SliderDefaults.colors(
                                    thumbColor = activeTrackColor,
                                    activeTrackColor = activeTrackColor,
                                    inactiveTrackColor = inactiveTrackColor,
                                ),
                                track = { sliderState ->
                                    SliderDefaults.Track(
                                        sliderState = sliderState,
                                        modifier = Modifier.scale(1f, 0.5f),
                                        colors = SliderDefaults.colors(
                                            thumbColor = activeTrackColor,
                                            activeTrackColor = activeTrackColor,
                                            inactiveTrackColor = inactiveTrackColor,
                                        )
                                    )
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    // スライダー自体の上下余白も0dpに固定する
                                    .padding(vertical = 0.dp)
                                    .drawBehind {
                                        val min = MIN_CHAT_LAMI_AVATAR_SIZE_DP.toFloat()
                                        val max = MAX_CHAT_LAMI_AVATAR_SIZE_DP.toFloat()
                                        val defaultValue = DEFAULT_CHAT_LAMI_AVATAR_SIZE_DP.toFloat()
                                        val fraction = (defaultValue - min) / (max - min)
                                        val thumbRadius = 10.dp.toPx()
                                        val trackWidth = size.width - thumbRadius * 2
                                        val x = thumbRadius + trackWidth * fraction
                                        val markerShiftPx = 1.dp.toPx()
                                        val centerExtendPx = 2.dp.toPx()
                                        val gapAdjustPx = 1.dp.toPx()
                                        val outerTrimPx = 2.dp.toPx()
                                        val opticalAdjustPx = 1.dp.toPx()
                                        val upperMarkerNudgePx = 0.2.dp.toPx()
                                        val upperStartExtendPx = 1.dp.toPx()
                                        val markerX = x + markerShiftPx

                                        drawLine(
                                            color = defaultMarkerColor,
                                            start = Offset(markerX, size.height * 0.28f + outerTrimPx + opticalAdjustPx + upperMarkerNudgePx - upperStartExtendPx),
                                            end = Offset(markerX, size.height * 0.46f + centerExtendPx - gapAdjustPx + upperMarkerNudgePx),
                                            strokeWidth = 2.dp.toPx()
                                        )
                                        drawLine(
                                            color = defaultMarkerColor,
                                            start = Offset(markerX, size.height * 0.54f - centerExtendPx + gapAdjustPx),
                                            end = Offset(markerX, size.height * 0.72f - outerTrimPx),
                                            strokeWidth = 2.dp.toPx()
                                        )
                                    }
                            )
                        }
                    }
                }
                // 表示設定カード同士の視認性を保つため、最小限の間隔を確保する
                Spacer(modifier = Modifier.height(2.dp))
                Card {
                    SettingsToggleRowItem(
                        headline = "キャラクターアニメーション",
                        supporting = "キャラクターの動きを有効にします",
                        leadingIcon = null,
                        checked = settingsData.characterAnimationEnabled,
                        onCheckedChange = { enabled ->
                            scope.launch { settingsPreferences.setCharacterAnimationEnabled(enabled) }
                        }
                    )
                }
                // 表示設定カード同士の視認性を保つため、最小限の間隔を確保する
                Spacer(modifier = Modifier.height(2.dp))
                Card {
                    SettingsToggleRowItem(
                        headline = "ダイナミックカラー",
                        supporting = "システムカラーに合わせて配色を自動調整します",
                        leadingIcon = null,
                        checked = settingsData.useDynamicColor,
                        enabled = true,
                        onCheckedChange = { enabled ->
                            scope.launch { settingsPreferences.updateDynamicColor(enabled) }
                        }
                    )
                }
                Spacer(modifier = Modifier.height(2.dp))
                Card {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "画面の向き",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = "発話中の画面回転で読み上げが途切れる場合は、縦画面固定がおすすめです。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val currentScreenOrientationMode = settingsData.screenOrientationMode
                        ScreenOrientationMode.entries.forEach { mode ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        scope.launch {
                                            settingsPreferences.saveScreenOrientationMode(mode)
                                        }
                                    }
                                    .padding(vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(
                                    selected = currentScreenOrientationMode == mode,
                                    onClick = {
                                        scope.launch {
                                            settingsPreferences.saveScreenOrientationMode(mode)
                                        }
                                    },
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Column {
                                    Text(
                                        text = mode.displayName,
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    Text(
                                        text = mode.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }

                // 表示設定カード同士の視認性を保つため、最小限の間隔を確保する
                Spacer(modifier = Modifier.height(2.dp))
                Card {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "推論統計表示モード",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = "推論統計に表示する項目を選べます",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val developerDiagnosticsEnabled = settingsData.developerAccessEnabled &&
                            DebugTraceFile.isActive(diagnosticSession)
                        val currentMode = if (!developerDiagnosticsEnabled &&
                            settingsData.inferenceStatsDisplayMode == InferenceStatsDisplayMode.DEVELOPER
                        ) InferenceStatsDisplayMode.DETAILED else settingsData.inferenceStatsDisplayMode
                        InferenceStatsDisplayMode.entries.filter { mode ->
                            mode != InferenceStatsDisplayMode.DEVELOPER || developerDiagnosticsEnabled
                        }.forEach { mode ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        scope.launch {
                                            settingsPreferences.saveInferenceStatsDisplayMode(mode)
                                        }
                                    }
                                    .padding(vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(
                                    selected = currentMode == mode,
                                    onClick = {
                                        scope.launch {
                                            settingsPreferences.saveInferenceStatsDisplayMode(mode)
                                        }
                                    },
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Column {
                                    Text(
                                        text = when (mode) {
                                            InferenceStatsDisplayMode.SIMPLE -> "シンプル"
                                            InferenceStatsDisplayMode.DETAILED -> "詳細"
                                            InferenceStatsDisplayMode.DEVELOPER -> "開発者向け"
                                        },
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    Text(
                                        text = when (mode) {
                                            InferenceStatsDisplayMode.SIMPLE -> "主要な統計のみを表示"
                                            InferenceStatsDisplayMode.DETAILED -> "通常の詳細統計を表示"
                                            InferenceStatsDisplayMode.DEVELOPER -> "回答下の推論統計カードをタップしてDEV診断を表示"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
                if (BuildConfig.DEBUG) {
                    // DEV診断向けの実験設定のため、DEBUGビルドのみ表示する
                    Spacer(modifier = Modifier.height(2.dp))
                    Card {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "推論バックエンド",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = if (showGenieXBackendHelp) {
                                    "GenieX の NPU 実行には、対応するSnapdragon端末とQ4_0、またはGemma 3のQ4_K_MのGGUFが必要です。"
                                } else "ローカル推論に使うバックエンドを選択します。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            val currentBackendSelection = settingsData.inferenceBackendSelection
                            val residentPolicySummary = localInferenceResidencyPolicyForUserFacingSelection(
                                currentBackendSelection,
                            ).toSummary()
                            Text(
                                text = "ローカル常駐方針: ${residentPolicySummary.oneLine}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("settingsResidentBackendPolicySummary"),
                            )
                            if (settingsData.developerAccessEnabled) {
                                Text(
                                    text = residentPolicySummary.diagnosticText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.testTag("settingsResidentBackendPolicyDiagnostics"),
                                )
                            }
                            LocalBackendChoices(currentBackendSelection) { selection ->
                                scope.launch { settingsPreferences.saveInferenceBackendSelection(selection) }
                            }
                            if (currentBackendSelection == InferenceBackendSelection.NPU && !showGenieXBackendHelp) {
                                Text(
                                    text = NPU_EXPERIMENTAL_BACKEND_DESCRIPTION,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (settingsData.developerAccessEnabled) {
                                Text(
                                    text = "NPU standard route phase（developer）",
                                    style = MaterialTheme.typography.titleSmall,
                                )
                                Text(
                                    text = "S1〜S5 は backend ではなく標準ルートの legacy developer phase です。通常の backend list には NPU ローカル として1項目だけ表示します。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                InferenceBackendSelection.developerNpuPhaseEntries.forEach { selection ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                scope.launch {
                                                    settingsPreferences.saveInferenceBackendSelection(selection)
                                                }
                                            }
                                            .padding(vertical = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        RadioButton(
                                            selected =
                                                settingsData.npuStandardRouteSelectionSource ==
                                                    NpuStandardRouteSelectionSource.DEVELOPER_PHASE_OVERRIDE &&
                                                    settingsData.npuStandardRouteMode == selection.npuStandardRouteMode,
                                            onClick = {
                                                scope.launch {
                                                    settingsPreferences.saveInferenceBackendSelection(selection)
                                                }
                                            },
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(text = selection.displayLabel, style = MaterialTheme.typography.bodyMedium)
                                    }
                                }
                                Text(
                                    text = "Phase 6〜8 は debug.lami.npu_standard_route_phase=6..8 で確認済みです。既存 preference key は互換維持します。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                    if (settingsData.developerAccessEnabled) {
                        var diagnosticCaptureChanging by remember { mutableStateOf(false) }
                        Spacer(modifier = Modifier.height(2.dp))
                        Card {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = "チャットDEV診断",
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                ListItem(
                                    headlineContent = { Text("会話を含む診断を有効にする") },
                                    supportingContent = {
                                        Text("入力や応答が端末内の診断ログに含まれることがあります。オフにするとログを削除します。アプリのプロセスを再起動するとオフになります。")
                                    },
                                    trailingContent = {
                                        Switch(
                                            checked = DebugTraceFile.isActive(diagnosticSession),
                                            enabled = !diagnosticCaptureChanging,
                                            onCheckedChange = { enabled ->
                                                diagnosticCaptureChanging = true
                                                scope.launch {
                                                    try {
                                                        val changed = withContext(Dispatchers.IO) {
                                                            DebugTraceFile.setEnabled(context.applicationContext, enabled)
                                                        }
                                                        if (!changed) snackbarHostState.showSnackbar("診断ファイルを消去できませんでした")
                                                    } finally {
                                                        diagnosticCaptureChanging = false
                                                    }
                                                }
                                            },
                                            modifier = Modifier.testTag("conversationDiagnosticsCapture"),
                                        )
                                    },
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(2.dp))
                        Card {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = "NPU max output tokens（開発用）",
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                Text(
                                    text = "開発者向け設定です。NPU標準ルートの出力token上限を比較します。既定は128です。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                val currentNpuMaxOutputTokens = settingsData.npuStandardRouteMaxOutputTokens
                                NpuStandardRoutePreferences.selectableMaxOutputTokens.forEach { maxOutputTokens ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                scope.launch {
                                                    settingsPreferences.saveNpuStandardRouteMaxOutputTokens(maxOutputTokens)
                                                }
                                            }
                                            .padding(vertical = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        RadioButton(
                                            selected = currentNpuMaxOutputTokens == maxOutputTokens,
                                            onClick = {
                                                scope.launch {
                                                    settingsPreferences.saveNpuStandardRouteMaxOutputTokens(maxOutputTokens)
                                                }
                                            },
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Column {
                                            Text(
                                                text = npuStandardRouteMaxOutputTokensDisplayLabel(maxOutputTokens),
                                                style = MaterialTheme.typography.bodyMedium,
                                            )
                                            Text(
                                                text = npuStandardRouteMaxOutputTokensDescription(maxOutputTokens),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(2.dp))
                        Card {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = LEGACY_QAIRT244_DIAGNOSTIC_TITLE,
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                Text(
                                    text = LEGACY_QAIRT244_DIAGNOSTIC_DESCRIPTION,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                SettingsToggleRowItem(
                                    headline = "Legacy QAIRT244 ChatScreen route",
                                    supporting = "key=dev_enable_qairt244_sm8750_npu_route。旧QAIRT診断経路用で、NPU標準ルートとは別です。",
                                    leadingIcon = Icons.Filled.BugReport,
                                    checked = settingsData.devEnableQairt244Sm8750NpuRoute,
                                    enabled = true,
                                    onCheckedChange = { enabled ->
                                        scope.launch {
                                            settingsPreferences.saveDevEnableQairt244Sm8750NpuRoute(enabled)
                                        }
                                    },
                                )
                                if (BuildConfig.CUSTOM_BUILD_EXPERIMENT) {
                                    Text(
                                        text = "customBuildExperimentDebugでも通常利用ではなくlegacy診断として扱います。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                } else {
                                    Text(
                                        text = "Legacy QAIRT244 prompt template",
                                        style = MaterialTheme.typography.titleSmall,
                                    )
                                    Text(
                                        text = "legacy ChatScreen route専用。NPU標準ルートのprompt shapingには使いません。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    val currentTemplateMode = settingsData.hiddenQairt244PromptTemplateMode
                                    HiddenQairt244PromptTemplateMode.entries.forEach { mode ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable {
                                                    scope.launch {
                                                        settingsPreferences.saveHiddenQairt244PromptTemplateMode(mode)
                                                    }
                                                }
                                                .padding(vertical = 2.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            RadioButton(
                                                selected = currentTemplateMode == mode,
                                                onClick = {
                                                    scope.launch {
                                                        settingsPreferences.saveHiddenQairt244PromptTemplateMode(mode)
                                                    }
                                                },
                                            )
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Column {
                                                Text(
                                                    text = mode.displayName,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                )
                                                Text(
                                                    text = mode.description,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        }
                                    }
                                }
                                if (BuildConfig.CUSTOM_BUILD_EXPERIMENT) {
                                    Text(
                                        text = "DEV NPU ChatScreen route boundary",
                                        style = MaterialTheme.typography.titleSmall,
                                    )
                                    Text(
                                        text = "key=dev_enable_npu_chatscreen_route / blocked adapter only / normal selectedPath=npu disabled",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(2.dp))
                    }
                    Card {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "マークダウン表示モード",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = "DEBUGビルド限定の比較機能です。compose-markdownは変更せず、ストリーミング中の補正経路だけを切り替えます。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            val currentMarkdownMode = settingsData.markdownStreamingMode
                            MarkdownStreamingMode.entries.forEach { mode ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            scope.launch {
                                                settingsPreferences.saveMarkdownStreamingMode(mode)
                                            }
                                        }
                                        .padding(vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    RadioButton(
                                        selected = currentMarkdownMode == mode,
                                        onClick = {
                                            scope.launch {
                                                settingsPreferences.saveMarkdownStreamingMode(mode)
                                            }
                                        },
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Column {
                                        Text(
                                            text = when (mode) {
                                                MarkdownStreamingMode.LAMI_RECOVERY_V1 -> "Lami Recovery v1（安全補正）"
                                                MarkdownStreamingMode.EDGE_GALLERY_COMPAT -> "Edge Gallery互換（軽量）"
                                            },
                                            style = MaterialTheme.typography.bodyMedium,
                                        )
                                        Text(
                                            text = when (mode) {
                                                MarkdownStreamingMode.LAMI_RECOVERY_V1 ->
                                                    "既存のMarkdown補正と安全なストリーミング結合を使います"
                                                MarkdownStreamingMode.EDGE_GALLERY_COMPAT ->
                                                    "\\n を改行へ置換し、repairをバイパスします"
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            item {
                CardSectionHeader(
                    title = "音声",
                    description = "回答の読み上げ設定を変更できます",
                    modifier = Modifier.padding(bottom = 2.dp)
                )
                Card {
                    SettingsToggleRowItem(
                        headline = "音声読み上げ",
                        supporting = "OFFにすると回答の読み上げを行いません",
                        leadingIcon = null,
                        checked = ttsEnabled,
                        enabled = true,
                        onCheckedChange = { enabled ->
                            scope.launch { settingsPreferences.setTtsEnabled(enabled) }
                        }
                    )
                    CalendarSpeechSettingsRows(settingsPreferences)
                    SettingsToggleRowItem(
                        headline = "音声出力OFF時にマスクを表示",
                        supporting = "チャット・ライブ会話で読み上げOFF、ミュート、音量ゼロ時に表示",
                        leadingIcon = null,
                        checked = showMuteMask,
                        onCheckedChange = { enabled ->
                            scope.launch { settingsPreferences.setShowMuteMask(enabled) }
                        },
                        modifier = Modifier.testTag("settingsShowMuteMask"),
                    )
                }
                if (BuildConfig.DEBUG) {
                    // 開発者向け実験機能のため、DEBUGビルドのみ表示する
                    Spacer(modifier = Modifier.height(2.dp))
                    Card {
                        SettingsToggleRowItem(
                            headline = "文区切りストリーミングTTS",
                            supporting = if (ttsEnabled) {
                                "応答生成中に、文の区切りごとに順次読み上げます（開発者向け）"
                            } else {
                                "音声読み上げがOFFのため変更できません"
                            },
                            leadingIcon = null,
                            checked = effectiveSentenceStreamingTtsChecked,
                            enabled = ttsEnabled,
                            switchColors = SwitchDefaults.colors(
                                disabledUncheckedThumbColor = MaterialTheme.colorScheme.outline,
                                disabledUncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                                disabledUncheckedBorderColor = MaterialTheme.colorScheme.outline
                            ),
                            onCheckedChange = { enabled ->
                                scope.launch { settingsPreferences.setDevEnableStreamingSentenceTts(enabled) }
                            }
                        )
                    }
                }
            }
            item(key = "conversation-style-settings") {
                ConversationStyleSettingsSection(settingsPreferences)
            }
            item(key = "live-conversation-settings") {
                LiveConversationSettingsSection(settingsPreferences)
            }
            item(key = "public-model-import") {
                PublicModelImportSettingsSection(publicModelImportController)
            }
            item(key = "voice-model-status") {
                VoiceAuditionSettingsSection(
                    controller = voiceAuditionController,
                    visible = voiceAuditionVisible,
                    appliedModelId = ttsVoiceModelId,
                    enabled = !publicModelImportState.importing,
                    onApplyModel = { id ->
                        scope.launch {
                            try {
                                settingsPreferences.setTtsVoiceModelId(id)
                            } catch (_: IOException) {
                                snackbarHostState.showSnackbar("読み上げモデルを保存できませんでした")
                            }
                        }
                    },
                )
            }
            item(key = "local-model-section") {
                CardSectionHeader(
                    title = "ローカルモデル",
                    description = "端末内で使用するモデルを設定します",
                    modifier = Modifier.padding(bottom = 2.dp)
                )
            }
            item(key = "local-model-cards") {
                if (ggufConfigured && liteRtConfigured) {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                            Text("ローカル推論エンジン", style = MaterialTheme.typography.titleMedium)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(null, LocalModelEngine.GENIEX, LocalModelEngine.LITERT_LM).forEach { engine ->
                                    FilterChip(
                                        selected = localRouting.selectedEngine == engine,
                                        onClick = { scope.launch { settingsPreferences.saveLocalModelEngine(engine) } },
                                        label = { Text(engine?.label ?: "自動") },
                                    )
                                }
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(2.dp))
                }
                if (ggufConfigured && !BuildConfig.DEBUG) {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                            Text("推論バックエンド", style = MaterialTheme.typography.titleMedium)
                            LocalBackendChoices(settingsData.inferenceBackendSelection) { selection ->
                                scope.launch { settingsPreferences.saveInferenceBackendSelection(selection) }
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(2.dp))
                }
                LocalModelSlotCard(LocalModelSlot.GenieXShared)
                Spacer(modifier = Modifier.height(2.dp))
                val highlightedSlots = resolveLocalModelHighlightSlots(
                    highlightedLocalModelFocus,
                    isNpuLiteRtConfigured,
                    isGenericLiteRtConfigured,
                )
                LocalModelSlotCard(
                    LocalModelSlot.NpuPreview,
                    highlighted = LocalModelSlot.NpuPreview in highlightedSlots,
                )
                Spacer(modifier = Modifier.height(2.dp))
                LocalModelSlotCard(
                    LocalModelSlot.GenericFallback,
                    highlighted = LocalModelSlot.GenericFallback in highlightedSlots,
                )
            }
            item {
                Card(onClick = { navgationController.navigate(SettingsRoute.ServerSettings.route) }) {
                    SettingsNavRowItem(
                        headline = "サーバー設定",
                        supporting = "PC・推論サービス・モデル解放",
                        leadingIcon = null,
                        onClick = null,
                    )
                }
            }
            item {
                CardSectionHeader(
                    title = "アプリ情報",
                    description = "このアプリについて",
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
            item {
                Card(
                    onClick = {
                        settingsBackStackEntry
                            ?.savedStateHandle
                            ?.set(ResetSettingsScrollOnReturnFromAboutKey, true)
                        navgationController.navigate(Routes.ABOUT)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    ),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
                ) {
                    SettingsNavRowItem(
                        headline = stringResource(R.string.about),
                        supporting = "バージョン情報とオープンソースライセンス",
                        leadingIcon = null,
                        onClick = null,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 4.dp)
                            .padding(vertical = 4.dp)
                    )
                }
            }
            item {
                Spacer(modifier = Modifier.height(36.dp))
            }
            }
            TopFadeOverlay(
                show = showTopFade,
                bg = scaffoldBg,
                height = fadeHeight,
                modifier = Modifier.align(Alignment.TopCenter).zIndex(1f),
                label = "settingsTopFade",
            )
            BottomFadeOverlay(
                show = showBottomFade,
                bg = scaffoldBg,
                height = fadeHeight,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    // 下: IME 表示時にフェードがキーボードに隠れないよう最小限だけ持ち上げる
                    .padding(bottom = bottomDp)
                    .zIndex(1f),
                label = "settingsBottomFade",
            )
        }
    }
}



@Composable
private fun CardSectionHeader(
    title: String,
    description: String? = null,
    modifier: Modifier = Modifier,
    topPadding: Dp = 16.dp
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = modifier.padding(top = topPadding)
    ) {
        Text(
            title,
            style = MaterialTheme.typography.titleMedium.copy(
                fontWeight = FontWeight.Bold
            )
        )
        if (!description.isNullOrBlank()) {
            Text(
                description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private val settingsConnectionClient = serverHttpClient(connectTimeoutMs = 2_000, readTimeoutMs = 3_000)

internal suspend fun isValidURL(
    urlString: String,
    provider: RemoteProvider = RemoteProvider.OLLAMA,
    strata: StrataConnectionSettings = StrataConnectionSettings(),
): ConnectionValidationResult {
    val formatResult = validateUrlFormat(urlString, authenticated = strata.apiKey.isNotBlank())
    if (!formatResult.isValid) {
        return ConnectionValidationResult(
            normalizedUrl = formatResult.normalizedUrl,
            isSuccess = false,
            isReachable = false,
            errorMessage = formatResult.errorMessage
        )
    }
    return try {
        val baseUrl = formatResult.normalizedUrl.trimEnd('/')
        val compatible = provider.toOpenAiCompatibleConfig(baseUrl, strata).takeIf { provider.usesOpenAiCompatibleApi() }
        val requestUrl = compatible?.let { "${it.baseUrl}models" } ?: "$baseUrl/api/tags"
        val apiKey = compatible?.defaultApiKey ?: strata.apiKeyFor(baseUrl)
        val request = Request.Builder().url(requestUrl).bearerToken(apiKey).build()

        settingsConnectionClient.newCall(request).execute().use { response ->
            val code = response.code
            val isSuccess = code in 200..299
            if (code == 401 && provider.usesConnectionApiKey()) {
                return ConnectionValidationResult(
                    normalizedUrl = formatResult.normalizedUrl,
                    isSuccess = false,
                    isReachable = false,
                    errorMessage = "${provider.displayName} 接続キーを確認してください (HTTP 401)",
                )
            }
            val warningMessage = when (code) {
                301, 302, 303, 307, 308 -> "${request.url.host} はリダイレクトを返しました (HTTP $code)。最終URLを設定してください"
                401 -> "${request.url.host} に認証が必要です (HTTP $code)。"
                else -> null
            }

            ConnectionValidationResult(
                normalizedUrl = formatResult.normalizedUrl,
                isSuccess = isSuccess,
                isReachable = isSuccess || warningMessage != null,
                warningMessage = warningMessage,
                errorMessage = if (!isSuccess && warningMessage == null) "接続できません (HTTP $code)" else null
            )
        }
    } catch (e: IllegalArgumentException) {
        ConnectionValidationResult(
            normalizedUrl = formatResult.normalizedUrl,
            isSuccess = false,
            isReachable = false,
            errorMessage = PORT_ERROR_MESSAGE
        )
    } catch (e: IOException) {
        ConnectionValidationResult(
            normalizedUrl = formatResult.normalizedUrl,
            isSuccess = false,
            isReachable = false,
            errorMessage = "接続できません"
        )
    }
}

@VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
internal suspend fun validateActiveConnections(
    inputs: List<ServerInput>,
    validateConnection: suspend (String) -> ConnectionValidationResult
): Map<String, ConnectionValidationResult> {
    val activeInputs = inputs.filter { it.isActive }
    return activeInputs.associate { input ->
        val validation = validateConnection(input.url)
        input.localId to validation
    }
}

@VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
internal suspend fun saveServers(
    inputsToSave: List<BaseUrl>,
    baseUrlRepository: BaseUrlRepository,
    modelPreferenceRepository: ModelPreferenceRepository,
    saveConnectionSettings: suspend (BaseUrlInitializationState) -> Unit = {},
    refreshBaseUrl: suspend (BaseUrlRepository, ModelPreferenceRepository) -> BaseUrlInitializationState
): BaseUrlInitializationState {
    val initializationState = withContext(Dispatchers.IO) {
        baseUrlRepository.replaceAll(inputsToSave, refreshActive = false)
        val state = refreshBaseUrl(baseUrlRepository, modelPreferenceRepository)
        saveConnectionSettings(state)
        state
    }
    baseUrlRepository.updateActiveBaseUrl(initializationState.baseUrl)
    return initializationState
}

@Preview(showBackground = true)
@Composable
fun SettingsPreview() {
    val dummyNav = rememberNavController()
    MaterialTheme(colorScheme = darkColorScheme()) {
        Settings(dummyNav)
    }
}

@Composable
private fun LocalBackendChoices(
    current: InferenceBackendSelection,
    onSelect: (InferenceBackendSelection) -> Unit,
) {
    InferenceBackendSelection.userFacingEntries.forEach { selection ->
        Row(
            modifier = Modifier.fillMaxWidth().clickable { onSelect(selection) }.padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = current == selection, onClick = { onSelect(selection) })
            Spacer(modifier = Modifier.width(8.dp))
            Text(selection.displayLabel, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
