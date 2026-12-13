# 3音声の教師特徴を使う端末内学習

2026-12-07。[充電中の背景実行](ondevice-voice-learning-background.md)で確認した仕組みに、Android内で抽出した複数音声の教師特徴を接続した。通常のLAMIや配布中の声は変更していない。生成側の文章は引き続き `「ありがとう」` に固定している。

3音声×2巡の6更新と、中断・再開・入力検査は通過した。同一状態の勾配精度は6件とも従来の基準を満たしていない。[集計JSON](reviews/2026-12-07-ondevice-voice-learning-multi-audio.json)に判定と証跡のhashを分けて記録した。今回はozaki2を使用しないCPU経路での検証である。

## 学習入力と保存状態

教師音声は既存train29の `usual-thanks`（1.44秒）、`expanded-train-15`（3.36秒）、`bright-c-long`（7.04秒）。既存validation6は更新には使わない。教師特徴の抽出には、前回と同じ凍結WavLMのXNNPACK版PTEを使った。

[TeacherFeaturesActivity](../diagnostics/voice-learning-smoke/src/main/java/io/github/ninbyo02/lami/voicelearningprobe/TeacherFeaturesActivity.java)が、音声ごとに平均・標準偏差 `[1,1024]` をAndroid内で作り、PCM・特徴のSHA-256を保存する。[PrepareDatasetActivity](../diagnostics/voice-learning-smoke/src/main/java/io/github/ninbyo02/lami/voicelearningprobe/PrepareDatasetActivity.java)は、その結果から順序付きの変更不可なmanifestを作る。ホストで特徴を計算し直したり、学習対象の各音声についてPTEを作り直したりする処理はない。

新しい学習PTEは、教師の平均・標準偏差を2つの実行時入力として受け取る。更新するのはTTLの12,800値だけで、DP、生成モデル、WavLMは凍結。目的関数は従来と同じ話者損失と初期TTLへのanchorであり、ピッチ・スペクトル・text retention・train29全体の話者centroidはまだ含めていない。

[TrainingInputs](../diagnostics/voice-learning-smoke/src/main/java/io/github/ninbyo02/lami/voicelearningprobe/TrainingInputs.java)が特徴のサイズ、SHA-256、有限値、標準偏差の非負、学習PTEとの対応を検査する。次に使う教師は `保存済み更新回数 % 3` で決める。3件を2巡するので、更新順は `0,1,2,0,1,2` となる。

V2 checkpointの形式は維持し、従来の教師PCMのhashに代えて、manifestの正確なバイト列のhashを識別情報に含める。TTL、Adamの一次・二次モーメント、更新回数がひとつのatomic保存単位になる。音声の集合・順序・特徴・PTEが変わった場合は、以前の状態をそのまま再開しない。manifestの書式だけを変えても別の入力契約として扱う保守的な設計である。

## 検証の範囲

API 35・x86_64エミュレーターで、現在の診断APKを使用。ADBはAPKと学習グラフ・既存録音の配置、故障注入、証跡回収に使う。教師特徴の計算、学習、Adam、保存、再開はAndroidプロセス内で実行する。PC上の別計算サービスを呼び出す方式ではない。

1. 3音声の教師特徴を今回のAPKで抽出し直す。
2. 充電・画面消灯の条件で、WorkManagerの有限キューから6更新を実行する。
3. 各保存状態を回収し、実際に得たAndroid勾配を使う独立したTorch版Adamと照合する。
4. 2巡目の途中にあたるcheckpoint 4を別名で復元し、次の計算中にプロセスを終了する。保存状態が変わらないことを確認し、別プロセスで残り2更新を行って連続実行の終点と比較する。
5. 教師順序の変更と特徴ファイルの破損を拒否し、保存済みtargetへの再試行では再更新しないことを検査する。
6. 同じAndroid由来の特徴・順序を使う元のPyTorch版6更新と比較する。各Android保存状態に戻したPyTorchで勾配を再計算し、同一状態での誤差を検査する。
7. 初期・PC6更新・Android6更新のTTLから独立したvoice packを作り、実際のsherpa INT8で学習固定文と既存validation6の比較WAVを生成する。

再開の一致、勾配の一致、音質は別々の判定である。短い6更新での話者損失やASRの観測だけでは、追加学習の品質が成立したとは判定しない。NX733Jは今回も未接続のため、実機の時間・発熱・電力・ARMでの数値差は未測定。

## 数値比較

Androidで得た実際の勾配を使ってJava版Adamを独立したTorch版と比較した。6つの保存状態での最大TTL RMS差は `4.49e-9`。一次・二次モーメントの最大相対L2差は `2.04e-7`、`2.64e-7`で、設定したoptimizerの検査条件を通過した。

一方、各Android保存状態で元のPyTorch版の勾配を再計算すると、以下の差が残った。

| 更新 | 同一状態での勾配相対L2差 | `1e-4`（0.01%）基準 |
| --- | ---: | --- |
| 1 | 1.3688% | 不合格 |
| 2 | 0.0566% | 不合格 |
| 3 | 0.0621% | 不合格 |
| 4 | 0.0277% | 不合格 |
| 5 | 0.0222% | 不合格 |
| 6 | 0.6034% | 不合格 |

6更新後のAndroidと元のPyTorchのTTL RMS差は `6.04e-7`で、既存の終点TTL差の条件 `1e-5` を通過した。ただし、一次・二次モーメントの終点差は相対L2で約3.54%、2.35%ある。独立した学習経路のAdam状態まで同じとはしていない。同じAndroidの保存状態から再開する検査とは区別する。

| 教師 | 初期の話者損失＋anchor | PC6更新後 | Android6更新後 |
| --- | ---: | ---: | ---: |
| usual-thanks | 2.180469 | 2.169567 | 2.169627 |
| expanded-train-15 | 1.360537 | 1.354393 | 1.354421 |
| bright-c-long | 2.520872 | 2.513161 | 2.513239 |

これは学習した3件に対する元のPyTorch計算で、生成文も固定されている。損失の小さな減少を、検証データや実際のINT8音声での品質改善とは扱わない。新しいPTEのC++ホスト実行でも勾配差約0.398%を記録しており、入力のキャッシュ化だけでは精度問題は解消していない。前回のPReLU符号差の原因調査は引き続き参考になるが、今回の全6状態について原因を局所化し直したわけではない。

## 背景実行と再開の結果

| 検査 | 結果 |
| --- | --- |
| Android由来の3教師特徴 | 元のunpadded Torchに対する最大相対L2差 `4.26e-6`。3件とも `1e-4` 条件を通過 |
| 画面消灯・充電中の有限キュー | 6ジョブともSUCCEEDED。更新順は `0,1,2,0,1,2`、完了時の次の位置は0 |
| checkpoint 4を復元して次の計算中に終了 | step=4、次の位置1の状態をバイト一致で保持 |
| 別プロセスで残り2更新を再開 | TTL・Adamの両モーメント・回数・digestを含む最終checkpoint全体が連続6更新とバイト一致 |
| manifest内の教師順序を変更 | 入力識別情報の不一致で拒否し、保存状態を保持 |
| 特徴ファイルの1バイトを変更 | 特徴hashの不一致で拒否し、保存状態を保持 |
| 保存済みtarget=6を再要求 | `already_committed=true`、勾配計算と再更新なし |

この再開比較では、連続実行中に実際に保存したcheckpoint 4をコピーし、そこから別プロセスで残りを計算した。初めの4更新を独立に再学習し直した試験ではない。再開後は `expanded-train-15`、`bright-c-long` の順に処理した。

今回のエミュレーターで、6更新キューの所要時間は約540秒。1ジョブは約89〜93秒で、モデル読込等も含む各1回の順次測定である。計算プロセスの観測したVmHWMの最大は約1,329 MiB。アプリ全体の総メモリ量やNX733Jの性能値ではない。教師特徴の抽出は順に約41.5、32.2、14.6秒で、録音ごとに保存して更新時に再利用した。

## 実際のINT8比較音声

保存したTTLを、初期・PC6更新後・Android6更新後の独立したvoice packに変換し、ホストの実際のsherpa INT8 CPUでそれぞれ7文、計21 WAVを生成した。生成条件はsid=0、5 steps、seed=42、speed=1、ja。DPと他の9 voice slotは保持し、元のstock voice.binを変更していない。Android内でのINT8生成やLAMIへの反映は、この試験には含めていない。

| 既存validation6での観測 | 結果 |
| --- | --- |
| ローカルASRの正規化文字列 | Android6とPC6が6/6一致。初期とも6/6一致 |
| clipping | 初期・PC6・Android6とも0/6文 |
| Praatの有声F0中央値 | Android6とPC6との差の絶対値は最大約1.16%。有声frame数の差は最大2 |
| paired WavLM距離の6文平均 | 初期0.460813、PC6は0.463406、Android6は0.456449 |
| paired WavLM距離のAndroid6/PC6比 | 文別の最大は約1.0093 |

ASRでは句読点等を除いて比較しており、読みの完全な正しさを保証しない。たとえば原文の「ラミィ」に対して、3条件とも「ラミー」と出力した。WavLMは学習と同じ特徴モデルを使う補助指標であり、独立した本人性の評価ではない。

小さなTTL差でも、INT8生成後の波形は一致していない。Android6とPC6の逐点波形の相対L2差は最大約1.01だった。差の大きい2文について、同じstyle・文章・seedでの再生成と新しいengineインスタンスでの再生成を追加で24回確認し、元の同条件の波形とすべてバイト一致した。観測された条件間の波形差を、毎回の乱数の違いとして処理してはいない。ASRとF0が近いことから、波形や聴感も同等とは結論しない。

比較音声の例（同じ「バッテリーは十分にあります。安心してお使いください。」）：

- [初期](../artifacts/ondevice-tts-20261207-multi-training/native/initial/bright-c-battery.wav)
- [PC6更新後](../artifacts/ondevice-tts-20261207-multi-training/native/host6/bright-c-battery.wav)
- [Android6更新後](../artifacts/ondevice-tts-20261207-multi-training/native/android6/bright-c-battery.wav)

これらは比較用で、自動再生・端末へのインストールはしていない。自然さ・本人らしさの聴感評価は未実施。既存validation6はこれまでの開発にも使ったデータであり、独立した最終テストセットではない。

## 再現用の実装と証跡

- [診断アプリの手順](../diagnostics/voice-learning-smoke/README.md)
- [2入力の学習グラフ出力](../scripts/voice/ozaki2_training_probe/export_cached_training.py)
- [Androidの6更新・再開・入力検査](../scripts/voice/ozaki2_training_probe/run_android_multi_training.py)
- [元のPyTorch版の6更新](../scripts/voice/ozaki2_training_probe/host_cached_training.py)
- [各保存状態での勾配比較](../scripts/voice/ozaki2_training_probe/compare_cached_training.py)
- [実際のINT8音声生成](../scripts/voice/ozaki2_training_probe/render_cached_training.py)
- [ローカルASR・Praatによる観測](../scripts/voice/ozaki2_training_probe/analyze_cached_native.py)
- [INT8音声の話者指標](../scripts/voice/ozaki2_training_probe/score_cached_native_speaker.py)
- [固定seedの再生成検査](../scripts/voice/ozaki2_training_probe/verify_cached_native_repeatability.py)

成果物の保存先は `artifacts/ondevice-tts-20261207-multi-training/`。`android-run2/`が完了した6更新・再開試験、`comparison/`が元の勾配との照合、`native/`が21本の音声、`native-analysis/`・`native-speaker/`が観測結果。`multi-training-tested.apk`と`tested-source/`に、使ったAPKとソースを保存した。

初回の`android/`は、監視側がcheckpoint作成前のADBのENOENT出力をバイナリ状態として読んで停止した試行。監視を修正し、キューをキャンセルして新しいsessionで実行し直した。初回を6更新の成功証跡には含めない。

診断APKのofflineビルド、実際のAndroid実行、独立したAdam検査、元のPyTorchでの同一状態比較、INT8生成、ローカルASR・Praat・WavLM計測、固定seedの再生成検査を実施した。次の課題はピッチ・スペクトル等を含む元の品質目的の移植と検証、勾配差の評価・解消、実機での時間・発熱・電力の確認。通常のアプリへの組み込みやozaki2によるAndroid上の高速化は、今回の通過項目には含めない。

後続の[品質損失を含む検証](ondevice-voice-learning-quality.md)では、損失項を追加した混合精度モデルで3更新を実行した。勾配精度と検証音声の品質は通過しておらず、元のYINの一定anchorに対する有声判定の問題も記録している。
