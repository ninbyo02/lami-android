# NX733JのGenieX GPUテキスト会話

NX733J（SM8750）で、取り込み済みのNemotron 3.5 Bolt E4BをGPUに指定したときの安定版候補。対象GGUFは取り込み時のSHA-256が `576045a32183bd9945ecf4b7b007592da8eaa9f277beb7de566101571b1b6628` のもの。音声会話では、マイクの文字起こしをテキストとして渡す経路が対象になる。

通常のローカル推論設定でGPUとBoltを選び、テキストチャットを開くとモデルを準備する。連続応答では文脈をリセットして重みを再利用し、必要な会話履歴は各リクエストから組み直す。生成の停止後に続けて送信した場合は、先のネイティブ処理が止まってから次の応答を始める。モデルは待機が40秒続いたとき、チャットの保持を解除したとき、またはメモリ解放の通知を受けたときに解放する。

GPUでの実行に失敗した時点で応答をまだ表示していなければ、NPUで一度だけ再試行する。NPUを使用できない場合はCPUを選ぶ。応答中の障害ではエラーを返し、次のリクエストで新しい推論セッションを開ける。応答の推論元には実際に使用した処理先を表示する。

候補は現在の4層OpenCL配置とGenieX 0.10.0を使用する。公式v0.12.2への適用確認では、CPUのファイルマッピング修正は適用できた。mmproj向け3件は修正箇所やファイル構成が変わっており、移植と画像・音声入力の確認が必要。 [GenieX v0.12.2](https://github.com/qualcomm/GenieX/releases/tag/v0.12.2) · [パッチの照合結果](../artifacts/geniex-gpu-stable-nx733j/sdk-upstream-patch-check.json)

## 実機での常駐と復旧

実際のGenieXサービスで18のチェックを完了した。常駐した重みを再利用した短いテキスト応答6件は、最初のトークンが中央値579msで届いた。中断直後の再送3件でも重みを再利用し、最初のトークンは571〜719msだった。

Androidのメモリ解放通知を送ると待機中のモデルが解放され、次のリクエストは約12.1秒でGPUから生成を再開した。応答前に推論プロセスを意図的に終了させた場合はNPUへの1回の再試行で完了した。応答を送り始めてから終了させた場合はその応答を再試行せず、次のリクエストではGPUが約12.5秒で再起動した。 [試験結果](../artifacts/geniex-gpu-stable-nx733j/device-stability-final/service-summary.json) · [試験コード](../app/src/androidTest/java/io/github/ninbyo02/lami/geniex/GenieXGpuTextInstrumentedTest.kt)

アプリと対象の端末試験APKをビルドし、関連単体テスト46件が合格した。全端末試験をまとめたビルドは別のリモコン試験で `onLast` が未解決のため、実機では対象を絞った試験APKを使った。 [APK](../artifacts/geniex-gpu-stable-nx733j/lami-geniex-gpu-nx733j-debug.apk) · [APK照合](../artifacts/geniex-gpu-stable-nx733j/apk-receipt.json) · [単体テスト結果](../artifacts/geniex-gpu-stable-nx733j/selected-unit-tests.json)

## GPUに配置する層数

同じ固定質問を各3回、ウォームアップ後に生成した。中央値。OpenCLに載せた重みの容量と層数はネイティブログで照合した。測定は4→8→12→16層の順で、電池温度は32〜34℃。モデル全体のピークRAMは測っていない。

| GPUに置く層数 | 最初のトークン | 生成速度 | 生成完了 | OpenCLの重み |
|---:|---:|---:|---:|---:|
| 4 | 1,336ms | 12.89 tok/s | 4,515ms | 687 MiB |
| 8 | 1,242ms | 13.10 tok/s | 4,372ms | 898 MiB |
| 12 | 1,466ms | 11.91 tok/s | 4,908ms | 1,100 MiB |
| 16 | 1,354ms | 12.09 tok/s | 4,749ms | 1,309 MiB |

この質問では8層が最速で、4層よりデコードで約1.6％、生成完了で約0.14秒速かった。候補には、チャットでの常駐と障害復旧まで確認した4層を採用する。 [層数と配置の計測記録](../artifacts/geniex-gpu-stable-nx733j/layer-sweep/verified-layers.json)

## Light5を使った会話

同じ5問に、それぞれ常駐状態のLLMで回答し、文ができた順に実時間のAudioTrackで再生した。構成によって生成文と長さに違いがあった。表の時間は初期準備とマイク認識を除いた各5返答の中央値で、供給不足は合計回数。

| 構成 | 最初のLLMトークン | 発話開始 | LLM生成完了 | 再生完了 | 発話途中の供給不足 |
|---|---:|---:|---:|---:|---:|
| LLM NPU ＋ Light5 GPU | 396ms | **1,995ms** | 2,106ms | 9,679ms | **0回** |
| LLM GPU4層 ＋ Light5 NPU | 5,779ms | 8,074ms | 9,815ms | 16,764ms | 1回 |

Light5の合成要求から最初のPCMが届くまでの中央値は、GPU版570ms、NPU版584msだった。この試行の発話開始の差は、主にLLM側の待ち時間に表れた。GPU版LLMで最初のトークンが届くまでの時間は、初回2.72秒、5回目9.56秒だった。GPU版LLM＋Light5 NPUで起きた1回の供給不足は、全135,360 framesのうち28,560 framesを再生した時点で、短い挨拶と次の文の間だった。

両構成とも5返答を完走し、音声ファイルのサンプル数・有限値・SHA-256を照合した。Light5のGPU/NPUデノイザーはそれぞれウォームアップを含め12回の実行をログで確認した。実験中の電池温度は35〜36℃、Androidの熱状態は全て0。会話の応答開始を重視する設定にはLLM NPU＋Light5 GPUを推奨する。 [比較の全計測](../artifacts/geniex-gpu-stable-nx733j/conversation-comparison.json)

検証後、端末に導入されているアプリと試験APKのSHA-256を照合し、ログ設定の復元を確認した。 [完了記録](../artifacts/geniex-gpu-stable-nx733j/completion.json)

## 試験コマンド

JDK 21で通常のデバッグAPKと試験APKを用意する。

```bash
android build :app:assembleStandardDebug -- :app:assembleStandardDebugAndroidTest
```

端末で候補APKと試験APKを導入した状態で、次の手順を使う。`DEVICE_SERIAL`は `adb devices` に表示されるNX733Jの識別子に置き換える。`adb` は使用中のサーバーポートに合わせる。

```bash
adb -s DEVICE_SERIAL shell setprop log.tag.LamiLiveTiming DEBUG
adb -s DEVICE_SERIAL shell am instrument -w -r \
  -e genieXGpuText true \
  -e class io.github.ninbyo02.lami.geniex.GenieXGpuTextInstrumentedTest \
  io.github.ninbyo02.lami.test/androidx.test.runner.AndroidJUnitRunner
# log.tag.LamiLiveTiming は試験前に記録した値に戻す。

python3 scripts/voice/prepare_gguf_backend_probe.py \
  --output artifacts/geniex-gpu-stable-nx733j/layer-probe
python3 scripts/voice/run_gguf_backend_matrix.py \
  --serial DEVICE_SERIAL --modes gpu --gpu-layers 4 --repeats 3 \
  --library artifacts/geniex-gpu-stable-nx733j/layer-probe/liblami_backend_probe.so \
  --output NEW_GPU_4_LAYER_RESULTS

python3 scripts/voice/run_light5_resident_conversation.py \
  --serial DEVICE_SERIAL --llm npu --mode gpu --turns 5 --no-interruptions \
  --output NEW_LLM_NPU_TTS_GPU_RESULTS
python3 scripts/voice/run_light5_resident_conversation.py \
  --serial DEVICE_SERIAL --llm gpu --mode npu --turns 5 --no-interruptions \
  --output NEW_LLM_GPU_TTS_NPU_RESULTS
```

層数を変える場合は各条件で別の出力先を使う。層数比較は固定質問を使ったllama.cppコアの測定で、アプリでの再利用と復旧は実際のGenieXサービスを使う試験で確認する。音声比較は文字起こしが確定したところから実時間のAudioTrackまでを測る。
