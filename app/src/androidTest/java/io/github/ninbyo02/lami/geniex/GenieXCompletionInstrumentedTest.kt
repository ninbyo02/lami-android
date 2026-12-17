package io.github.ninbyo02.lami.geniex

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import androidx.datastore.preferences.PreferencesProto
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.tts.QwenBenchmarkForeground
import io.github.ninbyo02.lami.ui.text.Segment
import io.github.ninbyo02.lami.ui.text.parseFencedCodeSegments
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Exercises the actual service IPC and native SDK, without altering chat/settings or sending IR. */
class GenieXCompletionInstrumentedTest {
    @Test fun aLongNativeReplyStreamsPast256TokensAndReportsItsActualEnd() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e genieXLongCompletion true", args.getString("genieXLongCompletion") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val route = GenieXRoute(selectedGenieXModel(context), ComputeTarget.NPU)
        val foreground = QwenBenchmarkForeground.launch(context)
        val client = GenieXClient(context)
        val fragments = StringBuilder()
        var firstTokenAt = 0L
        val start = SystemClock.elapsedRealtime()
        try {
            val material = """
                鶴岡の名産品として以下のようなものが挙げられます。
                どんがら汁は、寒鱈の身のブツ切り、内臓、頭などをすべて鍋に入れて味噌で煮込む豪快な料理です。
                平牧三元豚は、三種類の優れた純粋種を配合し、三元交配によって生まれた平田牧場オリジナルのブランド豚です。甘みがあり濃厚な味わいが特徴です。
                山形のサクランボは、佐藤錦、ナポレオン、南陽など品種が豊富です。
                鶴岡市は、出羽三山、サムライゆかりのシルク、北前船寄港地という三つの日本遺産を有する城下町であり、在来作物が多く、幅広い種類のお土産があります。
                また、つや姫、はえぬき、雪若丸などの米でも知られています。櫛引地域では、サクランボのほか、桃、メロン、大粒ぶどう、日本梨、洋梨、柿、りんごなどの果物が作られています。
                だだちゃ豆は、香りと甘みのある枝豆で、夏の味覚として親しまれています。生産地や収穫時期によって味わいも異なり、ゆでてそのまま楽しむほか、さまざまな料理にも使われています。
                日本海に面した地域では新鮮な魚介も親しまれています。旅行の時期に合わせて旬の料理や果物を選ぶと、地域の食文化をより深く楽しむことができます。
                以上が鶴岡の名産の紹介です。
            """.trimIndent()
            val reply = client.generateReplyTraced(route, listOf(GenieXTurn("user",
                "以下の文章を最初から最後まで、改行も含めて省略せずにそのまま出力してください。説明や引用符を加えず、最後の『以上が鶴岡の名産の紹介です。』まで出力してください。\n\n$material")), {}, {
                if (firstTokenAt == 0L) firstTokenAt = SystemClock.elapsedRealtime()
                fragments.append(it)
            })
            val result = JSONObject().put("answer", reply.text)
                .put("finish_reason", reply.completion?.finishReason ?: JSONObject.NULL)
                .put("output_tokens", reply.completion?.outputTokens ?: JSONObject.NULL)
                .put("input_tokens", reply.completion?.inputTokens ?: JSONObject.NULL)
                .put("first_token_ms", firstTokenAt - start)
                .put("total_ms", SystemClock.elapsedRealtime() - start)
                .put("streamed_text_matches", fragments.toString().trim() == reply.text)
            File(context.getExternalFilesDir(null), "geniex-long-completion.json").writeText(result.toString(2))
            assertEquals(reply.text, fragments.toString().trim())
            assertTrue("The real generation must cross the old 256-token ceiling", (reply.completion?.outputTokens ?: 0) > 256)
            assertEquals("stop", reply.completion?.finishReason)
            assertTrue(reply.text.endsWith("以上が鶴岡の名産の紹介です。"))
            assertTrue(firstTokenAt in (start + 1) until SystemClock.elapsedRealtime())
            instrumentation.sendStatus(0, Bundle().apply {
                putString("geniex_long_completion", result.apply { remove("answer") }.toString())
            })
        } finally {
            foreground.close()
        }
    }

    @Test fun nemotronChatStreamsACompleteBreakoutHtmlFile() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e genieXBreakout true", args.getString("genieXBreakout") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val model = if (args.getString("genieXStagedBolt") == "true") {
            val staged = context.filesDir.resolve("local_models/geniex/${GenieXModelPair.BOLT.modelSha256}.gguf")
            check(staged.isFile) { "Stage the Nemotron Bolt GGUF in the isolated app's model directory" }
            GenieXModel("NVIDIA-Nemotron-3.5-Bolt-E4B-Q4_0.gguf", staged.path, canRequestNpu = true)
        } else {
            selectedGenieXModel(context)
        }
        assertTrue(
            "Select a Nemotron GGUF before running the test",
            model.displayName.contains("Nemotron", ignoreCase = true) ||
                model.modelFile.nameWithoutExtension == GenieXModelPair.BOLT.modelSha256,
        )
        val compute = args.getString("genieXCompute", "npu")
        val route = GenieXRoute(model, ComputeTarget.entries.single { it.value.equals(compute, ignoreCase = true) })
        val prompt = """
            スマホとPCで遊べるブロック崩しを作ってください。HTML・CSS・JavaScriptを
            外部依存なしのindex.html 1ファイルに収めてください。Canvasで描画し、
            キーボードと画面タッチでパドル操作、ブロックの判定、得点、残機、
            全ブロックを壊すとクリア、残機が尽きるとゲームオーバーにしてください。
            開始・一時停止・再開用の画面ボタンと、クリア後も失敗後も使える
            リスタートボタンを付けてください。alertは使わないでください。
            閉じタグまで含め、HTMLだけを出力してください。
        """.trimIndent().replace("\n", "")
        val streamed = StringBuilder()
        val reply = GenieXClient(context).generateChatReplyTraced(
            route, listOf(GenieXTurn("user", prompt)), onRequestSubmitted = {},
            onToken = { streamed.append(it) },
        )
        val evidenceDir = context.getExternalFilesDir(null)
        File(evidenceDir, "geniex-nemotron-breakout.json").writeText(
            JSONObject().put("answer", reply.text)
                .put("finish_reason", reply.completion?.finishReason ?: JSONObject.NULL)
                .put("input_tokens", reply.completion?.inputTokens ?: JSONObject.NULL)
                .put("output_tokens", reply.completion?.outputTokens ?: JSONObject.NULL)
                .put("compute", reply.compute?.value ?: JSONObject.NULL)
                .put("streamed_text_matches", streamed.toString().trim() == reply.text)
                .toString(2),
        )
        assertEquals(streamed.toString().trim(), reply.text)
        assertEquals("stop", reply.completion?.finishReason)
        val html = parseFencedCodeSegments(reply.text).filterIsInstance<Segment.Code>()
            .single { it.lang.equals("html", ignoreCase = true) && it.isClosed }.code
        assertTrue(html.contains("<canvas", ignoreCase = true))
        assertTrue(html.contains("</script>", ignoreCase = true))
        assertTrue(html.trimEnd().endsWith("</html>", ignoreCase = true))
        File(evidenceDir, "geniex-nemotron-breakout.html").writeText(html)
    }

    private fun selectedGenieXModel(context: Context): GenieXModel {
        val stored = context.filesDir.resolve("datastore/ollama_settings.preferences_pb").inputStream()
            .use { PreferencesProto.PreferenceMap.parseFrom(it) }
        val path = stored.getPreferencesOrThrow("geniex_selected_model_path").string
        return GenieXModel.fromJson(JSONObject(stored.getPreferencesOrThrow("geniex_models").string).getJSONObject(path))
    }
}
