# 品質損失を含めた端末内追加学習

2026-12-07。[3音声・6更新の検証](ondevice-voice-learning-multi-audio.md)から、元のピッチ・スペクトル・表現保持とtrain29話者centroidを含む診断モデルへ進めた。対象は同じ文章と対応する教師音声 `usual-thanks` の固定形状。任意文章への対応や通常LAMIへの組み込みは、この検証には含めていない。

全損失を含むAndroid内の3更新と保存前の拒否検査は通過した。ただし、全体の勾配精度は不合格で、既存validation6の平均損失は初期より約1.86%悪化した。元のYINにも一定区間を有声と数える問題を確認した。音質改善・採用の通過とはしない。[集計JSON](reviews/2026-12-07-ondevice-voice-learning-quality.json)に機能、精度、品質の判定を分けて保存した。

## 損失項と計算精度

| 項 | 実装 |
| --- | --- |
| 話者 | 凍結WavLMの平均・標準偏差。対応教師との距離0.5、train29全体のcentroidとの距離0.5 |
| ピッチ | 元のReferencePitchの候補選択・補間・高さ・ばらつき・soft voicing |
| スペクトル | 4帯域の相対エネルギーの平均・標準偏差とharmonicity |
| 表現保持 | 初期TTLのtext encoder出力に対する、有効tokenの相対二乗誤差 |
| anchor | `0.02 * MSE(TTL, initial) / 0.001²` |

重みは既存の `clear-high/calibration.json` のままで、ピッチ約97.6568、スペクトル約7.58286、表現保持約5115.30。再較正はしていない。初期状態では表現保持の損失・勾配がゼロになるため、微小にTTLを変えた状態でも元の計算と照合し、保持項が無効化されていないことを確認する。

TTS・WavLM・TTLはfloat32を維持し、ピッチ・スペクトルの内部だけをfloat64にした。これは元の単精度実装とビット単位で同じモデルではない。元のfloat32品質計算、元のFFTを使うfloat64品質計算、端末用float64実装を別の対照として記録する。

[portable_quality.py](../scripts/voice/ozaki2_training_probe/portable_quality.py)は、複素数FFT演算の代わりに実部・虚部を分けたradix-2演算を使い、有声フレームの可変長抽出をマスク付き集計へ変えた。FFTの正規化、窓、帯域、lag範囲、候補選択のdetach、voicing閾値、損失係数は維持した。元の学習コードやモデルファイルにはパッチを当てていない。ここで必要なのは使用する演算のカーネルを実行環境へ含めることである。[ExecuTorchのカーネル構成の説明](https://docs.pytorch.org/executorch/stable/kernel-library-overview.html)。

## 置き換えの照合で見つかった問題

最初のfloat32による直接相関・実数DFT版は、生成音声6条件では勾配差 `1e-4` 条件を通過したが、教師29件中2件のピッチ統計と調和音2件の勾配で不一致があった。実部・虚部を分けたFFT版でも、float32での問題は残った。

float64版では、生成音声6条件と220/600 Hzの調和音の勾配照合が通過した。一方、教師29件を最大長へ詰めた照合では `usual-battery` の品質統計に差が残った。これを全教師での互換性の通過とはしていない。

原因調査では、`bright-c-greeting` と `usual-battery` のframe 11で、YINが比較に使う618 sampleの範囲が一定値で、anchorのAC RMSも直接計算した差分関数も0なのに、元の実装が有声と判定することを確認した。周囲の音を含む1024 sample全体のRMSは正なので、元のloud判定を通る。推定周波数は丸め誤差によって変わる。

| 教師・同じframe | 元のfloat32 | 元のFFT＋float64 | 端末用float64のホスト計算 |
| --- | ---: | ---: | ---: |
| bright-c-greeting | 約368 Hz | 800 Hz | 800 Hz |
| usual-battery | 約542 Hz | 約640 Hz | 約762 Hz |

いずれもこのframeは有声として数えられる。推定値が計算精度だけで変わることから、この区間に対する元の品質指標は信頼できない。`bright-c-greeting` は既存calibrationが使った音声でもある。anchorに周期推定可能な変動があるかを判定する修正と、その後の較正・再評価が必要になる。今回はそのアルゴリズム変更を黙って加えず、元の挙動と差を保存した。証跡は `yin-anchor-diagnosis.json`。

この制限のもと、まず品質統計の一致を確認できた `usual-thanks` を固定の対応教師に使う。残り28件は、元の学習と同じtrain29話者centroidにのみ寄与する。

## Android側の構成

- [TeacherFeaturesActivity](../diagnostics/voice-learning-smoke/src/main/java/io/github/ninbyo02/lami/voicelearningprobe/TeacherFeaturesActivity.java)が、凍結WavLMと品質特徴をAndroid内で計算する。品質特徴は13値で、有声frame数が3未満なら保存完了として扱わない。
- [PrepareDatasetActivity](../diagnostics/voice-learning-smoke/src/main/java/io/github/ninbyo02/lami/voicelearningprobe/PrepareDatasetActivity.java)が29件の話者特徴を集計してcentroidを作る。更新用の入力は、対応教師のWavLM平均・標準偏差、品質13値、centroidの平均・標準偏差の5つ。
- [TrainingInputs](../diagnostics/voice-learning-smoke/src/main/java/io/github/ninbyo02/lami/voicelearningprobe/TrainingInputs.java)が5入力のサイズ・hash・有限値・範囲を検査し、manifest全体をcheckpointに結び付ける。
- [TrainingSession](../diagnostics/voice-learning-smoke/src/main/java/io/github/ninbyo02/lami/voicelearningprobe/TrainingSession.java)が全損失でTTL勾配を計算する。有声frame数3以上、初期有声率の75%以上、有限な損失・品質指標・勾配を保存前に要求する。

有声率の判定は現在のYINの定義に基づく。上記の一定anchorの問題まで解消する保証ではない。

## 実測した結果

| 検査 | 結果 |
| --- | --- |
| 品質損失単体の音声勾配 | ホストC++・Androidとも、元のFFT＋float64品質計算に対する相対L2差は約 `5.92e-7`。`1e-4` 条件を通過 |
| Androidのtrain29話者特徴 | 最大相対L2差は約 `4.89e-6`。全29件が `1e-4` 条件を通過 |
| 対応教師usual-thanksの品質13値 | 元のfloat64品質計算との相対L2差は約 `3.72e-8` |
| 他の教師の品質互換性 | Androidではbright-c-greetingとusual-batteryが不合格。更新用の品質教師には使用しない |
| 全損失による更新 | 充電・画面消灯のWorkManagerキューで3件ともSUCCEEDED |
| 独立したTorch版Adamとの保存状態比較 | 3状態での最大TTL RMS差 `4.13e-9`。モーメントも所定の条件内 |
| 保存済みtarget=3の再要求 | 勾配計算と再更新なし。checkpointを保持 |
| 正しいfile hashを持つNaN品質入力 | 有限値の検査で拒否し、完了済みcheckpointを保持 |
| 有声frame数0のnative出力 | 保存を拒否し、初期TTL・moment=0・step=0を保持 |
| 有声frame数3・初期有声率の50%のnative出力 | 同様に保存を拒否し、step=0を保持 |

最後の2検査は、TTLの有限で非ゼロな勾配が出る小さな診断用グラフを実際に実行したもの。その勾配はホストC++で確認し、Androidでは品質出力による拒否と未更新状態を確認した。拒否の後に本来の学習PTEを戻し、完了済みの学習checkpointが変わらないことも確認している。

各更新前のAndroid学習損失は `10.462223 → 10.455352 → 10.449010`。有声frame数は12、初期有声率に対する比は1.0を維持し、表現保持とanchorも更新後に非ゼロになった。損失の値が下がることと、検証音声が改善することは分ける。

3更新キューの観測時間は約283秒、各ジョブは約91〜97秒。計算プロセスで観測したVmHWMの最大は約1,338 MiBだった。29件の特徴の検査・回収までの時間は約987秒で、固定最大長7.04秒を用い、検証のため品質特徴も全件計算した構成である。いずれもエミュレーターでの値で、NX733Jの所要時間・発熱・電力やアプリ全体の総メモリ量には外挿しない。

## 全体の勾配精度とグラフ化

品質損失単体が通過しても、全体のTTL勾配は一致していない。実際の各Android保存状態で、元のfloat32版・元のFFT＋float64品質版・端末用float64品質版を計算し直した。

| 更新 | 元のfloat32・元の教師特徴に対するAndroid TTL勾配の相対L2差 |
| --- | ---: |
| 1 | 約2.197% |
| 2 | 約0.405% |
| 3 | 約0.473% |

3件とも既存の `1e-4`（0.01%）条件は不合格。同じAndroidキャッシュ入力を使うfloat32版や、float64品質版に対しても同程度の差があり、基準を免除していない。端末用品質実装と元のFFT＋float64品質実装を、同じPyTorch生成音声・状態で比較した3条件ではTTL勾配が一致した。

さらに初期状態のグラフ化を切り分けた。

- 固定形状adapterへの変換だけの勾配相対L2差：約 `1.82e-6`。
- 元のjoint graphとadapter適用後eagerの差：約 `4.38e-4`。
- 畳み込みdX・padding置換だけの差：約 `7.74e-7`。
- 保存した置換後jointと元のeagerの差：約 `4.39e-4`。
- ホストC++の全体グラフと元のeagerの差：約 `1.99e-3`。

主な差はportable用の畳み込み置換より前、torch.export/AOTによるjoint化までの段階にも存在する。今回その差を特定のPReLUや演算へ局所化し直したわけではない。前回の符号差の調査を、そのまま今回の原因確定としては使わない。

3更新後のAndroidとPC対照のTTL RMS差は `3.06e-6`。小さいが、一次・二次モーメントの相対L2差は約47%、49%あり、学習経路が同じとは扱えない。Android勾配をそのまま使う独立したAdamの照合とは区別する。

## 学習に使わない6文での評価

既存validation6は更新にもcentroidにも使わない。初期・PC3更新後・Android3更新後を、元の変更していないfloat32品質目的とfloat64品質目的の両方で評価した。

元のfloat32品質目的での平均total lossは、初期 `3.125706`、PC3更新後 `3.188468`、Android3更新後 `3.183750`。初期比でPCは約2.01%、Androidは約1.86%悪化した。Androidのピッチ損失は初期より約2.52%増え、スペクトル損失は約1.19%減った。

Android/PC比はtotalが約0.99852で、従来のPC対照に対する比率条件は満たした。しかしPC対照自体が初期より悪化しているため、これを品質の合格にはしない。固定1文を3回更新した限定試験であり、train29全体を対応文章ごとに学習した結果でもない。一定anchorのYIN問題と、固定文の学習結果の一般化は別に評価する必要がある。

## 実際のINT8比較音声

保存したTTLから、初期・PC3更新後・Android3更新後の独立したvoice packを作り、PC上の実際のsherpa INT8 CPUで各7文、計21 WAVを生成した。sid=0、5 steps、seed=42、speed=1、jaで揃え、DPと他の9 voice slot、および元のstock voice.binは保持した。Android内でのINT8音声生成の試験ではない。

既存validation6で、Android3とPC3の正規化ASR文字列は6/6一致し、初期とも一致した。3条件ともclippingは0/6文。Praatの有声F0中央値のAndroid/PC差は絶対値で最大約0.66%、有声frame数の差は最大3だった。

同じWavLM指標をINT8波形へ適用した6文平均距離は、初期0.460813、PC3は0.460853、Android3は0.458663。Android/PCの文別最大比は約1.0363で、全ての文で改善したわけでもない。この指標は学習と同じ特徴モデルで、独立した本人性の認証ではない。波形のAndroid/PC相対L2差は最大約1.0006あり、読み・F0が近いことから波形や聴感の同等性は結論しない。

比較音声の例（同じ「バッテリーは十分にあります。安心してお使いください。」）：

- [初期](../artifacts/ondevice-tts-20261207-quality/native/initial/bright-c-battery.wav)
- [PC3更新後](../artifacts/ondevice-tts-20261207-quality/native/host3/bright-c-battery.wav)
- [Android3更新後](../artifacts/ondevice-tts-20261207-quality/native/android3/bright-c-battery.wav)

音声は自動再生・インストールしていない。自然さ・本人らしさの聴感評価は未実施で、既存validation6も開発に使用済みの評価データである。学習から独立した最終品質テストの通過にはしていない。

## 実装・再現手順

診断APKは引き続き独立した `diagnostics/voice-learning-smoke/`。Android側はExecuTorch 1.4.0、API 35・x86_64エミュレーターを使う。APKと既存録音・グラフの配置、故障注入、証跡回収にADBを使い、勾配・optimizer・特徴・centroid・保存はAndroid内で計算する。実機NX733Jとozaki2によるAndroid上の高速化は未検証。

```sh
QUALITY_PYTHON=/home/sato/project/lami-supertonic-voice/clone/model-port/.venv/bin/python
QUALITY_ROOT=scripts/voice/ozaki2_training_probe

"$QUALITY_PYTHON" "$QUALITY_ROOT/assess_quality_port.py" --precision float64 \
  --output artifacts/quality-reproduce/assessment

"$QUALITY_PYTHON" "$QUALITY_ROOT/export_quality_graphs.py" \
  --assessment artifacts/quality-reproduce/assessment \
  --output artifacts/quality-reproduce/quality-export

"$QUALITY_PYTHON" "$QUALITY_ROOT/export_full_quality.py" \
  --output artifacts/quality-reproduce/full-export

"$QUALITY_PYTHON" "$QUALITY_ROOT/export_quality_guards.py" \
  --reference artifacts/quality-reproduce/full-export/reference.npz \
  --output artifacts/quality-reproduce/guards

ANDROID_SDK_ROOT=/home/sato/Android/Sdk ANDROID_HOME=/home/sato/Android/Sdk \
  ./gradlew -p diagnostics/voice-learning-smoke --no-daemon --offline assembleDebug

"$QUALITY_PYTHON" "$QUALITY_ROOT/run_android_quality_features.py" \
  --serial emulator-5580 --quality-export artifacts/quality-reproduce/quality-export \
  --output artifacts/quality-reproduce/features

"$QUALITY_PYTHON" "$QUALITY_ROOT/run_android_full_quality.py" \
  --serial emulator-5580 --export-dir artifacts/quality-reproduce/full-export \
  --features artifacts/quality-reproduce/features --guards artifacts/quality-reproduce/guards \
  --output artifacts/quality-reproduce/android --session fullqualityfresh

"$QUALITY_PYTHON" "$QUALITY_ROOT/audit_full_quality.py" \
  --android artifacts/quality-reproduce/android --export-dir artifacts/quality-reproduce/full-export \
  --output artifacts/quality-reproduce/audit
```

各outputとsessionは新しいものを使う。同じAPKで特徴を作成してから学習し、実行中にAPKやPTEを置き換えない。`export_quality_graphs.py`と`export_full_quality.py`は実際のホストC++実行を含む。後者は勾配の厳密な一致が不合格でも、その判定を保持して機能検証用グラフを残す。

証跡の保存先は `artifacts/ondevice-tts-20261207-quality/`。`full-export-v2/`が全損失のPTE、`android-features/`が29件の端末内特徴、`android-full/`が3更新と保存拒否の検査、`audit-final/`が元のfloat32対照も含む最終照合。`full-quality-tested.apk`・`tested-source/`にAPKとソースを保存した。

`assessment-v1/`は直接相関版、`assessment-v2/`はfloat32 FFT版、`assessment-v4-fp64/`はfloat64版の照合。`assessment-v3-fp64/`は型不一致で停止した初期試行。`full-export/`も指標の混合dtypeのcatで停止した試行で、出力を明示的にfloat32へ揃えた`full-export-v2/`と区別する。`audit/`は最初のfloat64対照、`audit-final/`では元のfloat32対照を追加して精度基準の参照先を明示した。

今回通過したのは限定した全損失の実行・保存と拒否動作。品質指標の有声判定を修正し、影響を受ける既存較正を見直し、複数の対応文章で評価する必要がある。全体グラフの精度と実機測定も残っており、本体や配布声には反映していない。

後続の[YIN修正と再較正](ondevice-voice-learning-anchor.md)では、一定の比較区間を有声から除き、29件から重みを再計算した。端末上でも全29件の品質特徴・有声マスクが修正参照との一致を通過した。PC29文章の結果と、端末固定1文の結果、実際のINT8音声の結果を分けて評価している。
