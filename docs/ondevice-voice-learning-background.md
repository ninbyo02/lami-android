# 充電中のバックグラウンド学習と教師特徴の端末内抽出

2026-12-07。[中断・再開の詳細検証](ondevice-voice-learning-refinement.md)から、WorkManagerによる自動実行と、長さの異なる教師音声への対応を進めた。通常のLAMIや配布中の声は変更していない。

判定と証跡のhashは[集計JSON](reviews/2026-12-07-ondevice-voice-learning-background.json)。背景実行と特徴抽出の通過、従来のTTS勾配精度の未達を別の項目で記録した。

## 充電条件付きの自動実行

診断アプリに以下を追加した。

- [BackgroundProbeActivity](../diagnostics/voice-learning-smoke/src/main/java/io/github/ninbyo02/lami/voicelearningprobe/BackgroundProbeActivity.java)：充電中、電池残量・空き容量が少なくないことを条件に、有限個の学習ジョブを登録する。
- [ChargingTrainingWorker](../diagnostics/voice-learning-smoke/src/main/java/io/github/ninbyo02/lami/voicelearningprobe/ChargingTrainingWorker.java)：1つの仕事につき1つの更新回数を要求し、保存済みなら再計算しない。
- [TrainingProcessService](../diagnostics/voice-learning-smoke/src/main/java/io/github/ninbyo02/lami/voicelearningprobe/TrainingProcessService.java)：`:voiceTraining`という別プロセスでネイティブ計算を実行し、充電切断・worker停止・接続元の終了時に計算プロセスを終了する。
- [TrainingSession](../diagnostics/voice-learning-smoke/src/main/java/io/github/ninbyo02/lami/voicelearningprobe/TrainingSession.java)：Activityとworkerで共通の、TTL復元・勾配計算・Adam・atomic保存の処理。

WorkManagerは充電等の条件を指定でき、条件が外れた仕事を停止対象とする。今回のネイティブ計算自体には途中停止APIがないため、専用プロセスの終了で停止を実現した。[公式の仕事・制約の説明](https://developer.android.com/develop/background-work/background-tasks/persistent/getting-started/define-work)。

1更新を1つの通常workerに分ける構成で、現在のworker側の待機上限は8分。今回の短い音声での成立を確認したもので、長い音声や実機で必ず枠内に終わるという保証ではない。毎晩無制限に回る周期設定ではなく、予約した更新回数まで進む有限のキューである。

## 実際に通したケース

API 35・x86_64エミュレーターで、元の1文・話者損失用PTEをそのまま使用した。画面を閉じ、計算中の`dumpsys power`で`mWakefulness=Asleep`を記録した。

| ケース | 観測結果 |
| --- | --- |
| 未充電で2更新を予約 | 先頭はENQUEUED、次はBLOCKEDで、計算を開始しない |
| 充電を開始 | Activityから計算を呼ばず、workerが専用サービスを起動する |
| 計算中に充電を外す | 操作後、約0.126秒で計算プロセスの終了を確認。step=0のcheckpointはバイト一致で保持 |
| 再充電 | 保存済み状態から自動で再試行する |
| step=1を保存した直後、返答前に計算プロセスを意図的に終了 | 再配信は`already_committed=true`となり、同じ勾配計算・更新を繰り返さない |
| step=2の計算中にworker側のプロセスを強制終了 | 約0.124秒で計算子プロセスも終了し、step=1を保持 |
| その後のアプリ再起動 | 新規enqueueせず、WorkManagerの永続キューからstep=2を再開 |
| 最終状態 | 両workerがSUCCEEDED。最終checkpointは前回のActivityでの連続2更新とバイト一致 |

停止時間は、エミュレーターへの操作完了後から、プロセス消滅をポーリングして確認するまでの時間。物理端末の充電切断からの厳密なレイテンシではない。前回の約105秒の待機は、今回の専用プロセスを使う経路では解消できた。従来の直接Activity実行の途中停止特性まで変えたわけではない。

最終TTLの独立したTorch版AdamとのRMS差は`4.53e-9`。一次・二次モーメントの相対L2差はそれぞれ`1.22e-7`、`2.01e-7`だった。保存・配信・再開の検査であり、従来の勾配精度や音質の不合格を免除する結果ではない。

## 自動復帰の範囲

計算子プロセスの終了からの再試行は、アプリを開かずに確認できた。一方、workerを持つアプリのメインプロセス自体を強制終了したケースでは、OSだけでの再起動は90秒内に観測できなかった。その後、状態表示のためにアプリを起動すると、既存キューが復元されて続行した。この起動ではジョブを登録し直していない。

したがって「OSがプロセスを終了しても、必ず短時間で自動復帰する」とは結論しない。アプリ再起動時に進捗を復元できることと、OSが仕事を再配信するタイミングは分ける。実機での省電力設定、job quota、再起動後の配信時刻は引き続き確認が必要。

エミュレーターのbattery overrideでは、接続状態・statusだけを変えてもJobSchedulerの充電判定が更新されない試行があった。最終試行では100%近傍のlevel更新も与えてシステム側の充電条件を成立させ、終了後にoverrideを解除した。JobSchedulerが使う充電状態にはBatteryStats側の判断も含まれる。[AOSP実装](https://raw.githubusercontent.com/aosp-mirror/platform_frameworks_base/android-15.0.0_r1/services/core/java/com/android/server/power/stats/BatteryStatsImpl.java)。途中の試行も別ディレクトリで残している。

## 複数音声への準備

既存train29から1.44秒、3.36秒、7.04秒の3音声を選び、ホストで次を確認した。生成側の文章は現在の「ありがとう」のままであり、任意文章での追加学習ではない。

1. 教師WavLMの平均・標準偏差を先に保存し、それを損失へ渡しても、3件すべてで元の損失とTTL勾配がバイト一致する。
2. 教師を固定の最大長へゼロ詰めし、有効サンプル長を入力として正規化・attention・poolingから詰めた部分を除くと、元の長さでの特徴と近い結果になる。ホストでの最大相対L2差は約`2.44e-7`。

教師特徴は`[1,1024]`の平均と標準偏差で、float32では1音声8,192 bytes。長さの異なる録音を、学習時には同じ形の特徴入力へ変換できる構成になる。

[export_teacher_features.py](../scripts/voice/ozaki2_training_probe/export_teacher_features.py)で、24 kHz・最大7.04秒の波形と、有効サンプル数を受け取る凍結特徴抽出グラフを作成した。PTEは254,518,532 bytes。録音ごとにモデルを作り直す構成ではない。

同じPTEをAndroid内で読み込み、3つの長さの教師PCMから特徴を抽出した。元のunpadded Torch特徴に対する平均・標準偏差の最大相対L2差は`4.31e-6`で、事前条件`1e-4`を通過した。

| 教師音声の長さ | portable版の抽出時間 |
| --- | ---: |
| 1.44秒 | 110.93秒 |
| 3.36秒 | 103.01秒 |
| 7.04秒 | 90.01秒 |

これは固定7.04秒分を計算するエミュレーター上の値で、音声長に応じて処理時間が比例する実装ではない。教師特徴は録音ごとに一度保存して再利用する方針とする。

さらに同じグラフをXNNPACKで部分的に推論最適化し、同じAPKのまま別のエミュレーターで測定した。

| 教師音声の長さ | XNNPACK版の抽出時間 | 元のTorch特徴との最大相対L2差 |
| --- | ---: | ---: |
| 1.44秒 | 41.91秒 | 3.79e-6 |
| 3.36秒 | 32.52秒 | 4.26e-6 |
| 7.04秒 | 14.74秒 | 4.02e-6 |

両版とも3件すべてが`1e-4`条件を通過した。モデル読込・初回実行の影響を含む各1回の順次測定であり、一般的な高速化率やNX733Jの所要時間へ外挿しない。短い録音ほど速いという測定でもない。

今回XNNPACKを使ったのは、パラメータを更新しない教師特徴の抽出だけ。TTLが可変である学習グラフへ同じ最適化を適用しても正しく更新できるかは、別の確認が必要。

これをTTLの学習グラフへキャッシュ入力として接続すること、複数文章・複数音声を巡回する学習順序の保存、元のピッチ・スペクトル・表現保持を含む品質目的の移植は、今回の自動実行とは別の作業として残る。端末で特徴を抽出できることを、複数音声の学習品質が確認できたことと混同しない。

証跡は `artifacts/ondevice-tts-20261207-background/`。`background-v4/`が全シナリオを通過した自動実行、`multi-audio/`が教師特徴のキャッシュ検査、`teacher-features/`が抽出グラフ、`android-teacher-features/`が3音声の端末内抽出。XNNPACK版は`teacher-features-xnnpack-v2/`と`android-teacher-features-xnnpack/`。`background-tested.apk`には、実際に自動実行を試したAPKを保存している。

後続の[3音声×2巡の検証](ondevice-voice-learning-multi-audio.md)では、Androidで抽出した特徴を学習入力へ接続し、6更新と途中からの再開を実行した。本稿と集計JSONは、その接続前の段階の証跡として保持する。
