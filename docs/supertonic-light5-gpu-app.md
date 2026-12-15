# Light5 FP32 GPU実験版 — NX733J

2026-12-10。NX733J / SM8750用のデバッグ実験版。音声設定に **Supertonic 3 Light5（GPU実験版）** を追加した。モデルIDは `supertonic3:light5-gpu-fp32`。

2026-12-11の音声供給修正と2026-12-12の最終実機確認は[最新の記録](supertonic-light5-gpu-complete.md)を参照。

修正版でのLLM常駐・各10返答・割り込み2回の結果は[常駐会話の検証記録](supertonic-light5-resident.md)を参照。このページの同時実行試験は、LLMを毎回開き直した初期の記録である。

既存の日本語前処理、UniDic、学習済み声、duration predictor、text encoder、乱数seed、抑揚補正、リサンプルと音声再生を維持し、vector estimatorとvocoderをLiteRT 2.3.0 / OpenCL GPUで実行する。量子化やFP16化は行っていない。両モデルで `LiteRtCompiledModelIsNonCpuFullyAccelerated` を要求する。

選択する場合は、設定の「音声モデル試聴」でGPU実験版を選び、「チャットの読み上げに適用」を押す。ライブ会話の先行再生には「先行読み上げ（試験）」も使う。今回、保存済みの音声モデル選択は変更していない。

## 実装

- vector estimatorはtext 64 / latent 128の共通サイズ。元の有効領域外をmaskで除き、28箇所のedge paddingを補正した。入力が範囲を超える場合はCPUへ戻る。
- vocoderは64 frames、24 framesの左文脈を持つ因果的な窓で実行する。アプリの初回8 frames / 続き32 framesのストリーミングを維持する。
- 対応する生成段階は5・6・7。ホストで3つの文章と各段階、最小・最大形状、短いvocoder末尾を数値検証した。
- GPU専用のネイティブスレッドで非同期に準備し、同じスレッドで実行・破棄する。待機中に準備し、準備未完了・実行失敗・範囲外・メモリ不足ではCPUを使う。
- GPU用バンドル内の元のFP32 ONNXをCPU復帰用に保持する。バンドル自体の検証に失敗した場合は、既存の標準CPUモデルへ戻る。
- GenieXのNPU利用中もGPUを利用する。LLMとTTSがNPUを共有する従来の待ち合わせは、このGPU経路には適用しない。
- `ActivityManager.MemoryInfo.lowMemory` とメモリ通知でGPUを解放する。解放後はセッションを開き直すまでCPUを使う。

FP32のGPUバンドルは724,519,121 bytes（モデル4個・ランタイム2個・manifest・SHA256SUMS）。既存のLight5音声と日本語フロントエンドも必要。FP32 ONNXとGPUモデルを重複して持つため、配布サイズ削減は別途検討する。

## アプリでの数値・動作検証

同一端末のFP32 CPUとGPUを、seed=42、5段階、6 CPUスレッドで比較。数値判定は最大絶対誤差0.002以下。GPU側はストリーミングで取り出した24 kHz PCMを結合し、CPU側の全文生成と比較した。

| 文 | 最初のPCM | 全PCM生成 | 最大絶対誤差 |
|---|---:|---:|---:|
| はい。 | 406 ms | 467 ms | 0.000019 |
| こんにちは。ラミィです。 | 411 ms | 485 ms | 0.000632 |
| 今日は十二月十日、木曜日です。 | 386 ms | 485 ms | 0.000034 |
| 照明を少し暗くして、エアコンを二十六度にしました。 | 405 ms | 567 ms | 0.000132 |
| GPUで読み上げています。 | 391 ms | 454 ms | 0.000059 |

初回準備8,717 ms（うちネイティブGPU準備6,705 ms）。割り込み159 ms。GPU常駐中のアプリPSSは1,468,908 KiB、GPU解放後のCPU読み上げ後は710,041 KiB。この差は厳密なGPUメモリ単体計測ではなく、ランタイム・ドライバー・アロケーターを含むプロセスの前後差。

GPUを解放してからCPUで同じ文を読み上げる試験も合格。既存の日本語・抑揚・PCMコールバック・リサンプルの単体テスト68件も合格した。

この表は最終の統合ビルドでの結果。[検証記録](../artifacts/supertonic-light5-gpu-app-20261210/app-parity-v3/parity.json)。発音開始は最初のPCMとは別に会話経路で測る。

## LLMのNPU同時実行

端末に導入済みの `NVIDIA-Nemotron-3.5-Bolt-E4B-Q4_0.gguf` をGenieX NPUで実行し、実際に生成された日本語の返答を通常のTTSストリームとAudioTrackへ流した。CPU対照・GPU各2回。Light5は6 CPUスレッド、抑揚に応じた5〜7段階。GPUは準備後に常駐させ、両条件とも定型句キャッシュを無効にした。LLMは各回開き直している。

| 指標 | FP32 CPU + LLM NPU | FP32 GPU + LLM NPU |
|---|---:|---:|
| 文を受け取ってから最初のPCMまで（2回の中央値） | 824.61 ms | **630.79 ms** |
| 文のネイティブ生成時間（10文の中央値） | 1,239.5 ms | **570.0 ms** |
| LLMデコード（2回の中央値） | **15.35 tokens/s** | 14.43 tokens/s |
| 再生後のアプリPSS（2回の範囲） | 614,235〜628,066 KiB | 1,406,580〜1,416,267 KiB |

文の生成は2.17倍、最初のPCMまでは23.5%短縮。LLMのデコードは5.95%低下した。別アクセラレータで同時実行しても、メモリ帯域などの競合は残る。2回ずつの予備比較で、長時間・温度別の確定値ではない。前後のAndroid Thermal Statusは0。

GenieXのHTP0選択と `libggml-htp-v79.so` のCDSP上でのロードを記録した。GPUの10文すべてで全演算の非CPU実行が確認でき、CPUへの復帰は0回。各回、最初の2文のGPU denoisingがLLMのデコード区間に重なった（約427〜469 msずつ）。残りの文はLLM完了後もGPUで生成した。

すべて43 PCMチャンク / 352,105 samples / 24 kHz（14.671秒）で全文の再生を完了した。供給不足の推定時間は0。AudioTrackのunderrunは両条件とも各回1回だが、ログ上は最終フレーム352,105を再生した末尾で発生しており、途中の供給不足を示していない。最初のPCMと実際の提示開始は別で、提示開始もAudioTrackの位置から記録した。

質問から発音開始まではCPUが約9.50 / 8.46秒、GPUが約9.31 / 8.90秒。LLMのロード待ちが大きいため、**会話全体の開始が一律に速くなったとは判断できない**。定型句キャッシュを使う現行INT8 CPU版との体感比較も、今回の精度を揃えた比較とは別に必要。

[比較JSON](../artifacts/supertonic-light5-gpu-app-20261210/comparison-v3.json)、[CPU記録](../artifacts/supertonic-light5-gpu-app-20261210/overlap-v3-cpu-fp32/report.json)、[GPU記録](../artifacts/supertonic-light5-gpu-app-20261210/overlap-v3-gpu/report.json)。ログと全文音声も各ディレクトリに保存している。

内蔵スピーカーでも1回実行し、実際に生成された日本語の返答を再生完了した。出力種別2（built-in speaker）、44チャンク / 357,680 samples、フォールバック0。スピーカー用ゲイン0.35。生成中のNPUとGPUの重複も維持した。[スピーカー試験記録](../artifacts/supertonic-light5-gpu-app-20261210/overlap-v3-gpu-speaker/report.json)。

## 音声品質と採用判断

ローカルのfaster-whisper-smallによる認識は、単文5件と会話の全文についてCPUとGPUで同じ結果だった。全PCMは有限値、クリッピング0。単文の最大絶対誤差も0.000632以下を維持した。

ASRは「ラミィ」を「ラミー」、「十二月十日」を「12月2」と認識した。これはCPU参照にも同じ結果が出ており、今回のGPU化による新しい差とは判定していない。認識器の誤りとモデルの読みの問題の切り分け、声質・抑揚の主観評価は別途行う。[ASR記録](../artifacts/supertonic-light5-gpu-app-20261210/asr-app-parity-v3.json)。

**NX733J向けの選択可能な実験版としては有望。標準設定への切り替えはまだ勧めない。** 可変文の生成時間は改善するが、初回準備約9秒、追加PSS約0.7〜1 GB、LLMデコード約6%低下と引き換えになる。次はLLMを常駐させた自然な会話で、入力待ちから発音開始までの短縮が残るかを評価する。FP16化や量子化は今回行っていない。

## ビルドと配置

通常ビルドは既存のSherpaランタイムを使う。GPU実験版はGPU対応ランタイムを明示する。生成したAARはJNIの公開シンボル、DT_NEEDED / SONAME、16 KiB alignmentを維持し、JNI以外のペイロードを変えない。

```bash
LIGHT5_APP=artifacts/supertonic-light5-gpu-app-20261210

PYTHONDONTWRITEBYTECODE=1 python3 scripts/voice/build_supertonic_profile_runtime.py \
  --baseline-source /mnt/cache/lami-supertonic-hybrid-20261111/sherpa-source \
  --baseline-aar /mnt/cache/lami-qwen-bf16-20261114/sherpa-onnx-1.13.6.aar \
  --baseline-inputs "$LIGHT5_APP/native-input-pins.json" \
  --implementation-source "$LIGHT5_APP/baseline-implementation" \
  --qairt-include /home/sato/compose/qairt/workspace/sdk/qairt/2.44.0.260225/include/QNN \
  --npu-warm --gpu-fp32 --output "$LIGHT5_APP/sherpa-gpu5-rebuilt.aar"

android build :app:assembleStandardDebug -- :app:assembleStandardDebugAndroidTest \
  -Plami.voiceAuditionSherpaAar="$LIGHT5_APP/sherpa-gpu5-rebuilt.aar"
```

Sarahの言語自動（`na`）に対応するGPU v6は、上のネイティブビルドに `--auto-language` を加えて作成する。出力を `artifacts/voice-audition/sherpa-onnx-1.13.6-lami-stream-gpu6.aar` に置くとローカルビルドで選ばれる。

GPU用モデルの変換・配置:

```bash
LIGHT5_PORT=/home/sato/project/lami-supertonic-voice/clone/model-port
LIGHT5_CONVERTER=/home/sato/project/gemma4-e2b-qat-npu/venv/bin/python

OMP_NUM_THREADS=2 OPENBLAS_NUM_THREADS=2 "$LIGHT5_PORT/.venv/bin/python" \
  scripts/voice/prepare_supertonic_light5_gpu_bundle.py torch \
  --model-port "$LIGHT5_PORT" \
  --fixtures artifacts/supertonic-light5-gpu-20261210/host-profile-run02 \
  --output "$LIGHT5_APP/programs-rebuilt"

"$LIGHT5_CONVERTER" scripts/voice/export_supertonic_light5_gpu.py litert \
  --programs "$LIGHT5_APP/programs-rebuilt" --output "$LIGHT5_APP/litert-rebuilt"

python3 scripts/voice/prepare_supertonic_light5_gpu_bundle.py package \
  --model-port "$LIGHT5_PORT" --exports "$LIGHT5_APP/litert-rebuilt" \
  --runtime artifacts/supertonic-light5-gpu-20261210/native-build-gpu-compatible/runtime-arm64 \
  --output "$LIGHT5_APP/bundle-rebuilt"

ADB_SERVER_SOCKET=tcp:127.0.0.1:5041 \
python3 scripts/voice/prepare_supertonic_light5_gpu_bundle.py deploy \
  --adb /home/sato/Android/Sdk/platform-tools/adb --serial DEVICE_SERIAL \
  --bundle "$LIGHT5_APP/bundle" --output "$LIGHT5_APP/deployment-rebuilt"
```

変換・ビルド・配置には新しい出力先を使う。アプリ側は今回の変換結果のSHA-256を固定しているので、変換環境や結果を変えた場合は数値・実機検証をやり直してから固定値を更新する。配置ツールはNX733J / SM8750とdebugアプリを確認し、アプリを停止してから一時領域へ転送し、端末側のSHA-256を確認して置き換える。`--dry-run` はローカル検証のみ。

ADBサーバー5041を使ってAndroid CLIでインストールする場合、`ANDROID_ADB_SERVER_PORT=5041 ADB_SERVER_PORT=5041 ADB_SERVER_SOCKET=tcp:127.0.0.1:5041` を指定する。既存のアプリデータは維持する。

## 実機試験の再実行

アプリとAndroidTest APKを同じランタイムでビルド・更新し、GPUバンドルを配置してから実行する。通常の全テスト実行ではこの試験はスキップされる。

```bash
ADB_SERVER_SOCKET=tcp:127.0.0.1:5041 /home/sato/Android/Sdk/platform-tools/adb \
  -s DEVICE_SERIAL shell am instrument -w -r \
  -e supertonicGpuExperiment true \
  -e class io.github.ninbyo02.lami.tts.LamiSupertonicGpuInstrumentedTest#fp32GpuMatchesCpuForVariableJapaneseAndStreamsBeforeCompletion \
  io.github.ninbyo02.lami.test/androidx.test.runner.AndroidJUnitRunner
```

LLM同時実行は `LamiLiveOverlapInstrumentedTest#hardwareGenieXFeedsQwenBeforeCompletion` を使う。今回使った全引数は[GPU条件](../artifacts/supertonic-light5-gpu-app-20261210/overlap-v3-gpu/command.json)と[CPU対照](../artifacts/supertonic-light5-gpu-app-20261210/overlap-v3-cpu-fp32/command.json)に保存した。`liveOverlapSupertonicGpuEnabled=false` は同じFP32 ONNXを使うCPU対照、`liveOverlapSavePcm=true` はテスト用の全文記録、`liveOverlapSpeaker=true` は実際の内蔵スピーカー再生。一般の利用時にテスト記録は作成しない。

実験のログを得るため、テスト中のみ `log.tag=I` と `log.tag.LamiLiveTiming=DEBUG` を指定し、終了時に元の値へ戻した。ログを消去せず、対象アプリのUIDだけを回収した。

## 変更箇所

- [GPUバンドル検証と端末制限](../app/src/main/java/io/github/ninbyo02/lami/tts/LamiSupertonicGpuBundle.kt)
- [Sherpaセッション・事前準備・CPU復帰](../app/src/main/java/io/github/ninbyo02/lami/tts/LamiSupertonicAudition.kt)
- [GPU専用スレッドと推論](../app/src/main/cpp/lami_supertonic_gpu.cpp)、[LiteRT C ABI](../app/src/main/cpp/lami_litert_gpu.h)
- [既存ストリーミングへの接続パッチ](../patches/sherpa-onnx-1.13.6-lami-stream-gpu5.patch)
- [変換・パッケージ・配置](../scripts/voice/prepare_supertonic_light5_gpu_bundle.py)
- [実機照合・割り込み・メモリ解放試験](../app/src/androidTest/java/io/github/ninbyo02/lami/tts/LamiSupertonicGpuInstrumentedTest.kt)

文ごとに固定サイズを使った先行実験は[コア処理のGPU検証](supertonic-light5-gpu.md)を参照。その123〜250 msを、今回の共通サイズによるアプリのPCM時間と混同しない。
