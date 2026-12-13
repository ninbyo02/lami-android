# Supertonic 3 Light5 GPU検証 — 2026-12-10

**NX733J（SM8750）の実機でもGPUによる高速化を確認した。** 読み込み後の主要処理は、同じLiteRT FP32モデルのCPU実行より3.7〜6.8倍、現行ONNX INT8 CPUより9.7〜15.2倍速かった。3文とも全演算の非CPU実行と元のFP32出力との一致を確認した。

GPU化は進める価値がある。ただし、今回のGPU初期化は約7秒。事前ロードと常駐、可変長入力への対応を設計してから、アプリでの発音開始時間やLLMとの同時実行を評価する。

可変長のFP32 GPU実験版をアプリへ統合した結果は[アプリ統合とLLM NPU同時実行](supertonic-light5-gpu-app.md)を参照。以下は先行する固定サイズのコア測定である。

## NX733Jの実機結果

2026-12-10、NX733J / SM8750 / RAM約16 GB。CPUは6スレッド。denoiserの5段階とvocoderを実行し、ウォームアップ2回後の5回の中央値を比較した。GPUへの転送と、毎段階のCPUへの読み戻し・同期を含む。文の前処理、duration predictor、text encoder、再生開始は計測範囲外。

| 日本語文 | 現行ONNX INT8 CPU | LiteRT FP32 CPU | LiteRT FP32 GPU | 同じLiteRT CPU比 | 現行CPU比 |
|---|---:|---:|---:|---:|---:|
| はい。 | 1,196.42 ms | 456.03 ms | **123.28 ms** | 3.70倍 | 9.70倍 |
| こんにちは。ラミィです。 | 1,743.33 ms | 676.12 ms | **147.74 ms** | 4.58倍 | 11.80倍 |
| エアコンを冷房二十六度にして、風量を自動にしました。 | 3,803.87 ms | 1,712.42 ms | **250.35 ms** | 6.84倍 | 15.19倍 |

元データ: [device-run02/report.json](../artifacts/supertonic-light5-gpu-20261210/device-run02/report.json)。GPU実行にはLiteRT 2.3.0のOpenCLバックエンドを使用した。`LiteRtCompiledModelIsNonCpuFullyAccelerated` は両モデル・3文すべてでtrue。GPUのPCM最大絶対誤差は元のFP32参照に対して `1.04e-4` 以下だった。

GPU初期化（モデル読込・コンパイル・バッファ確保）は2モデル合計で6.87〜7.22秒。初回の推論自体は129〜259 msだった。今回の速度表は、モデルを読み込んだまま使う会話での改善を示している。毎回モデルを初期化する設計は避け、起動時や待機中に準備する。

ADB shellのCPU使用許可は0〜7の全コアであることを確認し、端末全体の性能設定は変更していない。実際のアプリのスレッド優先度や音声再生を含む条件は、統合後の測定対象とする。LLMのNPU処理との同時実行は未検証。

### 出力の確認とINT8参照の扱い

最初の実機試験では、GPU未対応の `BROADCAST_TO` と `GATHER_ND` が含まれてコンパイルに失敗した。値の展開とedge paddingを、連結・スライスで同じ結果になるよう置き換えた。Torchの5段階・入力変更チェック、LiteRT CPU照合をやり直し、両演算が変換後の全6モデルから消えたことを確認して再測定した。最初の失敗は `device-run01/` に保存してある。

現行INT8版は、PC参照との波形一致を通過しなかった。PCはORT 1.31.1、端末は1.27.1で、ホスト内でも1.27.0と1.31.1を変えると波形差が出た。端末INT8の「はい。」はPC INT8との相関が約0.96〜0.97で、最大絶対誤差は約0.32〜0.38だった。この差を一致扱いに変更していない。

INT8の速度計測は明示的な `device-repeatability` モードで実施した。モデル・入力のハッシュを固定し、端末自身の初回出力との再現性を要求したところ、全試行の波形差は0だった。PC参照との不一致は、各試行の `host_int8_parity_passed: false` として残している。GPUとLiteRT CPUのFP32参照判定は、最大絶対誤差0.002、相対L2誤差0.01のまま維持した。

ローカルのfaster-whisper-smallによる認識結果は、3方式とFP32参照で句読点を除いて一致した。

| 文 | 全候補での認識結果 |
|---|---|
| はい。 | はい |
| こんにちは。ラミィです。 | こんにちはラミーです |
| エアコン… | エアコンを冷房26度にして風量を自動にしました。 |

「ラミィ」→「ラミー」は元のFP32参照・現行INT8版にも同じ結果が出ている。これは3文の明瞭性のスクリーニングであり、声質や抑揚の同等性は試聴で確認する。認識・波形記録と試聴用WAV12個は [device-run02-asr/](../artifacts/supertonic-light5-gpu-20261210/device-run02-asr/) に保存した。測定中の音声再生は行っていない。

試聴例: [現行CPUの長文](../artifacts/supertonic-light5-gpu-20261210/device-run02-asr/appliance-onnx_cpu_int8.wav)、[GPUの同じ長文](../artifacts/supertonic-light5-gpu-20261210/device-run02-asr/appliance-litert_gpu_fp32.wav)。

## PCで確認できたこと

ホストはAMD Ryzen 7 9700X / Radeon AI PRO R9700。CPUは6スレッド、生成は5段階、sid=0、speed=1、44.1 kHz。学習済みのLAMI音声を使い、全候補で同じseed=42の初期ノイズを与えた。既存のGPUジョブを継続した状態での予備測定。

CPUフロントエンドから全文のPCMが揃うまでの時間。ウォームアップ2回後、5回の中央値。

| 日本語文 | tokens / latent frames | 現行ONNX INT8 CPU | ONNX FP32 CPU | Torch FP32 GPU | INT8 CPU / GPU |
|---|---:|---:|---:|---:|---:|
| はい。 | 12 / 20 | 198.02 ms | 177.86 ms | 100.75 ms | 1.97倍 |
| こんにちは。ラミィです。 | 22 / 31 | 203.59 ms | 201.71 ms | 102.74 ms | 1.98倍 |
| エアコンを冷房二十六度にして、風量を自動にしました。 | 35 / 83 | 439.54 ms | 449.13 ms | 126.63 ms | 3.47倍 |

この差にはハードウェア、実行エンジン、INT8/FP32の変更が含まれる。計測にはGPU転送と同期を含めた。アプリの読みの補正、リサンプリング、再生開始、スピーカーからの発音開始は別の測定対象。

FP32 GPUのPCMは元のFP32 ONNX出力との照合を3文とも通過した。最大絶対誤差は `1.37e-4` 以下。GPU用グラフの変換・重み読み込みは約2.95秒、Torchで確保したGPUメモリのピークは約430 MiBだった。最初のGPU演算を含む経路では約2.18秒かかっており、読み込み済みの数値と初期化費用を分けて評価する必要がある。

元データ: [host-profile-run02/report.json](../artifacts/supertonic-light5-gpu-20261210/host-profile-run02/report.json)。最初のGPU実行後は他経路も同じプロセスを共有するため、実機では各候補を別プロセスで開始して初回時間も取り直す。

## CPUエンジンの変更による改善

Android用に変換したLiteRTモデルを、同じC++測定プログラムのLinux CPU版でも検証した。こちらの境界は、保存した入力から5段階のdenoisingとvocoderを通したPCMまで。フロントエンドを省いているため、上の表と別に扱う。

| 日本語文 | ONNX INT8 CPU | LiteRT FP32 CPU | 比率 |
|---|---:|---:|---:|
| はい。 | 175.84 ms | 78.05 ms | 2.25倍 |
| こんにちは。ラミィです。 | 189.61 ms | 103.25 ms | 1.84倍 |
| エアコン…風量を自動にしました。 | 412.55 ms | 221.18 ms | 1.87倍 |

同じ6スレッド、ウォームアップ2回、5回の中央値。ORTは1.31.1、LiteRTは2.3.0。両候補とも自分と同じ精度のホスト参照との数値照合を通過した。INT8とFP32の波形差については、試聴と認識精度による品質評価を追加する。

短文ではCPUの実行エンジン変更も有力で、GPUの優位幅は実機で確かめる価値がある。元データ: [native-host-validation-run02/report.json](../artifacts/supertonic-light5-gpu-20261210/native-host-validation-run02/report.json)。

## Android向けに準備したもの

- 3文それぞれのサイズに固定したFP32 LiteRTモデル6個（vector estimator / vocoderの組）。
- 入力、5段階のFP32 latent参照、FP32/INT8のPCM参照、現行INT8モデル、SHA-256一覧。
- arm64向けの独立したC++測定プログラム2個。現行ONNX CPUとLiteRT CPU/GPUを比較する。
- 一致するLiteRT 2.3.0 GPUランタイムと、現在のsherpa-onnx 1.13.6に含まれるORT 1.27.1。
- 実機のモデル名とハッシュを確認し、温度状態、初回時間、各試行、PCMを保存する実行ツール。

モデルは3つの固定サイズを合計して約1.2 GiB、測定ツールとランタイムは約79 MiB。これは検証用の重複配置であり、配布用の最終サイズではない。可変長TTSへの組み込みには、入力サイズの選択、境界のパディング補正、モデルやGPUコンパイル結果のキャッシュを設計する。

GPU測定ではGPUだけを指定し、`LiteRtCompiledModelIsNonCpuFullyAccelerated` で全演算の非CPU実行を要求した。部分的な割り当てやコンパイル失敗もログに保存する。今回の比較では各denoising段階の出力をCPUへ戻し、転送・同期費用を含めた。次にバッファをGPU上で引き継ぐ方式と比較できる。

この測定ツールは無音のファイル出力で動く。LAMIの通常経路への変更はまだ加えていない。

| 保存先 | 内容 |
|---|---|
| `artifacts/supertonic-light5-gpu-20261210/litert-export-gpu-compatible/export.json` | GPU対応演算に変換したモデルのハッシュ、サイズ、数値照合 |
| `artifacts/supertonic-light5-gpu-20261210/android-payload-gpu-compatible/` | 実機入力・モデル・参照値・チェックサム |
| `artifacts/supertonic-light5-gpu-20261210/native-build-gpu-compatible/` | Android/Linux実行ファイル、ランタイム、ビルドの記録 |
| `artifacts/supertonic-light5-gpu-20261210/native-host-diagnostics-check/` | 追加した診断を含むC++ソースのホスト実行検証 |
| `artifacts/supertonic-light5-gpu-20261210/device-run02/` | 実機9条件の速度・出力・温度状態 |
| `artifacts/supertonic-light5-gpu-20261210/device-run02-asr/` | 認識結果、数値指標、試聴用WAV |

## 変換と検証方法

最初の `torch.export` は、ONNX2TorchのSliceが形状制御にNumPyを使うため失敗した。TorchScript経由も形状計算の制約で失敗した。ログと失敗時のJSONを保存している。

最終方式は、固定サイズのShapeと定数から導ける形状計算だけを畳み込み、Slice/Reshape/Pad等の制御値を静的にする。入力データに依存する制御値は変換を拒否する。インストール済みライブラリや元のモデルは編集していない。

変換前後で、5段階の各step、およびlatent・embedding・style・maskを変更した入力を照合した。Torch段階の差は0。LiteRT変換後も3サイズ、両段階とも元のFP32参照を通過した。C++の5段階フィードバックからPCMまでの照合も3文で通過した。判定閾値は最大絶対誤差 `0.002` 以下、相対L2誤差 `0.01` 以下。

| 元データ | SHA-256 |
|---|---|
| 学習済み `voice.bin` | `45caed700f66663368ee21a6ca3f93e98d5d1461a397596004e40930ca9aa159` |
| 学習済みstyle JSON（clear-high / step-0150） | `27bc8ad62115e6f1365d8351c52aefc03ba76e79ee09f237a0e36b0b0e342e73` |
| 元のFP32 vector estimator | `883ac868ea0275ef0e991524dc64f16b3c0376efd7c320af6b53f5b780d7c61c` |
| 元のFP32 vocoder | `085de76dd8e8d5836d6ca66826601f615939218f90e519f70ee8a36ed2a4c4ba` |
| 現行runtime bundle | `a5317c54287f8760a5ea66b1261ae0e680c35975ced82c2217ca264f7d93400f` |

## 再実行

ホストGPU測定は既存のfrozen-model-port環境（Torch 2.13.0 / ROCm 7.1、ONNX Runtime 1.31.1）で実施した。LiteRT変換は既存のgemma4-e2b-qat-npu環境（Torch 2.14.0、LiteRT Torch nightly `0.10.0.dev20260928`）を使用した。

```bash
LIGHT5_ROOT=artifacts/supertonic-light5-gpu-20261210
LIGHT5_PORT=/home/sato/project/lami-supertonic-voice/clone/model-port
LIGHT5_CONVERT=/home/sato/project/gemma4-e2b-qat-npu/venv/bin/python

PYTHONDONTWRITEBYTECODE=1 "$LIGHT5_PORT/.venv/bin/python" \
  scripts/voice/export_supertonic_light5_gpu.py torch \
  --model-port "$LIGHT5_PORT" \
  --fixtures "$LIGHT5_ROOT/host-profile-run02" \
  --output "$LIGHT5_ROOT/torch-export-repro"

PYTHONDONTWRITEBYTECODE=1 "$LIGHT5_CONVERT" \
  scripts/voice/export_supertonic_light5_gpu.py litert \
  --programs "$LIGHT5_ROOT/torch-export-repro" \
  --output "$LIGHT5_ROOT/litert-export-repro"
```

モデルのステージングは `prepare_supertonic_light5_gpu_probe.py stage`、ビルドは同ツールの `build`。全引数とソース・実行ファイルのハッシュは `native-build-gpu-compatible/build.json` に保存した。実機再測定用payloadのINT8ホスト参照は、切り分け用にORT 1.27.0で生成している。

最終ビルドをPCで無音検証する場合:

```bash
python3 scripts/voice/prepare_supertonic_light5_gpu_probe.py host \
  --bundle "$LIGHT5_ROOT/android-payload" \
  --build "$LIGHT5_ROOT/native-build-gpu-compatible" \
  --output "$LIGHT5_ROOT/host-repro"
```

NX733Jの実機再測定（SDK付属ADBの検証用サーバー5041を使用する場合）:

```bash
ADB_SERVER_SOCKET=tcp:127.0.0.1:5041 \
python3 scripts/voice/prepare_supertonic_light5_gpu_probe.py run \
  --serial DEVICE_SERIAL \
  --adb /home/sato/Android/Sdk/platform-tools/adb \
  --bundle "$LIGHT5_ROOT/android-payload-gpu-compatible" \
  --build "$LIGHT5_ROOT/native-build-gpu-compatible" \
  --int8-reference device-repeatability \
  --output "$LIGHT5_ROOT/device-repro"
```

`DEVICE_SERIAL` は接続したNX733Jのserialへ置き換える。各コマンドには新しい出力ディレクトリを指定する。実機用ツールは一時ディレクトリを作り、ハッシュ確認後に3候補を実行し、結果回収後にその一時ディレクトリを削除する。

## 次の採用判断

1. 事前ロード・常駐、コンパイルキャッシュ、可変長のバケット選択と境界補正を実装し、メモリ負荷を測る。
2. LAMIの実際の読み上げに接続し、最初のPCMと発音開始までを測る。
3. GenieXのNPUデコードと重ね、LLMの速度、TTSの途切れ、試聴と認識精度を比較する。
4. 実用上の改善が確認できた端末・入力長で採用する。現時点では、実機のコア処理高速化と3文の数値・認識検証まで完了。

参考: [LiteRT GPU](https://developers.google.com/edge/litert/performance/gpu)、[LiteRTベンチマーク](https://developers.google.com/edge/litert/next/benchmark)、[CompiledModel Python API](https://developers.google.com/edge/litert/next/python)。
