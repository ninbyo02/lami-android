package io.github.ninbyo02.lami.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.tts.SpeechQualityEvidencePolicy
import io.github.ninbyo02.lami.tts.SpeechQualityReview
import io.github.ninbyo02.lami.tts.SpeechQualityJobs
import io.github.ninbyo02.lami.tts.SpeechQualityRuntime
import io.github.ninbyo02.lami.tts.SpeechQualityStateReadException
import io.github.ninbyo02.lami.tts.SpeechQualityPreviewController
import io.github.ninbyo02.lami.tts.SpeechQualityPreviewState
import io.github.ninbyo02.lami.tts.SpeechQualityRule
import io.github.ninbyo02.lami.tts.SpeechQualityUserCheck
import io.github.ninbyo02.lami.tts.SpeechQualityUserReadings
import io.github.ninbyo02.lami.tts.isSupertonicLight5Voice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SpeechQualitySettingsSection(appliedModelId: String?, canInspect: Boolean, preview: SpeechQualityPreviewController) {
    // Ordinary app UI owns its own state. Other feature tests must not start
    // production jobs or change the user's pronunciation dictionary.
    if (SpeechQualityRuntime.testRuntime()) return
    val context = LocalContext.current.applicationContext
    val runtime = remember(context) { SpeechQualityRuntime.runtime(context) }
    val state by runtime.state.collectAsState()
    val scope = rememberCoroutineScope()
    var result by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }

    fun changeStore(action: () -> Unit) {
        scope.launch(Dispatchers.IO) {
            try {
                action()
            } catch (_: SpeechQualityStateReadException) {
                runtime.refresh()
            }
        }
    }
    val previewState by preview.state.collectAsState()
    val supported = appliedModelId.isSupertonicLight5Voice()
    val rules = state.rules.filter { it.active && it.fingerprint == state.fingerprint }
    var reviews by remember { mutableStateOf(emptyList<SpeechQualityReview>()) }
    LaunchedEffect(state) { reviews = withContext(Dispatchers.Default) { SpeechQualityEvidencePolicy.reviews(state) } }
    val running = state.runningUntil > System.currentTimeMillis()
    LaunchedEffect(runtime) {
        while (true) { withContext(Dispatchers.IO) { runtime.refresh() }; delay(2_000) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().testTag("speech-quality")) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("端末内の音声改善", style = MaterialTheme.typography.titleMedium)
            Switch(checked = state.enabled, enabled = !state.readFailed, onCheckedChange = { value ->
                changeStore {
                    runtime.store.update { it.enabled = value }
                    if (!value) SpeechQualityJobs.stop(context)
                    runtime.refresh(); runtime.wake.trySend(Unit)
                }
            }, modifier = Modifier.testTag("speech-quality-enabled"))
        }
        Text("通常チャットとライブ会話で再生が完了した区間を記録し、充電中にLAMIを使用していないとき、順番に無音で検査します。会話・音声入力を優先します。音声は端末内だけに最大128MB、3日間保存します。判断材料待ちの文章は最大256区間、30日間残し、読みなどの根拠が増えたときに再検査します。保存できない音声も文章を残し、再合成して点検します。",
            style = MaterialTheme.typography.bodySmall)
        if (!supported) Text("自動検査は Supertonic 3 Light5 を使用するときに動作します。", style = MaterialTheme.typography.bodySmall)
        Text("読み一致 ${state.checked} ／ 判定保留 ${state.deferred} ／ 検査待ち ${state.tasks.count { it.confirmed }} ／ 補正 ${rules.count { !it.pendingProof }}",
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("speech-quality-counts"))
        Text("一致の内訳：原音声 ${state.originalChecked} ／ 再合成 ${state.replayChecked}", style = MaterialTheme.typography.bodySmall)
        val legacyChecked = state.checked - state.originalChecked - state.replayChecked
        if (legacyChecked > 0) Text("更新前の読み一致 $legacyChecked 件は内訳の集計対象外です。", style = MaterialTheme.typography.bodySmall)
        Text("全区間の記録 ${state.recorded} ／ 記録できなかった区間 ${state.notRecorded}", style = MaterialTheme.typography.bodySmall)
        val replayPending = state.tasks.count { it.confirmed && it.captureId != null && it.pcm == null }
        if (replayPending > 0) Text("原音声なしの検査待ち $replayPending 件：文章を再合成して点検します。", style = MaterialTheme.typography.bodySmall)
        if (state.cancelled > 0) Text("再生中断などによる除外 ${state.cancelled} 区間", style = MaterialTheme.typography.bodySmall)
        if (state.lastError.isNotBlank()) Text(state.lastError, style = MaterialTheme.typography.bodySmall)
        val transferStates = rules.mapNotNull { it.transfer }
        Text("別文への自動補正 ${transferStates.count { it.status == "verified" }}語 ／ 検証待ち ${transferStates.count { it.pending }}語 ／ 保留 ${transferStates.count { it.status == "deferred" }}語",
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("speech-quality-transfer-counts"))
        val study = state.study
        Text("実利用の読みの測定", style = MaterialTheme.typography.titleSmall)
        Text("再生音声の初回検査 ${study.originals}件：読み一致 ${study.correct} ／ 誤読疑い ${study.errors} ／ 判定保留 ${study.uncertain} ／ 音声異常 ${study.audioErrors}",
            style = MaterialTheme.typography.bodySmall)
        Text("別文補正の比較対象 ${study.pairEligible} ／ 比較できた ${study.pairs} ／ 両側を判定できず ${study.pairUncertain}",
            style = MaterialTheme.typography.bodySmall)
        if (study.pairs > 0) {
            fun rate(value: Double?) = value?.let { String.format(java.util.Locale.JAPAN, "%.1f", it) } ?: "—"
            Text("同じ実利用文の比較 ${study.pairs}件・${study.contexts.size}${if (study.contextLimitReached) "+" else ""}文脈：補正なし再生成 ${study.beforeErrors}件（${rate(study.beforeRate)}%） → 実再生 ${study.actualErrors}件（${rate(study.actualRate)}%）",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("speech-quality-study-rates"))
            Text("改善 ${study.improved} ／ 悪化 ${study.regressed}", style = MaterialTheme.typography.bodySmall)
            if (!study.enoughContexts) Text("まだ少数の参考値です。会話を続けて、違う文章での結果を集めます。", style = MaterialTheme.typography.bodySmall)
        } else Text("別文への補正を実際の会話で使うと、充電中に同じ文章を補正なしでも再生成して比較します。まだ改善率を出せるデータがありません。",
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("speech-quality-study-empty"))
        Text("補正の検証に使った文章と試験用の音声は改善率から除外します。認識器による自動評価で、元の再生音声と再生成音声は区別します。",
            style = MaterialTheme.typography.bodySmall)
        if (study.pairUncertain > 0) Text("認識が不確かな区間や、補正前の処理にNPUを使い得る区間は、現在は比較を保留します。",
            style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { changeStore {
                SpeechQualityJobs.manual(context); runtime.refresh()
            } }, enabled = state.enabled && supported && canInspect && !running && state.fingerprint.isNotBlank(),
                modifier = Modifier.testTag("speech-quality-run")) { Text(if (running) "検査中…" else "今すぐ検査") }
            TextButton(onClick = { changeStore {
                SpeechQualityJobs.stop(context); runtime.store.clearAudio(); runtime.refresh()
            } }, enabled = !state.readFailed, modifier = Modifier.testTag("speech-quality-clear")) { Text("検査音声を削除") }
        }
        TextButton(onClick = { changeStore {
            SpeechQualityJobs.stop(context); runtime.store.clearPending(); runtime.refresh()
        } }, enabled = !state.readFailed, modifier = Modifier.testTag("speech-quality-clear-pending")) { Text("検査待ちの文章と音声を削除") }
        if (running || state.userAuditRequested) TextButton(onClick = { changeStore {
            SpeechQualityJobs.stop(context); runtime.refresh()
        } }, modifier = Modifier.testTag("speech-quality-stop")) { Text("検査を停止") }
        SpeechQualityEvidenceSection(reviews,
            unresolved = state.evidence.count { it.outcome == "uncertain" },
            rechecked = state.evidence.sumOf { it.rechecks }, resolved = state.evidence.count { it.outcome != "uncertain" },
            pendingProof = rules.count { it.pendingProof }, saving = saving,
            canListen = supported && canInspect && !previewState.busy,
            retainedIds = state.evidence.filter { it.task.pcm != null }.map { it.id }.toSet(),
            onConfirm = { review, kana ->
                saving = true
                scope.launch {
                    val saved = withContext(Dispatchers.IO) { runCatching {
                        runtime.store.confirmReview(review.id, review.evidenceId, kana)
                        runtime.refresh(); runtime.wake.trySend(Unit); SpeechQualityRuntime.updated(context)
                    } }
                    result = saved.fold(onSuccess = { "読みを保存しました。使う文を自動で判断し、充電中に検証します。" },
                        onFailure = { it.message ?: "読みを保存できませんでした。" })
                    saving = false
                }
            },
            onPostpone = { id -> changeStore { runtime.store.postponeReview(id); runtime.refresh() } },
            onListen = { id -> state.evidence.firstOrNull { it.id == id }?.let { preview.playRecorded(it.task, runtime.store) } })
        val regeneratedEvidence = state.evidence.count { it.rechecks > 0 && it.assessmentKind == "regenerated" }
        if (regeneratedEvidence > 0) Text("再判定のうち $regeneratedEvidence 区間は原音声がないため再合成で点検しました。過去の発音の判定とは区別します。", style = MaterialTheme.typography.bodySmall)
        SpeechQualityUserChecksSection(state.userChecks, rules.count { it.origin == "user" },
            canRecheck = state.enabled && supported && canInspect && !running && state.fingerprint.isNotBlank(),
            onRecheck = { changeStore {
                SpeechQualityJobs.manual(context, forceUserReadings = true); runtime.refresh()
            } })
        SpeechQualityReadingEditor(
            rules = rules, canSave = supported && state.fingerprint.isNotBlank(),
            canPreview = supported && canInspect && state.fingerprint.isNotBlank(),
            saving = saving, preview = previewState, result = result,
            onSave = { word, kana, play ->
                saving = true
                scope.launch {
                    val saved = withContext(Dispatchers.IO) { runCatching {
                        runtime.store.addUserReading(word, kana)
                        SpeechQualityRuntime.updated(context)
                        runtime.refresh()
                        runtime.wake.trySend(Unit)
                        runtime.nextReplySnapshot
                    } }
                    saved.fold(onSuccess = { snapshot ->
                        result = if (play && preview.play(word, snapshot)) "保存しました。保存した読みを試聴します。"
                            else "保存しました。次の発話から反映します。"
                    }, onFailure = {
                        result = if (it is IllegalStateException) it.message ?: "補正を保存できませんでした。"
                            else "短い語句と、かなの読みを入力してください。"
                    })
                    saving = false
                }
            },
            onPreviewDraft = { word, kana ->
                val fingerprint = state.fingerprint
                saving = true
                result = null
                scope.launch {
                    val draft = withContext(Dispatchers.IO) { runCatching { runtime.store.previewReading(fingerprint, word, kana) } }
                    draft.onSuccess { snapshot ->
                        if (!preview.play(word, snapshot)) result = "試聴を開始できませんでした。"
                    }.onFailure { result = "この読みを試聴できませんでした。" }
                    saving = false
                }
            },
            onPreview = { rule ->
                // Consult the saved state, including a just-saved reading while another reply is active.
                scope.launch {
                    val snapshot = withContext(Dispatchers.IO) { runtime.refresh(); runtime.nextReplySnapshot }
                    preview.play(rule.scopeSources?.firstOrNull() ?: rule.aliases.firstOrNull() ?: rule.source, snapshot)
                }
            },
            onStop = preview::stop,
            onUndo = { id -> changeStore {
                runtime.store.revoke(id); SpeechQualityRuntime.updated(context); runtime.refresh()
            } },
        )
        HorizontalDivider()
    }
}


@Composable
internal fun SpeechQualityUserChecksSection(checks: List<SpeechQualityUserCheck>, registered: Int,
    canRecheck: Boolean, onRecheck: () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth().testTag("speech-quality-user-checks")) {
        Text("登録語の検査", style = MaterialTheme.typography.titleSmall)
        Text("保存した読みを正解として取り込み、原因に応じて調整します。単語・助詞付き・文章中で各2回確認し、合格した設定を自動反映します。保存した単語・読みは残し、変更のない語は結果を再利用します。",
            style = MaterialTheme.typography.bodySmall)
        Text("保存済み $registered 語 ／ 取り込み ${checks.size} 語 ／ 未検査 ${checks.count { it.pending && (it.progress?.rendered ?: 0) == 0 }} 語",
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("speech-quality-user-counts"))
        val retrying = checks.count { it.pending && (it.progress?.rendered ?: 0) > 0 }
        if (retrying > 0) Text("検査中・再検査待ち $retrying 語：途中までの結果を保存し、会話の後に続きを検査します。",
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("speech-quality-user-resuming"))
        Text("確認済み ${checks.count { it.status == "verified" }} ／ 調整済み ${checks.count { it.status == "improved" }} ／ 判定保留 ${checks.count { it.status == "deferred" }}",
            style = MaterialTheme.typography.bodySmall)
        if (checks.isNotEmpty()) TextButton(onClick = { expanded = !expanded },
            modifier = Modifier.testTag("speech-quality-user-list-toggle")) {
            Text(if (expanded) "取り込んだ単語を閉じる" else "取り込んだ単語を見る")
        }
        if (expanded) for (check in checks) Column(Modifier.fillMaxWidth().testTag("speech-quality-user-item-${check.ruleId}")) {
            Text("${check.word} → ${check.reading}", style = MaterialTheme.typography.bodyMedium)
            Text("${check.statusLabel} ／ ${check.cases.size}条件", style = MaterialTheme.typography.bodySmall,
                color = if (check.status == "deferred") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            if (check.detail.isNotBlank()) Text(check.detail, style = MaterialTheme.typography.bodySmall)
            check.progress?.let { progress ->
                Text("合成・検査 ${progress.rendered}回 ／ 検査した調整候補 ${progress.tried.size + if (progress.candidate == null) 0 else 1}通り",
                    style = MaterialTheme.typography.bodySmall)
                if (progress.failures.isNotEmpty()) Text("調整前を含む検査履歴：" + progress.failures.keys.take(4)
                    .joinToString("・", transform = io.github.ninbyo02.lami.tts.SpeechQualityUserAssessment::label),
                    style = MaterialTheme.typography.bodySmall)
                var diagnostics by rememberSaveable(check.signature) { mutableStateOf(false) }
                if (progress.last != null) {
                    TextButton(onClick = { diagnostics = !diagnostics }, modifier = Modifier.testTag("speech-quality-user-detail-${check.ruleId}")) {
                        Text(if (diagnostics) "検査の詳細を閉じる" else "検査の詳細")
                    }
                    if (diagnostics) {
                        val evidence = progress.last
                        Text("直近の不一致：" + io.github.ninbyo02.lami.tts.SpeechQualityUserAssessment.detail(check, evidence),
                            style = MaterialTheme.typography.bodySmall)
                        Text("文字起こし：${evidence.transcript.ifBlank { "判定できません" }}", style = MaterialTheme.typography.bodySmall)
                        if (evidence.phones != null) {
                            Text("音素認識の確信度：${(evidence.phones.confidence * 100).toInt()}％", style = MaterialTheme.typography.bodySmall)
                            val difference = io.github.ninbyo02.lami.tts.SpeechQualityPhonemes.differences(evidence.expectedPhones, evidence.phones.phones)
                            if (difference.isNotBlank()) Text("音の違いの推定：$difference", style = MaterialTheme.typography.bodySmall)
                        }
                        Text("音割れ ${evidence.wave.clipped} ／ 語中無音 ${evidence.wave.internalQuietMs}ms ／ 高さの急変 ${evidence.wave.pitchJumps ?: 0}",
                            style = MaterialTheme.typography.bodySmall)
                        val baseline = progress.baseline.firstOrNull { it.caseIndex == evidence.caseIndex }
                        Text("声の高さ ${evidence.wave.pitch.toInt()}Hz" +
                            (baseline?.let { " ／ 調整前 ${it.wave.pitch.toInt()}Hz" } ?: "") +
                            " ／ 発話 ${evidence.wave.frames / 24}ms", style = MaterialTheme.typography.bodySmall)
                        Text("合成 ${evidence.synthesisMillis}ms" + (evidence.firstAudioMillis?.let { " ／ 最初の音声まで ${it}ms" } ?: ""),
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        TextButton(onClick = onRecheck, enabled = canRecheck && registered > 0,
            modifier = Modifier.testTag("speech-quality-user-recheck-all")) { Text("登録語をすべて再検査") }
    }
}

@Composable
internal fun SpeechQualityReadingEditor(
    rules: List<SpeechQualityRule>, canSave: Boolean, canPreview: Boolean, saving: Boolean,
    preview: SpeechQualityPreviewState, result: String?,
    onSave: (String, String, Boolean) -> Unit, onPreviewDraft: (String, String) -> Unit,
    onPreview: (SpeechQualityRule) -> Unit,
    onStop: () -> Unit, onUndo: (String) -> Unit,
) {
    var surface by rememberSaveable { mutableStateOf("") }
    var reading by rememberSaveable { mutableStateOf("") }
    var showAll by rememberSaveable { mutableStateOf(false) }
    val word = surface.trim()
    val suggestions = remember(word) { SpeechQualityUserReadings.suggestions(word) }
    val filled = word.isNotBlank() && reading.isNotBlank()
    val ready = canPreview && !saving && !preview.busy
    Text("発音を修正", style = MaterialTheme.typography.titleSmall)
    OutlinedTextField(surface, { surface = it }, label = { Text("語・短い発話句") }, singleLine = true,
        modifier = Modifier.fillMaxWidth().testTag("speech-quality-source"))
    for (kana in suggestions) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { reading = kana }, enabled = !saving,
                modifier = Modifier.weight(1f).testTag("speech-quality-suggestion-$kana")) {
                Text("$word → $kana")
            }
            TextButton(onClick = { onPreviewDraft(word, kana) }, enabled = ready,
                modifier = Modifier.testTag("speech-quality-suggestion-preview-$kana")) { Text("試聴") }
        }
    }
    OutlinedTextField(reading, { reading = it }, label = { Text("正しい読み（かな）") }, singleLine = true,
        modifier = Modifier.fillMaxWidth().testTag("speech-quality-reading"))
    Text("保存後の次の発話から反映します。数字を含む語や1文字の補正は単独の語句に適用します。",
        style = MaterialTheme.typography.bodySmall)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(enabled = canSave && !saving && filled,
            onClick = { onSave(word, reading.trim(), false) },
            modifier = Modifier.testTag("speech-quality-save")) { Text("読みを保存") }
        Button(enabled = ready && filled,
            onClick = { onSave(word, reading.trim(), true) },
            modifier = Modifier.testTag("speech-quality-save-preview")) { Text("保存して試聴") }
    }
    if (preview.busy) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (preview.audioStarted) "試聴中：${preview.source}" else "音声を準備中：${preview.source}",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            TextButton(onClick = onStop, modifier = Modifier.testTag("speech-quality-preview-stop")) { Text("停止") }
        }
    } else if (preview.completed) Text("試聴が完了しました。", style = MaterialTheme.typography.bodySmall)
    preview.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("speech-quality-preview-error")) }
    result?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    for (rule in rules.sortedByDescending { it.createdAt }.take(if (showAll) Int.MAX_VALUE else 5)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("${rule.aliases.firstOrNull() ?: rule.source} → ${rule.profile.nativeText}",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            if (rule.pendingProof) Text("音声検証待ち", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { onPreview(rule) }, enabled = ready && !rule.pendingProof,
                modifier = Modifier.testTag("speech-quality-preview-${rule.id}")) { Text("試聴") }
            TextButton(onClick = { onUndo(rule.id) }, enabled = !saving) { Text("戻す") }
        }
    }
    if (rules.size > 5) TextButton(onClick = { showAll = !showAll }) {
        Text(if (showAll) "表示を少なくする" else "補正をすべて表示（${rules.size}件）")
    }
}
