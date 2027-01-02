package io.github.ninbyo02.lami.ui.screens.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.conversation.*
import io.github.ninbyo02.lami.ui.screens.home.NaturalConversationPolicy
import io.github.ninbyo02.lami.ui.screens.home.NpuConversationBudgetPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private fun ConversationStyleSettings.styleName(id: String): String = when (id) {
    INHERIT_STYLE -> "共通設定を使用"
    NEUTRAL_STYLE -> "ニュートラル（推奨）"
    MODEL_STANDARD_STYLE -> "設定なし（モデル標準）"
    else -> presets.firstOrNull { it.id == id }?.name ?: "ニュートラル（推奨）"
}

@Composable
private fun StyleChoices(config: ConversationStyleSettings, selected: String, allowInherit: Boolean = false, choose: (String) -> Unit) {
    Column(Modifier.selectableGroup()) {
        ((if (allowInherit) listOf(INHERIT_STYLE) else emptyList()) + listOf(MODEL_STANDARD_STYLE, NEUTRAL_STYLE) + config.presets.map { it.id }).forEach { id ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .testTag((if (allowInherit) "conversation-style-override-" else "conversation-style-") + id)
                    .selectable(selected == id, role = Role.RadioButton) { choose(id) },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = selected == id, onClick = null)
                Text(config.styleName(id), Modifier.padding(start = 8.dp))
            }
        }
    }
}

@Composable
internal fun ConversationStyleSettingsSection(preferences: SettingsPreferences, localTargetsOverride: List<ConversationStyleModelTarget>? = null) {
    val loaded by preferences.conversationStyleFlow.collectAsState(initial = null)
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    var editor by remember { mutableStateOf<ConversationStylePreset?>(null) }
    var showImport by remember { mutableStateOf(false) }
    var showOverride by remember { mutableStateOf(false) }
    var showPreview by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf<ConversationStylePreset?>(null) }
    var feedback by remember { mutableStateOf<String?>(null) }
    val config = loaded
    fun update(transform: (ConversationStyleSettings) -> ConversationStyleSettings, done: (() -> Unit)? = null) {
        scope.launch {
            try {
                preferences.updateConversationStyle(transform)
                feedback = null
                done?.invoke()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                feedback = "設定を保存できませんでした。入力や登録件数を確認してください。"
            }
        }
    }
    Text("会話スタイル", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp, bottom = 4.dp))
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (config == null) {
                Text("設定を読み込んでいます")
                return@Column
            }
            Text("通常の会話に適用します。操作権限・記憶・専用エージェント指示は変更しません。サーバー利用時は指示も送信されるため秘密情報は入力しないでください。", style = MaterialTheme.typography.bodySmall)
            StyleChoices(config, config.selected, choose = { id -> update({ it.copy(selected = id) }) })
            if (config.selected == MODEL_STANDARD_STYLE) {
                Text("独自の口調指示を外し、事実・実行結果に関する共通指示は維持します。", style = MaterialTheme.typography.bodySmall)
            }
            OutlinedButton(
                onClick = { editor = ConversationStylePreset(name = "", prompt = "") },
                enabled = config.presets.size < 12,
                modifier = Modifier.testTag("conversation-style-custom-add"),
            ) { Text("カスタムプリセットを追加") }
            OutlinedButton(
                onClick = { editor = ConversationManager.friendlyDraft() },
                enabled = config.presets.size < 12,
                modifier = Modifier.testTag("conversation-style-friendly-add"),
            ) { Text("親しみやすい会話の試験案を追加") }
            config.presets.forEach { preset ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(preset.name, Modifier.weight(1f))
                    TextButton(onClick = { editor = preset }) { Text("編集") }
                    TextButton(onClick = { remove = preset }) { Text("削除") }
                }
            }
            HorizontalDivider()
            Text("モデル別設定", style = MaterialTheme.typography.titleSmall)
            Text("登録済みのモデルを選択すると識別子を自動取得します。個別設定を共通設定より優先します。", style = MaterialTheme.typography.bodySmall)
            config.modelOverrides.entries.sortedBy { it.key }.forEach { (key, id) ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(config.modelLabels[key] ?: key, style = MaterialTheme.typography.bodySmall)
                        Text(config.styleName(id), style = MaterialTheme.typography.bodyMedium)
                    }
                    TextButton(onClick = { update({ it.clearModelOverride(key) }) }) { Text("解除") }
                }
            }
            TextButton(onClick = { showOverride = true }) { Text("モデル別設定を追加・更新") }
            HorizontalDivider()
            TextButton(onClick = { showPreview = true }) { Text("適用プロンプトを確認") }
            TextButton(onClick = {
                clipboard.setText(AnnotatedString(ConversationStyleCodec.encode(config)))
                feedback = "会話スタイルのJSONをクリップボードにコピーしました。"
            }) { Text("JSONをコピー（エクスポート）") }
            TextButton(onClick = { showImport = true }) { Text("JSONから復元（インポート）") }
            feedback?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
    if (config == null) return
    editor?.let { initial ->
        PresetEditor(initial, onDismiss = { editor = null }, onSave = { preset ->
            update({ current ->
                val items = if (current.presets.any { it.id == preset.id })
                    current.presets.map { if (it.id == preset.id) preset else it }
                else current.presets + preset
                current.copy(presets = items, selected = if (current.presets.none { it.id == preset.id }) preset.id else current.selected)
            }) { editor = null }
        })
    }
    remove?.let { preset ->
        AlertDialog(onDismissRequest = { remove = null }, title = { Text("プリセットを削除") },
            text = { Text("「" + preset.name + "」と、このプリセットを参照するモデル別設定を削除します。共通選択中ならニュートラルに戻ります。") },
            confirmButton = { TextButton(onClick = { update({ it.remove(preset.id) }) { remove = null } }) { Text("削除") } },
            dismissButton = { TextButton(onClick = { remove = null }) { Text("キャンセル") } })
    }
    if (showImport) {
        var raw by remember { mutableStateOf("") }
        var error by remember { mutableStateOf<String?>(null) }
        AlertDialog(onDismissRequest = { showImport = false }, title = { Text("会話スタイルJSONを復元") },
            text = { Column {
                Text("現在のプリセット・選択・モデル別設定を置き換えます。会話履歴や他の設定は変更しません。")
                OutlinedTextField(raw, { raw = it; error = null }, label = { Text("JSON") }, minLines = 4, maxLines = 8)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            } },
            confirmButton = { TextButton(onClick = {
                val decoded = runCatching { ConversationStyleCodec.decode(raw) }.getOrNull()
                if (decoded == null) error = "JSON形式・文字数・参照先を確認してください。"
                else update({ decoded }) { showImport = false }
            }) { Text("置き換える") } },
            dismissButton = { TextButton(onClick = { showImport = false }) { Text("キャンセル") } })
    }
    if (showOverride) {
        var local by remember { mutableStateOf(true) }
        var target by remember { mutableStateOf<ConversationStyleModelTarget?>(null) }
        var choice by remember { mutableStateOf(INHERIT_STYLE) }
        var error by remember { mutableStateOf<String?>(null) }
        AlertDialog(onDismissRequest = { showOverride = false }, title = { Text("モデル別スタイル") },
            text = { Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(local, { local = true; target = null }); Text("ローカル")
                    RadioButton(!local, { local = false; target = null }); Text("サーバー")
                }
                ConversationStyleModelPicker(preferences, local, target, onSelect = { selected ->
                    target = selected
                    choice = config.overrideFor(selected?.identity) ?: INHERIT_STYLE
                    error = null
                }, localTargetsOverride = localTargetsOverride)
                StyleChoices(config, choice, allowInherit = true) { choice = it }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            } },
            confirmButton = { TextButton(onClick = {
                val selected = target
                if (selected == null) error = "モデルを選択してください。"
                else update({ it.withModelOverride(selected, choice) }) { showOverride = false }
            }, modifier = Modifier.testTag("conversation-style-override-save")) { Text("保存") } },
            dismissButton = { TextButton(onClick = { showOverride = false }) { Text("キャンセル") } })
    }
    if (showPreview) {
        var local by remember { mutableStateOf(true) }
        var target by remember { mutableStateOf<ConversationStyleModelTarget?>(null) }
        var utterance by remember { mutableStateOf("おはよう") }
        val style = config.resolveForModel(target?.identity)
        val instruction = if (local) NaturalConversationPolicy.forLocalChat(utterance, style)
            else NaturalConversationPolicy.forRemote(null, false, utterance, style = style).orEmpty()
        AlertDialog(onDismissRequest = { showPreview = false }, title = { Text("適用プロンプトの確認") },
            text = { Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(local, { local = true; target = null }); Text("ローカル")
                    RadioButton(!local, { local = false; target = null }); Text("サーバー")
                }
                ConversationStyleModelPicker(preferences, local, target, onSelect = { target = it }, localTargetsOverride = localTargetsOverride)
                if (target != null) TextButton(onClick = { target = null }) { Text("共通設定のプレビューに戻る") }
                OutlinedTextField(utterance, { utterance = it }, label = { Text("試験入力（生成はしません）") })
                Text((target?.label ?: "通常チャットの共通選択") + ": " + config.styleName(style.id))
                Text(instruction, modifier = Modifier.testTag("conversation-style-preview-instruction"))
                Text("${instruction.length}文字 / 概算 ${NpuConversationBudgetPolicy.estimate(instruction)} トークン（モデルによって異なります）", style = MaterialTheme.typography.bodySmall)
                Text("実際の回答は新規チャットで確認できます。専用処理には個別の適用条件があります。", style = MaterialTheme.typography.bodySmall)
            } },
            confirmButton = { TextButton(onClick = { showPreview = false }) { Text("閉じる") } })
    }
}

@Composable
private fun PresetEditor(initial: ConversationStylePreset, onDismiss: () -> Unit, onSave: (ConversationStylePreset) -> Unit) {
    var name by remember(initial.id) { mutableStateOf(initial.name) }
    var prompt by remember(initial.id) { mutableStateOf(initial.prompt) }
    var localPrompt by remember(initial.id) { mutableStateOf(initial.localPrompt) }
    var personaPrompt by remember(initial.id) { mutableStateOf(initial.persona.prompt) }
    var localPersonaPrompt by remember(initial.id) { mutableStateOf(initial.persona.localPrompt) }
    var showPersona by remember(initial.id) {
        mutableStateOf(initial.persona != PersonaProfile())
    }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("カスタムプロンプト") },
        text = { Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(name, { name = it }, modifier = Modifier.testTag("conversation-style-editor-name"), label = { Text("プリセット名") }, singleLine = true)
            OutlinedTextField(prompt, { prompt = it }, modifier = Modifier.testTag("conversation-style-editor-prompt"), label = { Text("会話スタイル・口調（サーバー・共通）") }, minLines = 3, maxLines = 8)
            OutlinedTextField(localPrompt, { localPrompt = it }, modifier = Modifier.testTag("conversation-style-editor-local"), label = { Text("会話スタイルのローカル短縮版（任意）") }, minLines = 2, maxLines = 6)
            TextButton(
                onClick = { showPersona = !showPersona },
                modifier = Modifier.testTag("conversation-style-editor-persona-toggle"),
            ) { Text(if (showPersona) "人格の詳細設定を閉じる" else "人格を別に設定（任意）") }
            if (showPersona) {
                Text("人格は性格・価値観、会話スタイルは口調や長さです。入力した人格は同じプリセットの通常会話に適用します。")
                OutlinedTextField(personaPrompt, { personaPrompt = it },
                    modifier = Modifier.testTag("conversation-style-editor-persona"),
                    label = { Text("人格・性格（サーバー・共通）") }, minLines = 3, maxLines = 8)
                OutlinedTextField(localPersonaPrompt, { localPersonaPrompt = it },
                    modifier = Modifier.testTag("conversation-style-editor-local-persona"),
                    label = { Text("人格のローカル短縮版（任意）") }, minLines = 2, maxLines = 6)
            }
            val preview = initial.copy(prompt = prompt, localPrompt = localPrompt,
                persona = PersonaProfile(personaPrompt, localPersonaPrompt))
            val effective = preview.instruction(true)
            Text("合計：共通 ${preview.instruction(false).length}/4000文字 / ローカル ${effective.length}/480文字・概算 ${NpuConversationBudgetPolicy.estimate(effective)} トークン（共通ガードを除く）", style = MaterialTheme.typography.bodySmall)
            Text("未入力の短縮版は共通版を使います。詳細設定を閉じても入力済み人格は有効です。解除したい場合は人格の両欄を空にしてください。操作権限、記憶設定は変更できません。", style = MaterialTheme.typography.bodySmall)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } },
        confirmButton = { TextButton(modifier = Modifier.testTag("conversation-style-editor-save"), onClick = {
            val preset = initial.copy(name = name.trim(), prompt = prompt.trim(), localPrompt = localPrompt.trim(),
                persona = PersonaProfile(personaPrompt.trim(), localPersonaPrompt.trim()))
            val result = runCatching { ConversationStyleSettings(selected = preset.id, presets = listOf(preset)).validate() }
            if (result.isSuccess) onSave(preset) else error = result.exceptionOrNull()?.message ?: "入力を確認してください。"
        }) { Text("保存") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("キャンセル") } })
}
