# 返答・音声の先行準備を評価する数値計測

2026-12-14。基準コードは `7d55ce0d44f0d94f9b4fc389b84ae1313c23dc83`。

## 変更の目的

12月10日の固定文試験の7,142〜7,639 msは、試験開始から最初のLLMトークンまでの時間である。モデル読み込み、待機、入力準備を含み得るため、プリフィル単体時間とは扱わない。172〜589 msは回答完成後から最初のPCMまでで、実際のスピーカー出力開始時刻ではない。[既存の計測記録](live-conversation-nx733j-measurement-2026-12-10.md)

GenieXにはモデルの準備、再利用、入力整形、最初のトークンのログがあったが、既存の収集コマンドは `LamiLiveTiming:I` を指定していた。このため `Log.d` のGenieXイベントを取り込めず、数値行の検査もその形式に対応していなかった。収集フィルターをこのタグだけ `D` にし、既知の段階名・request ID・時刻だけを受理する。

新しいアプリログは `geniex_request_created`、`geniex_stream_start` と、画像経路にも共通の `geniex_prompt_ready`。会話・モデル・音声の設定、生成条件、常駐期限は変更しない。

## 時刻と内訳

GenieXの生ログで `elapsed_ms` と呼ぶ値はAndroidの絶対的な `elapsedRealtime`。会話traceの `elapsed_ms` はtrace開始からの相対値なので、パーサーはGenieXの値だけを `realtime_ms` に正規化する。JSONの `type: geniex` は `stage`、`request_id`、`realtime_ms` だけを持つ。

`measurement.json` に `geniex` を追加する。各requestの時刻は同じrequest IDのイベントからだけ差分を取る。

| 指標 | 起点と終点 | 解釈 |
| --- | --- | --- |
| `client_bind_ms` | request作成→service接続 | bind待ち |
| `client_submit_ms` | service接続→service受理 | Binder送信等 |
| `service_wait_ms` | service受理→推論関数開始 | 前の取消処理、事前準備、スケジューリング、nativeロック等の待ち |
| `input_preparation_ms` | 推論関数開始→入力検査完了 | モデル・添付・会話入力の検査 |
| `sdk_initialization_ms` | 入力検査完了→SDK準備完了 | SDKの初期化呼出し |
| `session_open_ms` | モデルopen開始→完了 | 新規モデルセッションの準備 |
| `session_reset_ms` | reset開始→再利用成功またはreset失敗 | 常駐モデルのcontext reset |
| `prompt_format_ms` | セッション準備完了→chat template適用完了 | 入力整形とその周辺処理 |
| `stream_to_first_token_ms` | SDK生成呼出し直前→最初のトークンcallback | tokenization、プリフィル、最初のdecode、通知処理を含む |
| `request_to_first_token_ms` | request作成→最初のトークンcallback | サービス呼出し全体の初動 |
| `first_token_to_generation_done_ms` | 最初のトークン→生成完了 | 後続の文章生成 |

`stream_to_first_token_ms` を純粋なプリフィル時間とは表示しない。`session_mode` が `resident_reset` の場合はモデルの常駐再利用とcontext resetを観測したことを示す。会話KVキャッシュやprefix cacheの命中を証明する値ではない。reset後にopenし直した場合は `reopened_after_reset_failure` と区別する。

`geniex_request` という会話traceの数値行でrequest IDを関連付ける。時刻が近いという理由では別の依頼を結び付けない。リトライは個別requestとして残る。先行準備が採用される際も、生成を実際に開始したrequest IDが採用済みのtraceへ通知される。

`all_request_metrics` は観測できた全request、`linked_request_metrics` は `question_accepted` のある会話traceに関連付いたrequestを対象にする。未関連requestを「破棄された先行候補」と断定しない。ログ欠落や途中からの収集でも未関連になる。

先行生成では、最初のトークンが質問確定より早くできる。この場合、`first_token_relative_to_acceptance[].offset_ms` は負値のまま保存する。一般の非負durationの分位数には入れない。重複した同一イベントは許容するが、同じ段階・同じIDで時刻が矛盾したときは該当差分を `null` にし、`ambiguous_stages` または `ambiguous_acceptance_trace_ids` に残す。

request IDとtrace IDは `SystemClock.elapsedRealtimeNanos()` による値で、プロセス再起動ごとに0へ戻すカウンターではない。1回の計測は端末の再起動を跨がない。別bootのログを結合しない。

## Light5のPCM事前準備

`tts_pcm_preparation_started`、`first_pcm`、`ready`、`committed`、`reused`、`discarded` の6段階を、`preparation_id` で結び付ける。ここでは後ろの5つも同じ `tts_pcm_preparation_` 接頭辞を持つ。準備用traceと正式な会話traceが異なっていても、原文やPCMを収集する必要はない。

`pcm_preparations` に、準備開始→最初のPCM、準備開始→全候補準備完了、準備完了→再利用までを集計する。最初のPCMの質問確定に対するoffsetも符号を維持する。未使用候補の取消・設定不一致・期限などによる破棄を `discarded` とし、採用後に通常解放しただけの候補は破棄数に含めない。開始・終了を捕捉できなかった候補も残すので、件数だけから再利用率を計算しない。

PCMの準備・再利用を観測しても、それだけで実際の発話開始が速くなったとは判断しない。既存の `audio_presented` による端末内出力開始推定、実際に聞こえる時刻の音響計測とは分ける。

## 収集する情報

本体の `LamiLiveTiming` 呼出しは段階名、ID、数値、固定列挙だけで構成される。パーサーは許可した段階とフィールド以外を含む行を丸ごと破棄する。重複キー、不正数値、原文・モデルパス等の追加フィールドも受理しない。生ログ、認識文、回答文、音声、画像は保存しない。

収集コマンドの `--numeric-logs` は従来どおり3タグだけを一時的に有効にし、例外時も以前の値へ復元する。[収集手順](live-conversation-measurement.md)のインターフェースを維持し、既存のJSON集計項目に新項目を追加する。

## 今回実行した検証

実機へのインストール、設定変更、ADBログ収集、新規の実モデル推論はこの計測変更の検証では行っていない。

ホストで次の49件が成功した。

- 既存の収集・集計テスト30件。
- GenieXの数値形式、cold／常駐reset／prepared、request IDによる関連付け、リトライ、負offset、欠落・矛盾時刻、情報を含む行の拒否13件。
- Light5のPCM準備用traceと正式traceの関連付け、別候補の隔離、欠落・矛盾、採用と破棄の競合6件。

```sh
cd tools/evaluation
python3 -m unittest -q test_live_measurement test_geniex_latency test_pcm_preparation_latency
```

これらは合成ログとモックによる計測処理の検証であり、モデルの速度測定ではない。

既存の `artifacts/measurements/nx733j-live-01/probe-02/numeric-events.jsonl` の441件を、変更前後の集計処理に入力した。既存レポートの全項目が一致した。元のログにGenieX段階とPCM事前準備がないため、新しいGenieXサンプル数は0、初動の中央値は `null`、PCM候補数は0のままであり、過去ログから改善値を作っていない。検証記録は `artifacts/tts-speculation-20261214/latency-backcompat.json`、ホストテスト記録は同ディレクトリーの `latency-unit-tests.txt`。
