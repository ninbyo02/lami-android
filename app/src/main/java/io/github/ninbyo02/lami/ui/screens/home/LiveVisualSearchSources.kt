package io.github.ninbyo02.lami.ui.screens.home

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import io.github.ninbyo02.lami.skills.web.WebSearchBodyStatus
import io.github.ninbyo02.lami.skills.web.WebSearchSource
import io.github.ninbyo02.lami.skills.web.publicWebSearchUrl

@Composable
internal fun LiveVisualSearchSources(sources: List<WebSearchSource>) {
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth().testTag("live-visual-search-sources")) {
        Text("参考リンク", style = MaterialTheme.typography.labelMedium)
        sources.take(3).forEachIndexed { index, source ->
            TextButton(
                onClick = {
                    publicWebSearchUrl(source.hit.url)?.let { url ->
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url.toString()))) }
                    }
                },
                modifier = Modifier.fillMaxWidth().testTag("live-visual-search-source-$index"),
            ) {
                val status = if (source.bodyStatus == WebSearchBodyStatus.READ) "" else "（検索結果のみ）"
                Text("${index + 1}. ${source.hit.title}$status", maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}
