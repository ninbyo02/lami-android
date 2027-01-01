package io.github.ninbyo02.lami.ui.screens.settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.branding.LauncherIcon
import io.github.ninbyo02.lami.branding.LauncherIconController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LauncherIconSettingsCard() {
    val context = LocalContext.current
    val controller = remember(context.applicationContext) { LauncherIconController.forContext(context) }
    var selected by remember(controller) { mutableStateOf(runCatching { controller.selected() }.getOrNull()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    Card(modifier = Modifier.fillMaxWidth().testTag("launcher-icon-card")) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text("アプリアイコン", style = MaterialTheme.typography.titleMedium)
            Text(
                "ホーム画面・アプリ一覧・通知欄のロゴを選べます。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(Modifier.selectableGroup()) {
                LauncherIcon.entries.forEach { option ->
                    val official = option == LauncherIcon.OFFICIAL
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .testTag(if (official) "launcher-icon-official" else "launcher-icon-origin")
                            .selectable(
                                selected = selected == option,
                                enabled = !busy,
                                role = Role.RadioButton,
                                onClick = {
                                    if (!busy && (selected != option || error)) {
                                        busy = true
                                        error = false
                                        scope.launch {
                                            try {
                                                selected = withContext(Dispatchers.IO) { controller.select(option) }
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (_: Exception) {
                                                selected = withContext(Dispatchers.IO) {
                                                    runCatching { controller.selected() }.getOrNull()
                                                }
                                                error = true
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    }
                                },
                            ).padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Image(
                            painter = painterResource(if (official) R.drawable.logo else R.drawable.lami_origin_preview),
                            contentDescription = null,
                            modifier = Modifier.size(44.dp),
                        )
                        Column(Modifier.weight(1f)) {
                            Text(if (official) "LAMI（正式ロゴ）" else "LAMI Origin（旧ロゴ）",
                                style = MaterialTheme.typography.bodyMedium)
                            Text(if (official) "黒 × ラベンダー" else "これまでの初代ロゴ",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        RadioButton(selected = selected == option, onClick = null, enabled = !busy)
                    }
                }
            }
            if (error || selected == null) {
                Text("アイコンの反映を確認できませんでした。もう一度選択してください。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            Text(
                "反映に時間がかかる場合や、ホーム画面へ戻る場合があります。既存のショートカットは再追加が必要な場合があります。鳴動中のタイマー通知は次回から反映されます。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
