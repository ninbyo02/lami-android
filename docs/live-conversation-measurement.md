# ライブ会話の実機計測

NX733Jの既存モデル・Supertonic NPU TTSを使い、通常のライブ会話と、Layaとの局所的な競合を別々に測る準備。音声・認識文・回答文・画像・チャットDBは収集しない。計測値と固定したシナリオ名をPCへ保存する。

## 先に準備するもの

- 同じ署名のStandard Debug本体APKとテストAPK。成果物は`artifacts/live-measurement-preparation/`。
- NX733JへのADB接続。コマンドには必ずその端末のシリアルを指定する。
- 通常会話で使うモデルとSupertonic 3 Light5 NPU音声を端末に準備する。使用モデル、読み上げ、カメラ、スピーカー／ヘッドセットの設定を記録してから始める。
- 通常会話では「設定 → ライブ会話 → 応答時間を表示」をオンにする。アプリの`+`メニューからライブ会話を開始する。
- 充電状態、室温、出力経路をそろえる。発熱が残る場合は温度が落ち着いてから次の条件を測る。USB充電中とワイヤレス接続中の結果は別条件として扱う。

計測ツールは音量、音声モデル、Layaモード、通常設定、チャットDBを変更しない。ログの消去や端末全体のプロセス停止も行わない。自動競合試験はテスト専用の無音AudioTrackを使い、IR／HTTPの送信処理を呼ばない。中断・時間切れになった自動試験では、その試験が使っているLAMIだけを停止してネイティブ処理を終える。

## 端末なしで作れる固定シナリオ

リポジトリーのルートで実行する。出力先には新しいディレクトリーを指定する。

```sh
python3 tools/evaluation/collect_live_measurement.py prepare \
  --output artifacts/live-measurement-preparation/plan
```

`plan.json`に、次の順番、発話例、回数、計測時間を保存する。

| シナリオ | 内容 | 目安 |
|---|---|---|
| `voice_fresh` | 新しく始めた音声会話の最初の依頼 | 3回／3分 |
| `voice_warm` | 同じ会話で短い依頼を繰り返す | 10回／5分 |
| `interrupt` | 長めの返答の読み上げ中に「待って」 | 5回／3分 |
| `hesitation` | 「朝の支度を早めたい」の語尾を伸ばし、約1秒置いて「工夫を三つ教えて」と続ける | 5回／3分 |
| `backchannel` | 長い読み上げ中に「うん」「そうなんだ」と相槌を打つ | 5回／3分 |
| `sustained` | 同じ条件で会話を続ける | 20回／10分 |
| `camera` | 固定の色図形カードを示して説明させる | 5回／3分 |

`voice_fresh`は会話セッションが新しいという意味で、OSのディスクキャッシュが冷たいことを保証しない。カメラは音声のみの計測が終わってから使う。私物や個人情報のある画像を測定用に用意する必要はない。

## 通常のライブ会話を記録する

APKを更新し、モデルと会話の設定を確認しておく。以下はNPUの会話モデル、Supertonic NPU、本体スピーカー、カメラなしの例。サーバーモデルを使う場合は`--llm-route server`、ヘッドセットなら`--audio-route headset`に合わせる。これらは操作者が宣言する条件であり、自動検出したモデル名ではない。

会話モデルの処理経路が未確認の場合は`--llm-route unknown`とし、確認後に条件を追記する。未確認の経路をNPUと決めつけない。

```sh
export LAMI_SERIAL='接続中の端末シリアル'
android install --device="$LAMI_SERIAL" artifacts/live-measurement-preparation/LAMI-measurement.apk
android install --device="$LAMI_SERIAL" artifacts/live-measurement-preparation/LAMI-measurement-androidTest.apk

python3 tools/evaluation/collect_live_measurement.py record \
  --serial "$LAMI_SERIAL" --scenario voice_warm --seconds 300 \
  --numeric-logs \
  --llm-route local_npu --voice supertonic_npu --audio-route speaker --camera off \
  --output artifacts/measurements/voice-warm-01
```

「数値ログを収集中です」の表示後に、`plan.json`の発話を行う。収集開始前のログは計測区間に含めない。`--scenario`だけでは時間は変わらないため、他のシナリオでは表に合わせて`--seconds`も指定する。終了時に`numeric-events.jsonl`、`conditions.json`、`measurement.json`が残る。

取得できたバッテリー温度、充電状態、端末のthermal statusと、LAMIのプロセス群のPSSを約5秒ごとに記録する。取得できない項目は`null`とし、欠けたプロセスを0として足し合わせない。取得処理の所要時間も残るので、計測自体の影響を確認できる。APKのSHA-256、機種、SoC、API、宣言した条件も記録する。

開始前のログや途中から観測した返答を、発話終了からの測定値として扱わない。該当する発話・遅延データがなかった場合や、ログの欠落があった場合は終了コード2となる。途中で接続が切れた場合の記録も完了した測定とは扱わない。

## LayaとNPU TTSの競合を自動で測る

端末にLayaとSupertonic NPUが準備済みで、既存のLaya試験モードが有効なときだけ使う。新しいモデルの転送や、Layaモードの書換えはこのツールでは行わない。

```sh
python3 tools/evaluation/collect_live_measurement.py probe \
  --serial "$LAMI_SERIAL" --rounds 3 --seconds 600 \
  --numeric-logs \
  --output artifacts/measurements/laya-tts-01
```

最初の音声ウォームアップは集計から外す。その後、次の3条件を同じ音声セッションで繰り返し、ラウンドごとに順序を循環させる。

1. `voice_only`：固定文のNPU音声合成のみ。
2. `serial`：固定の家電命令をLayaで判定してから音声合成。
3. `concurrent`：Layaの判定と音声合成を同時に要求。

使うのは分類APIと音声合成APIだけで、機器の実行APIは呼ばない。テスト専用AudioTrackのゲインを0にし、通常の音量設定を保つ。会話LLMの生成・マイク・カメラはこの試験には含まない。比較するのは固定したモデル同士の局所的な競合で、通常会話全体の性能とは区別する。

各条件でNPU経路への要求、PCM、判定結果を確認する。モデル不足やCPU経路だけの結果、テストのスキップ、途中終了、必要な行の欠落を合格としない。3条件×ラウンド数の結果がそろい、JUnitも成功した場合にだけ収集完了になる。`first_pcm_ms`は音声要求から最初のPCMまで、`first_pcm_from_trial_start_ms`は先行するLaya判定を含む開始から最初のPCMまで。`total_ms`は再生完了を含む試行全体。これらの基準を混ぜない。

端末の`log.tag=S`などで数値ログが抑止されている場合は`--numeric-logs`を使う。`LamiLiveTiming`、`LamiLiveCompute`、`LayaRouterTiming`の3タグだけを一時的に有効にし、終了・例外時に元へ戻す。全体のログレベルや通常設定は変更しない。変更前の値と復帰確認は測定ディレクトリー内の`logging-*.json`に残る。

## 集計の読み方

`measurement.json`に次をまとめる。分位数はnearest-rank法で、サンプル数も併記する。20件未満の95パーセンタイルは、安定した遅延分布の推定としては使わない。

- 区切り検出から出力開始まで／受付から出力開始まで。
- マイク音声の無音検出から区切り確定までと、出力開始まで。
- 停止要求が受理されてから、割り込まれた出力トラックの最後の解放完了まで。
- マイクの発声検出から停止要求の受理までと、出力トラックの最後の解放完了まで。
- 読み上げの順番待ち、最初の合成ロック待ち、要求されたNPU／CPU経路の数。
- Layaの読み込み再利用、待機・実行・往復時間。
- Layaのグラフ実行呼出しと、NPUを要求したTTS呼出しの時間区間の重なり。
- バッテリー温度の最初・最後・最大、thermal status、プロセス群のPSS。

マイク時刻はPCMの音声活動検出の通知、区切りは認識器の通知、出力開始は端末内の再生位置からの推定を使う。マイク時刻には検出の確認時間が含まれる。実際の発声とスピーカー出力の時刻を測るには外部の音響計測が必要。呼出し区間にはCPU処理や出力待ちが含まれるため、重なりをNPUカーネルの同時実行や使用率と解釈しない。温度はバッテリー温度で、SoC温度・表面温度ではない。

早すぎる返答、停止の聞き逃し、相槌による誤停止は手動で数える。計画と一緒に作る`manual-counts.json`を測定ごとのディレクトリーへコピーし、試行回数と確認した件数を記入して後から追加集計できる。未確認の項目は`null`のまま残す。

```sh
python3 tools/evaluation/collect_live_measurement.py summarize \
  artifacts/measurements/voice-warm-01/numeric-events.jsonl \
  --manual-counts artifacts/measurements/manual-counts.json \
  --output artifacts/measurements/voice-warm-01/with-manual-counts.json
```

この準備段階のエミュレーター検証や模擬ログは、NX733Jの速度・発熱・誤割り込み率の実測結果ではない。実機接続後、まず音声のみの計測と無音の競合試験を実行してから、カメラや長時間会話へ進む。

## 準備段階の検証

集計・入力検証のPythonテスト25件、JVMテスト4,793件が成功し、JVMの条件付き6件をスキップした。Standard Debug本体・テストAPKの組立とlintは成功し、lintはエラー0件、警告360件、ヒント69件。

API 35の専用エミュレーターでは25件が成功し、実機のモデルが必要な1件をスキップした。解放通知が実際のAudioTrack解放後に出ること、同じ返答の複数トラックの解放を記録できること、発話区切りの不明を維持することを確認した。通常会話・相槌・割り込み・設定の回帰試験も含む。本体の起動を目視確認し、配布APKとエミュレーター上のAPKは本体・テスト用ともSHA-256が一致した。

収集コマンドも実行し、会話データなしでは`no_usable_live_turns`、実機モデルなしでは`probe_incomplete`となって終了コード2を返すことを確認した。温度・PSSの取得は動作したが、これらはエミュレーターの疎通確認値で、NX733Jの計測値としては扱わない。この準備段階では実機へのインストールと実モデルの競合計測は未実施だった。検証記録は`artifacts/live-measurement-preparation/verification.json`。

## NX733Jでの実機計測

準備段階の後に実施した30回の無音競合試験と、音声のみの会話で見つかった画像0枚の処理不具合は、[実機計測記録](live-conversation-nx733j-measurement-2026-12-10.md)に記載する。数値ログの許可項目に添付準備の4段階も追加し、画像・文章を保存せずにモデル呼び出し前の失敗箇所を区別できるようにした。
