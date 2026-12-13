# NX733J Light5 FP32 GPU版の音声供給修正

## GPU安定版と起動時の準備

対応端末はNX733J / SM8750。対応するSherpa GPUランタイムと検証済みのFP32バンドルを配置したアプリで「Supertonic 3 Light5（GPU安定版）」を選べる。保存済みの選択とモデルを引き継ぐため、モデルIDは `supertonic3:light5-gpu-fp32`、モデルの配置先は `files/local_models/tts_acceleration/supertonic3/light5-gpu-fp32` を使う。新規配置にはLight5のCPUモデル一式も必要。 [ランタイムとモデルの配置手順](supertonic-light5-gpu-app.md#ビルドと配置)

サーバーを選択し、GPU安定版を読み上げに適用している場合、LAMIの起動中に音声モデルを準備する。最初に音声合成を使う通常チャット、またはライブ会話が準備したセッションを引き継ぐ。入力欄を開く処理と音声準備は並行する。GPUが準備中の場合はFP32 CPUを使う。低メモリ時、バックグラウンド移行時、選択を変更したときは、引き継ぎ前の準備を解放する。待機の上限は準備後120秒。

従来のデバッグAPKを利用している端末には、同じ署名のAPKを上書きして導入できる。配布用リリースの組み立てでもGPUランタイムを同梱する必要がある。モデルIDとファイルの照合条件は従来のGPU実験版と共通。

安定版のAPKは音声供給試験で使った `sherpa-gpu5-v3.aar` を指定して組み立てる。

```bash
android build :app:assembleStandardDebug -- \
  -Plami.voiceAuditionSherpaAar=artifacts/supertonic-light5-gpu-app-20261210/sherpa-gpu5-v3.aar
```

### 起動と初回再生の実機測定

NX733Jで各条件を別プロセスで起動し、起動から約12秒後に同じ文章を読み上げた。入力欄が有効になるまでの時間と、文章を渡してからAudioTrackを開始するまでの時間を記録した。サーバーでの文章生成と音声認識の時間は測定の範囲外。先読みありの両条件では起動中に準備した同一セッションの再利用と、初回のFP32 GPU実行をログで照合した。

| 条件 | 起動から入力欄が有効になるまで | 初回の再生開始 | 発話途中の供給不足 |
|---|---:|---:|---:|
| ライブ会話、先読みなし | 1,296ms | 3,111ms | 0回 |
| ライブ会話、先読みあり | 1,141ms | 1,120ms | 0回 |
| 通常チャット、先読みあり | 1,047ms | 1,095ms | 0回 |

最初の先読みなしの試行はフォーカスを失ったため除外し、同条件で再実行した。前面を維持した3件に加え、短い相槌、遅れて届く次文、起動時の割り込み、GPUメモリ解放後のCPU代替など6件も通過した。実機試験では別アプリIDを使用した。 [実機測定の集計](../artifacts/supertonic-light5-gpu-stable-nx733j/verified-device-results.json) · [起動とGPUのログ](../artifacts/supertonic-light5-gpu-stable-nx733j/device-logcat.log)

5文のFP32 CPUとGPUの出力はサンプル数が一致し、正規化したPCMの最大絶対差は0.000633未満だった。全5文で合成完了前に最初のPCMが届いた。 [PCM比較ログ](../artifacts/supertonic-light5-gpu-stable-nx733j/pcm-parity/gpu-pcm-parity.log)

2026-12-11に修正し、2026-12-12に最終実機確認を完了した。**最終版ではGPU・FP32 CPU代替ともに各10返答＋割り込み2回を完走し、発話途中の供給不足は0回だった。** 短句などの境界6項目、ライブ会話の初回CPU代替と準備後のGPU再生も合格した。関連する単体テストは62件合格。

[完了記録](../artifacts/supertonic-light5-gpu-complete-20261211/completion.json)、[最終APK](../artifacts/supertonic-light5-gpu-complete-20261211/apks/final/lami-light5-gpu-nx733j-debug.apk)、[APK・ネイティブのSHA-256と検証結果](../artifacts/supertonic-light5-gpu-complete-20261211/apks/final/receipt.json)。

## 再生開始の変更

GPUモデルの通常会話セッションから、バックエンドの状態に応じた `streamingStartupBufferMs` をプレーヤーへ渡す。

| 状態 | 開始前に確保する実際のPCM |
|---|---:|
| GPU準備完了 | 約1秒分 |
| GPU準備中・解放後・FP32 CPU代替 | 約2.4秒分 |
| 一言だけの返答が正常なEOSに到達 | 短いまま開始 |

固定時間のsleepではなく音声量で判定する。普通の文は初期の生成バーストで条件を満たし、短い相槌は次の文のPCMまで確保する。元の音声サンプルの順序と値を保って結合する。FP32の精度・重み・GPUグラフ・日本語前処理は今回の供給修正で変更していない。

最初のGPUの問題は「はい。」の20,870 frames（約870ms）が、次の音声の到着前に尽きたことだった。GPUの予備PCMを1秒にして解消した。その後、LLM NPUとFP32 CPUを同時実行した対照では、長めの挨拶の後に供給不足が2回残ったため、CPU代替時は2.4秒へ増やした。最終のCPU代替10返答では、この問題も0回となった。

通常チャットとライブ会話の両方に適用し、再生位置の通知がない経路でも働く。ライブ会話のGPUモデル解決も `normalChatPlayback = true` にそろえた。既存INT8 CPUモデルなど、GPUバンドルを使わないモデルの予備バッファ設定は既定値0。

## 最終の常駐会話

NX733J / SM8750。質問の文字起こし確定から、実物のGenieX NPU、Light5、実時間AudioTrackまでを測定した。マイク認識とChatScreen全体のUI操作は含めない。LLMは導入済みのNemotron-3.5-Bolt-E4B Q4_0、Light5は6 CPUスレッド・抑揚に応じた5〜7段階。両条件ともFP32、定型句キャッシュなし。初回モデル準備は別に行った。

| 指標 | FP32 CPU代替 | FP32 GPU |
|---|---:|---:|
| 完了した返答 / 割り込み | 10 / 2 | 10 / 2 |
| 発話途中の供給不足 | **0回** | **0回** |
| 質問確定→発音開始・中央値 | 2,774ms | **2,097ms** |
| 文の送出→最初のPCM・中央値 | 980ms | 546ms |
| 予備PCMを集める待ち・中央値 | 122ms | 91ms |
| 同上・最大 | 2,272ms | 856ms |
| ネイティブ呼び出し / 句・中央値 | 1,226.5ms | 588.5ms |
| LLMデコード・中央値 | 15.95 tokens/s | 14.16 tokens/s |
| アプリPSS・中央値 | 620.4 MiB | 1,403.5 MiB |
| 準備後のLLM再ロード | 0回 | 0回 |
| Thermal Status | 0 | 0 |
| バッテリー温度 | 29〜33°C | 36〜37°C |

この会話条件での発音開始中央値はGPUで約24.4%短縮した。同じ質問群でも実際のLLMの返答は異なり、バックエンドに応じて予備PCM量も異なる。GPUカーネル単体の比較や、他端末・長時間利用の確定値としては扱わない。GPUのdenoiserはウォームアップを含め28回の完全な非CPU実行を記録し、この常駐GPU条件でのCPU復帰は0回だった。

GPUはアプリPSSが約783.1 MiB増え、LLMデコードは約11.2%低下した。PSSは再生後のサンプルでピーク値ではない。最終GPU試験は連続画面の検証を優先し、外部からのアプリ＋LLM合算PSSの逐次採取は省いた。合算メモリの先行測定は[前回の記録](supertonic-light5-resident.md)を参照。

[最終比較JSON](../artifacts/supertonic-light5-gpu-complete-20261211/verified-final-comparison.json)、[CPU代替の全記録](../artifacts/supertonic-light5-gpu-complete-20261211/fp32-cpu-final-foreground-20261212/report.json)、[GPUの全記録](../artifacts/supertonic-light5-gpu-complete-20261211/continuous-final-20261212/gpu/report.json)。

## 割り込み・境界・ライブ会話

| 確認 | 結果 |
|---|---|
| 次の文を1,200ms遅らせた「はい。」 | 供給不足0回 |
| 次の文を1,200ms遅らせた「こんにちは。」 | 供給不足0回 |
| 「はい。」だけでEOS | 再生完了、供給不足0回 |
| 再生位置の通知なしで短い相槌をつなぐ | 供給不足0回 |
| 開始前の待ち中に割り込む | 再生せず出力を2msで解放、後始末4ms |
| GPUメモリ解放後、2.4秒の予備PCMでCPUへ復帰 | 再生完了、供給不足0回 |
| 実際のLiveConversationModelTtsによる初回CPU代替 | 供給不足0回、予備PCM2.4秒 |
| 同じライブ会話インスタンスの準備後GPU再生 | GPU実行を確認、供給不足0回、予備PCM1秒 |

LLM NPUとの会話中の割り込みでは、GPUの音声出力解放が172ms / 43ms、進行中の推論を含む後始末が274ms / 453msだった。CPU代替では音声出力解放169ms / 246ms、後始末610ms / 975ms。両条件とも生成中断後のLLM再ロードは0回。

[境界6項目](../artifacts/supertonic-light5-gpu-complete-20261211/continuous-final-20261212/playback/report.json)、[ライブ会話の初回・準備後](../artifacts/supertonic-light5-gpu-complete-20261211/continuous-final-20261212/live/report.json)。

## 保存PCMと試験条件

保存ファイルのSHA-256、サンプル数、有限値、値域を照合した。最終の完了音声27件と中断時のPCMも確認し、クリッピング0。raw AudioTrackイベントも再生フレーム位置と突き合わせ、**発話途中のイベントは0件**だった。

再生位置を通知しない境界試験のraw underrunは、全118,813 framesを再生した位置で1回増えた。ライブ会話の2回も、全108,597 framesを再生した位置で各1回増えた。これらのEOS計数は記録に残し、発話途中の供給不足と区別する。[PCM・生イベントの監査記録](../artifacts/supertonic-light5-gpu-complete-20261211/verified-audio-audit.json)。

出力はミュートし、PCMを保存した。通常の会話履歴、モデル選択、音声改善データは変更していない。測定時のログ設定は元の `log.tag=S`、`log.tag.LamiLiveTiming` 未設定へ戻した。主観的な声質や全ての読みの合格判定は含めない。先行ASRでは「吐き出す」に誤認が残った。[先行ASR記録](../artifacts/supertonic-light5-gpu-complete-20261211/gpu-r1-asr.json)。

関連単体テスト62件には、GPUの短い相槌、CPUの遅い後続音声、速いバースト、短いEOS、開始前キャンセル、失敗したソースの扱い、PCM全サンプルの保持を含む。[単体テスト記録](../artifacts/supertonic-light5-gpu-complete-20261211/unit-tests-cpu-reserve.json)。

ロック中や前面を失った試行は比較から除外した。残りの最終3区間は同じ検証Activityを保持する方式にし、前面チェックを維持したまま一つのinstrumentation内でGPU・境界・ライブ会話を続けた。表示は1/3→2/3→3/3と進み、全区間の終了時だけ閉じる。[連続画面の合格記録](../artifacts/supertonic-light5-gpu-complete-20261211/continuous-final-20261212/suite-result.json)、[試験APKの記録](../artifacts/supertonic-light5-gpu-complete-20261211/continuous-test-receipt.json)。

## 使用と再ビルド

NX733J向けのdebug APKで、GPU用モデルの配置も必要。音声モデル試聴で「Supertonic 3 Light5（GPU実験版）」を選び、「チャットの読み上げに適用」で使う。モデルIDは `supertonic3:light5-gpu-fp32`。

この作業環境では検証済みGPU v5ランタイムを `artifacts/voice-audition/sherpa-onnx-1.13.6-lami-stream-gpu5.aar` へ配置した。このファイルがあれば通常のローカルビルドで採用する。明示的な `lami.voiceAuditionSherpaAar` 指定は優先される。引数なしの準備タスクを再実行し、採用されたパスとSHA-256が導入APKと同じことを確認した。[ランタイム記録](../artifacts/supertonic-light5-gpu-complete-20261211/runtime.json)。新しいcheckoutでのランタイム作成・モデル配置は[GPU統合の再現手順](supertonic-light5-gpu-app.md)を参照。

```bash
android build :app:assembleStandardDebug -- :app:assembleStandardDebugAndroidTest

python3 scripts/voice/run_light5_resident_conversation.py \
  --adb /home/sato/Android/Sdk/platform-tools/adb --server-port 5041 \
  --serial DEVICE_SERIAL --mode fp32-cpu --output NEW_CPU_RESULT_DIRECTORY

python3 artifacts/supertonic-light5-gpu-complete-20261211/run_continuous_checks.py \
  --serial DEVICE_SERIAL --output NEW_GPU_SUITE_DIRECTORY
```

既存の収集スクリプトの `--playback-probe` と `--live-probe` で個別試験もできる。出力先は新しいディレクトリを指定する。対応を確認したのはNX733J / SM8750のこのFP32構成であり、他機種へ対応範囲を広げる変更は含めない。
