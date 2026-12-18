package io.github.ninbyo02.lami.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.models.ModelCandidate
import io.github.ninbyo02.lami.models.ModelCenterCatalog
import io.github.ninbyo02.lami.models.ModelCenterDevice
import io.github.ninbyo02.lami.models.ModelCenterRecommendation
import io.github.ninbyo02.lami.models.ModelSetupMode

@Composable
internal fun ModelCenterSetupDialog(
    snapshot: Pair<ModelCenterDevice, Map<String, Long>>?,
    onClose: () -> Unit,
    onServer: () -> Unit,
    onCandidate: (ModelCandidate) -> Unit,
) {
    var mode by rememberSaveable { mutableStateOf(ModelSetupMode.SERVER) }
    val candidate = snapshot?.let { (device, present) ->
        ModelCenterRecommendation.choose(device, mode, ModelCenterCatalog.packages, present)
    }
    val options = listOf(
        ModelSetupMode.SERVER to "PC・サーバー推論（モデル取得不要）",
        ModelSetupMode.LOCAL_TEXT to "端末内でテキスト会話",
        ModelSetupMode.LOCAL_MEDIA to "端末内で画像・対応音声入力",
        ModelSetupMode.MANUAL to "手動でモデルを選ぶ",
    )
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("モデルのかんたんセットアップ") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("利用方法を選んでください。選択しただけではダウンロードも設定変更も行いません。")
                Column(Modifier.selectableGroup()) {
                    options.forEach { (option, label) ->
                        Row(Modifier.fillMaxWidth().selectable(selected = mode == option,
                            onClick = { mode = option }, role = Role.RadioButton),
                            verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = mode == option, onClick = null)
                            Text(label)
                        }
                    }
                }
                if (mode == ModelSetupMode.LOCAL_TEXT || mode == ModelSetupMode.LOCAL_MEDIA) {
                    if (snapshot == null) Text("端末のランタイムと容量を確認中…")
                    else if (candidate == null) Text("現在の端末・空き容量に対して推奨できる検証候補がありません。サーバー推論または手動選択を検討してください。")
                    else {
                        Text("取得候補：${candidate.model.title}")
                        Text("追加取得量（概算）：${formatModelCenterSize(candidate.additionalBytes)}")
                        if (candidate.lowAvailableRam) Text("現在の空きRAMは少なめです。実行速度・安定性は端末で確認が必要です。")
                    }
                }
                Text("音声認識・読み上げはAndroid標準機能を利用できます。追加の音声モデルや補助モデルは別途管理できます。",
                    style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            Button(enabled = mode == ModelSetupMode.SERVER || mode == ModelSetupMode.MANUAL || candidate != null,
                onClick = {
                    when (mode) {
                        ModelSetupMode.SERVER -> onServer()
                        ModelSetupMode.MANUAL -> onClose()
                        ModelSetupMode.LOCAL_TEXT, ModelSetupMode.LOCAL_MEDIA -> candidate?.let(onCandidate)
                    }
                }) { Text(if (candidate != null) "容量・利用条件の確認へ" else "次へ") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("後で") } },
    )
}
