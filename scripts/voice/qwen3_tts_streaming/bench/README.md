# LLM → Qwen3-TTS 逐次 PCM 出力の PC 検証

実際の Ollama 応答を文単位で Qwen3-TTS に渡し、生成された 24 kHz PCM の到着時刻から再生バッファ不足を測定します。Android 実機、AudioTrack、スピーカーからの音響測定は含みません。

## 実行

この PC の既存モデルと Python 環境を使用します。出力先は毎回新しいディレクトリにしてください。

```bash
cd /mnt/cache/lami-tts-stream-20261116
OPENBLAS_NUM_THREADS=1 OMP_WAIT_POLICY=PASSIVE GOMP_SPINCOUNT=0 \
  /home/sato/.local/share/lami-executorch-1.4/bin/python bench/run_benchmark.py \
  --output-dir results/new-measurement --rounds 3 \
  --model gemma3:4b --codebooks 16 \
  --first-decoder-batch-frames 2 --decoder-batch-frames 8 \
  --startup-ms 480 --pcm-capacity-ms 2000 --startup-deadline-ms 2000 \
  --timeout 120 --pulse-process
```

`--pulse-null` は専用の無音 sink を作成し、実際の PipeWire/PulseAudio underflow 通知も取得します。既定の出力先は変更せず、終了時に自分で作成した sink だけを削除します。null sink オプションを省略するとソフトウェア再生バッファの測定のみです。最終 CPU 条件を再現する場合は `--llm-num-gpu 0 --llm-threads 2 --rounds 1` を指定し、`llm-resident-before-concurrent.json` の `size_vram` も確認してください。

`--pulse-process` を指定すると同じ null sink の PCM キュー・書き込み・通知受信を別 process に分離します。`--pulse-null` とは同時に指定できません。同期 socket と受け入れ ACK で渡し、親 process の feeder thread に依存しません。生成自体が遅い場合の不足は残ります。最終候補の測定ではこのオプションを使用します。

分離経路は 13 個の IPC/lifecycle テストと独立した null sink monitor 録音で確認しました。同じ生成済み 1.4 秒の音声を送り、親 process の GIL を 600 ms 保持した試験では、同一 process の送信側で 565 ms、分離した送信側で 0 ms の内部無音を検出しました。`results/process-gil-monitor-recovery.json` に録音の SHA-256 と判定を保存しています。これは実際のサーバー出力を無音 sink 内で取得した試験であり、TTS の生成速度や物理スピーカーの測定ではありません。

起動・専用ウォームアップを測定区間から分離し、sink の準備時間も `sink_setup_ms` に別記します。`llm-alone.json` はウォーム状態の LLM 単独応答です。通常の実行では同時実行ケースの後、最初のケースと同じ文章と到着予定時刻を使い、LLM の計算を実行しない `tts-only-replay` も測定します。モデルは個別リクエストの `keep_alive=120s` を使い、共有 Ollama サービス全体の停止や明示的なモデルアンロードは行いません。

## データの流れと上限

LLM 読み取り → 32 文の受信キュー → dispatcher → 2 文の TTS キュー → codec 生成 → 上限付き decoder キュー → 上限 2 秒の PCM 再生キュー、という順です。PCM は最初の 2 codec フレーム、その後は 8 フレームずつ復号します。文字列・音声サンプルを捨てることで速度を合わせる処理はありません。

LLM 読み取りが受信キュー満杯で止まった場合は、その待ち時間と client timing の汚染フラグを記録します。通常の短い応答では TTS キュー待ちが LLM の受信を止めません。文分割は `sentence_first_v2` を記録し、空白を含む元の応答全文と分割文字列の連結を照合します。

再生は 480 ms 分がそろうか、最初の PCM から 2 秒の期限を迎えると開始します。全応答の終了を待って欠損を隠す処理はありません。文間のプリフィル待ちも同一の再生ストリームに含めます。サンプル到着は絶対 monotonic 時刻で記録し、clock thread が遅れて起きても過去の締切に遅れた PCM を遡って充当しません。

再生キューは有限ですが、比較用に保存する全文・イベント・PCM のアーカイブは別に保持します。

## 主な出力

- `run-manifest.json`: 引数、環境変数、モデル読み込み時間、ソース SHA-256。
- `llm-resident-before-concurrent.json`: 実際の Ollama バージョンとモデルの GPU 常駐量。
- 各ケースの `report.json`: 状態、全文、全 token/phrase、TTS 計測、再生バッファ、underflow、LLM の server eval timing。
- `events.jsonl`: 共通時計によるイベント。`event-verification.json` は別のサンプル残量積分処理による再生時刻・欠損・サンプル数・ハッシュの照合結果。
- `speech.f32` / `speech.wav`: 受け取った PCM の連結。生成側に含まれる無音はそのまま保存します。
- `rendered-playout.wav`: 測定したソフトウェアのバッファ不足にゼロを挿入した再現音声。録音・loopback ではありません。
- `summary.json`: 全成功ケースの要約。失敗時は `failure.json` と各ケースの部分成果を保存し、成功として集計しません。

`source_generation_rtf` は最初の文の TTS 開始から最後の PCM 生成完了までを、生成音声の秒数で割った値です。1 を超えると、その条件では音声の再生速度より生成が遅くなります。キュー待ちもこの区間に含みます。最初の PCM、振幅が閾値 `1e-5` を超える PCM、再生開始、閾値を超えるサンプルの再生時刻は分けて記録します。

`status=passed` は全文章の正常 EOS とデータ整合性を表し、速度や音切れの合格判定ではありません。`realtime_sustainable` は source RTF が 1 以下、`software_playout_gap_free` はソフトウェア不足ゼロ、`null_sink_recovered_gap_free` は null sink の回復した underflow 通知ゼロをそれぞれ別に示します。

LLM の request-to-terminal 区間と TTS 生成区間・PCM 開始後・再生区間との重なりも記録します。これは client から観測した区間であり、CPU/GPU kernel の profiler trace ではありません。LLM が最初の PCM より前に完了したケースを、再生中も LLM が計算していたとは解釈できません。

ソフトウェア underflow は、初期バッファ待ちと最後の音声の後の通常の空待ちを除外し、後続音声で回復した不足区間を数えます。160/480/960 ms の開始バッファ比較は実測到着列の固定再生分析であり、別設定で生成を再実行した結果ではありません。

`--pulse-null` 使用時はソフトウェア sink と null sink が両方とも能動的な有限バッファで、どちらも TTS に待ちを発生させ得ます。Pulse は受動的な観測器ではありません。通知時刻は stderr を Python が受信した時刻であり、物理的な発音時刻ではありません。20 ms の server buffer と 4 KiB の pipe を使用するため、同じ Python process の GIL・thread scheduling による不足も観測されます。

## 回帰検証

```bash
cd /mnt/cache/lami-tts-stream-20261116/bench
OPENBLAS_NUM_THREADS=1 /home/sato/.local/share/lami-executorch-1.4/bin/python \
  -m unittest -v test_playout test_runner
```

19 個のモデル不要テストで、開始待ち、締切直前・直後、clock の遅延、文間不足、通常の末尾、有限バッファ、サンプル保存、取消、連続取消、非有限 PCM 拒否、LLM 読み取りと TTS キューの分離を確認しています。

## 保存した失敗ケース

`results/pilot-gpu-480` は旧 K8 フィードバック経路の失敗記録です。「必要なものを忘れずに持参してください。」で 128 フレームまで EOS に到達せず中止しました。元の K8 オフライン経路でも再現し、Q4 の全 16 codebook 経路では 38 フレームで EOS に到達しました。このため既定値は 16 にしています。K8 の部分音声を成功結果に混ぜたり、上限を通常 EOS とみなしたりしません。

## 初回の実測結果（各 1 回）

以下は full16 / sentence-first v2 / 開始バッファ 480 ms、同一 process 内の null sink を併用した基準測定です。全ケースで正常 EOS と独立したイベント・サンプル照合が完了し、各同時実行と対応する replay の PCM SHA-256 と codec 列は一致しました。

| 条件 | 音声秒数 | source RTF | 最初の PCM | ソフトウェア再生開始 | 不足回数 | 不足合計 |
|---|---:|---:|---:|---:|---:|---:|
| GPU LLM 同時実行 | 21.60 | 1.577 | 1.943 s | 2.926 s | 32 | 10.471 s |
| 同じ GPU 応答の TTS-only replay | 21.60 | 1.563 | 1.927 s | 2.917 s | 33 | 10.186 s |
| CPU LLM・4 threads 同時実行 | 25.04 | 1.691 | 5.581 s | 6.567 s | 37 | 12.372 s |
| 同じ CPU 応答の TTS-only replay | 25.04 | 1.586 | 2.789 s | 3.745 s | 37 | 12.464 s |

GPU と CPU では LLM が異なる文章を生成したため、それぞれ自身の replay と比較します。CPU4 では同じ 80 token の LLM server eval が単独 3.933 s → 同時 5.213 s、最初の PCM は対応 replay より 2.791 s 遅延しました。単一試行なので、これらの比率の再現性までは示しません。

GPU の request/TTS 重なりは 0.470 s、CPU4 は 4.468 s でした。ただし両方とも LLM が最初の PCM より前に完了し、再生中の重なりはゼロでした。これらだけでは「再生中にも LLM が計算し続ける条件」を検証したことにはなりません。全ケースで source RTF は 1 を超え、ソフトウェアのバッファ不足も発生しています。

詳細は `results/pilot-full16-v2-gpu-480` と `results/pilot-full16-v2-cpu-480` に保存しています。CPU 実行は実際の `/api/ps` により `size_vram=0`、GPU 実行は `size_vram=size=2796290047` bytes を確認しました。

## 最終候補の実測結果

process 分離した null sink を使った結果は `results/validated-summary.json` に保存しています。GPU は 3 回の中央値、CPU2 は 1 回です。基準測定とは混ぜて集計していません。

| 条件 | source RTF | 最初の PCM | ソフトウェア再生開始 | 不足回数 | 不足合計 |
|---|---:|---:|---:|---:|---:|
| GPU LLM 同時実行・3 回の中央値 | 1.574 | 1.933 s | 2.936 s | 33 | 10.407 s |
| 対応する TTS-only replay | 1.568 | 1.898 s | 2.872 s | 32 | 10.331 s |
| CPU LLM・2 threads 同時実行・1 回 | 1.671 | 4.406 s | 6.052 s | 37 | 12.660 s |
| 対応する TTS-only replay | 1.568 | 3.070 s | 4.033 s | 37 | 12.096 s |

GPU の最初の PCM は 1.933–1.954 s、再生開始は 2.913–2.979 s、source RTF は 1.572–1.592 でした。生成音声は GPU 条件 21.60 s、CPU2 条件 25.04 s です。全 6 ケースで正常 EOS、独立したイベント・全サンプル照合、null sink の終了と後片付けを確認しました。同時実行と対応 replay の文字列・codec 列・PCM SHA-256 はすべて一致し、GPU と CPU の Python/native source および native library のハッシュも一致しています。

CPU2 では LLM が 7.380 s まで実行され、最初の PCM 後に 2.974 s、ソフトウェア再生開始後に 1.328 s 重なりました。この再生中の重なり区間内で、ソフトウェア再生バッファの不足を 1 回・522.727 ms 検出しました。別 process の実際の null sink でも同区間に 1 回・522.244 ms 分の underflow を検出しています。これは短い同時実行区間の結果であり、長時間の連続稼働試験ではありません。補助の 8 文 fixture は準備しましたが、実行していません。

CPU2 の同時実行は自身の replay に対し、最初の PCM が 1.336 s、再生開始が 2.019 s 遅く、source 生成時間は 6.61% 増えました。同じ 80 token の LLM server eval 時間は単独時より 29.02% 増えています。子 process 分離後も生成速度は実時間に届かず、実際の null sink の不足は GPU 31–34 回、CPU2 38 回残りました。逐次出力の実装・整合性確認は完了していますが、音切れなく再生に追従できる性能には達していません。
