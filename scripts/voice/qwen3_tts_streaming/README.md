# Qwen3-TTS 逐次音声出力とローカル LLM 同時実行（PC）

ローカル LLM の逐次テキストを文に分け、Qwen3-TTS の音声コード生成と状態付き波形デコードを並行実行する検証パッケージです。24 kHz・モノラルの float32 PCM を、文全体の音声コード EOS より前からコールバックへ渡せます。ベンチマークは実際の新規 LLM 生成、有限キュー、再生時計に沿った PCM 消費を接続し、遅延・待ち時間・バッファ枯渇を記録します。

既定は **Q4 Code Predictor + full16 コードブック**です。K8 は実験用です。実際の LLM 出力に含まれる「必要なものを忘れずに持参してください。」が K8 では 128 フレーム以内に EOS へ到達せず、従来のオフライン実装でも再現しました。入力を除外したり、EOS を強制したりして成功扱いにはしません。詳細は [core/README.md](core/README.md) と検証ルートの `core/eos-probes/summary.json` を参照してください。

PC高速版を追加しました。同一5文の単独RTFは約0.756、最終設定でGPU/CPU各3回とCPU長文約121秒をバッファ不足0回で完走しました。モデル読み込み後の再生開始はGPU約1秒、CPU共有約3.5秒です。条件と制限は [新しい検証報告](../../../docs/qwen3-tts-realtime-validation.md)、以前の結果は [旧報告](../../../docs/qwen3-tts-streaming-validation.md) を参照してください。

## PC高速版の実行
Native Talkerは明示指定で有効になります。Q4/full16・eager decoderを使う最終GPU設定です。出力先は未使用のパスを指定してください。

```sh
cd /home/sato/project/lami-android/scripts/voice/qwen3_tts_streaming
OPENBLAS_NUM_THREADS=1 OMP_WAIT_POLICY=PASSIVE GOMP_SPINCOUNT=0 /home/sato/.local/share/lami-executorch-1.4/bin/python bench/run_benchmark.py --library /mnt/cache/lami-tts-stream-20261116/native/host/liblami_cp_host.so --talker-library /mnt/cache/lami-qwen-stream-opt-20261116/native/host/liblami_talker_host.so --talker-middle-model /mnt/cache/lami-qwen-stream-opt-20261116/profile/graph/stateless-28-int4-cache128-et14.pte --first-decoder-batch-frames 8 --decoder-batch-frames 8 --phrase-min-chars 6 --phrase-target-chars 12 --phrase-max-chars 40 --startup-ms 640 --pcm-capacity-ms 2000 --llm-num-gpu -1 --llm-threads 2 --rounds 3 --pulse-process --output-dir /mnt/cache/lami-qwen-stream-opt-20261116/results/manual-optimized-gpu
```

CPU共有条件は --llm-num-gpu 0 --llm-threads 1 --startup-ms 1280 に置き換え、別の出力先にします。長文は --fixture llm/fixture-long8.json --max-tokens 512 --rounds 1 --skip-replay を追加します。Native Talkerがない場合は旧Python経路になります。--packed-decoderは追加メモリーを使う任意の実験です。初回モデル読み込みとウォームアップは上記の応答時間に含めません。

文分割targetは目標文字数そのものではなく、読点・空白を分割候補と認め始める位置です。文字の削除・整形はしません。長文上限では語の途中で分かれることがあり、EOS失敗は隠さず例外にします。生成済みPCMを勝手に再生成して重複再生しません。

新しいPCネイティブ実装の依存は [native_talker/README.md](native_talker/README.md) を参照してください。Android ARM64への移植結果ではありません。以降の初回2フレームの実行例は旧比較設定です。

## 構成

| ディレクトリー | 役割 |
| --- | --- |
| `core/` | Talker・CP・重みを一度読み込み、文ごとに状態を初期化する TTS セッションと有限コードキュー |
| `decoder/` | 畳み込み履歴・重なり・Transformer KV を保持する逐次波形デコーダー |
| `llm/` | 既存 Ollama の HTTP ストリーム、損失のない文分割、モデル情報、固定プロンプト |
| `bench/` | LLM→TTS→PCM 再生時計の統合、任意の PulseAudio/PipeWire null sink、イベント照合 |

主リポジトリーへ反映済みの配置先は `scripts/voice/qwen3_tts_streaming/`、隔離した検証・証跡のルートは `/mnt/cache/lami-tts-stream-20261116/` です。モデル、量子化キャッシュ、ネイティブ共有ライブラリー、生成した音声、測定結果はソースパッケージに同梱しません。

## この PC で使用する外部ファイル

`TtsConfig` は今回の PC の既存ファイルを参照します。別の PC ではこれらを用意し、パスを指定し直す必要があります。モデルを自動取得する処理はありません。

| 用途 | 既存パス |
| --- | --- |
| Python 環境 | `/home/sato/.local/share/lami-executorch-1.4/bin/python` |
| Talker・フロントエンド・埋め込みの prepared bundle | `/home/sato/project/lami-android-voice-dataset/releases/prepared-hai-android-v1` |
| 元の full16 波形デコーダーを含む checkpoint | `/home/sato/project/lami-android-voice-dataset/releases/lami-cute-0.6b-partial-v1-rc1/model` |
| Code Predictor の PTE | `/mnt/cache/lami-qwen-bf16-20261114/cp-bf16-storage-fp32.pte` |
| Q4 重みキャッシュ | `/mnt/cache/lami-cp-dot-20261116/q4-weight-cache` |
| 今回の native head 対応共有ライブラリー | `/mnt/cache/lami-tts-stream-20261116/native/host/liblami_cp_host.so` |

ライブラリーには `lami_cp_score_head` のエクスポートが必要です。直接 API を使う場合も上の新しいパスと `head_backend="native"` を明示してください。`TtsConfig()` 単独の旧ライブラリーパスと NumPy head の既定値は、今回の統合ベンチマークの設定とは異なります。ネイティブ側のビルド手順・数値一致検査は検証ルートの `native/README.md` にあります。

依存関係の実測メタデータは [environment-dependencies.json](environment-dependencies.json) に保存しています。Python 3.12.3、NumPy 2.5.3、Torch 2.14.0、ExecuTorch 1.4.0、Transformers 4.57.3、Qwen-TTS 0.1.1 の既存環境です。これはパッケージのメタデータを読み取った記録であり、新規環境を再構築するための完全な lockfile ではありません。

LLM は既存の `http://127.0.0.1:11434` にある Ollama 0.34.0 と、インストール済み `gemma3:4b` を使います。モデルの digest は [llm/README.md](llm/README.md) にあります。サービスの起動・停止・設定変更・モデルのダウンロードは行いません。ベンチマークは `keep_alive=120s` を要求し、共有サービス全体をアンロードしません。スマートフォンで選択中の LLM と同じモデルだとは確認されていません。

## 実行例

反映済みパッケージのディレクトリーで実行する例です。隔離ソースを使う場合は最初の `cd` を `/mnt/cache/lami-tts-stream-20261116` に変更します。出力先にはまだ存在しないディレクトリーを指定してください。

```sh
cd /home/sato/project/lami-android/scripts/voice/qwen3_tts_streaming
OMP_WAIT_POLICY=PASSIVE GOMP_SPINCOUNT=0 OPENBLAS_NUM_THREADS=1 \
  /home/sato/.local/share/lami-executorch-1.4/bin/python bench/run_benchmark.py \
  --library /mnt/cache/lami-tts-stream-20261116/native/host/liblami_cp_host.so \
  --output-dir /mnt/cache/lami-tts-stream-20261116/results/manual-full16-gpu \
  --model gemma3:4b --codebooks 16 --rounds 3 \
  --first-decoder-batch-frames 2 --decoder-batch-frames 8 \
  --startup-ms 480 --pcm-capacity-ms 2000 \
  --llm-num-gpu -1 --llm-threads 2 --max-tokens 256 --pulse-process
```

OpenMP の待機を受動的にし、OpenBLAS を 1 スレッドに固定した条件です。実行中に Torch/ExecuTorch のプロセス共通スレッドプールを変更しないでください。TTS コンストラクターがモデル読み込み時に設定します。

CPU で LLM と TTS が資源を共有する別条件では、上のコマンドの出力先を別名にし、`--llm-num-gpu 0 --llm-threads 2` に置き換えます。同じプロンプト・seed 0・temperature 0・最大 256 トークンを維持します。人工的な送信待ちは入れません。実際の offload 情報と生成の重なりを記録し、LLM が最初の PCM より前に終わった場合は再生中の競合を検証したとは扱いません。

`--pulse-process` は音声送出を独立した子プロセスで行います。比較用の `--pulse-null` は同一プロセス内のスレッドです。両方の同時指定はできません。これらを指定すると `pactl` / `pacat` を使い、この処理専用の null sink に生成 PCM を送ります。この PC の接続先は `unix:/run/user/1000/pulse/native` です。専用 sink のみを作成・削除し、既定の出力先は変更しません。通常の実行も null sink もスピーカーを鳴らす試験ではありません。

## 設定と結果の読み方

統合ランナーは full16、native head、初回 2 フレーム・以後 8 フレームの波形バッチを使います。1 フレームは 1,920 サンプル（80 ms）です。直接 API の波形バッチ既定値は初回・以後とも 2 フレームです。文ごとの生成上限は 128 フレームで、上限到達は `TtsGenerationLimit` として失敗します。すでに渡された不完全な音声を成功した文として報告しません。

文分割は `sentence_first_v2`、最小 6・目標 24・最大 40 文字です。完全文を優先し、短い読点句はすぐ分割しません。文字・改行・位置を保持し、末尾を一度だけ送出します。40 文字の強制分割は単語の途中になる場合があり、理由を記録します。LLM 受信側の inbox は 32 文、TTS 待ちキューは既定 2 文、コードキューは 4 バッチ、PCM 再生バッファは既定 2 秒です。各キューの待ち時間を分けて記録します。

ランナーは TTS 読み込みと TTS ウォームアップ、LLM ウォームアップを記録した後、LLM 単独生成、実際の LLM＋TTS 同時実行、最初の同時実行と同じ文・到着時刻を使った TTS 単独再生を行います。最後の条件には LLM 計算がありません。同時実行は保存ログの再生ではなく新しい LLM 推論です。`--skip-replay` を指定すると最後の対照条件を省略します。

- `run-manifest.json`: 引数、文分割ポリシー、ソースハッシュ、環境変数、モデル読み込み時間。
- `tts-warmup.json` / `llm-warmup.json` / `llm-alone.json`: ウォームアップと LLM 単独条件。
- 各ケースの `report.json` / `events.jsonl`: 文字到着、文の準備、キュー待ち、TTS、PCM、再生の時刻と状態。
- `speech.wav` / `speech.f32`: 生成音声。無音切れの証明や聴感評価を代替するものではありません。
- `event-verification.json` / `failure.json`: イベント照合や失敗の記録。EOS 未到達、LLM の長さ上限終了、空出力、予期しない思考出力は成功扱いにしません。

初回 PCM の準備、コールバックへの受け渡し、再生バッファの開始、実際の音響開始は別の時点です。主な underrun 指標は、実際の PCM 到着時刻から計算するソフトウェア再生バッファの枯渇です。null sink のコールバックは音声サーバーでの検証になりますが、スピーカー・Bluetooth・Android AudioTrack の検証ではありません。モデルの読み込みとウォームアップは測定ケースから分離します。

LLM の受信時刻はサーバー内部のトークン計算時刻ではありません。受信キューが満杯になった場合は、その待ち時間と時刻への影響を報告します。バックエンドの `eval_duration` も別途保存します。実際の生成区間を比較し、LLM と TTS が同じ期間に動作していたかを確認します。並行した各処理の時間を単純に加算して全体時間にはしません。バッファ量を変えた机上の再計算は、変更後の実行を測った結果とは区別します。

## Android 側との関係

Android には別の full16 経路で、早期 PCM と最大 32 文の逐次投入を統合しています。`BuildConfig.DEBUG` と `LamiQwenEarlyPcm` ログタグの DEBUG 設定を両方満たすときだけ有効です。既定のアプリ動作は維持します。PC の40文字分割やK8をアプリへ移植したものではありません。PCの状態付きPythonデコーダーをAndroid用PTE/JNIへ書き出した結果でもありません。

検証ルートの `android/README.md` に差分・ビルド・33 件の JVM テスト・統合記録があります。実際の Kotlin コンパイルとテストは成功していますが、今回の作業は PC までで、端末転送・インストール・実行・音質確認は行っていません。Nubia Z70S Ultra での遅延、音切れ、発熱、電力、android-tts との速度差は、この PC パッケージの結果だけでは確定できません。
