# YINの一定区間の有声判定修正と重みの再較正

後続の[NX733J実機検証](ondevice-voice-learning-nx733j.md)では、品質計算の勾配照合と
教師特徴抽出のプロセス終了を記録した。実機の学習完了は別途確認する。

2026-12-07。[品質損失の移植検証](ondevice-voice-learning-quality.md)で見つかった、比較区間が一定値でも有声として数える問題を修正した。修正後の品質特徴と有声マスクは、Android上でも教師29件すべてが参照実装との一致条件を通過した。学習用29件だけを使って損失の重みも再較正した。

ただし、声の採用判断は未完了。PCで対応する29文章を29更新した条件では検証指標が下がった一方、Android側は固定1文の3更新試験で、検証指標は改善していない。INT8での順位もFloat学習グラフでの順位と異なる。[集計JSON](reviews/2026-12-07-ondevice-voice-learning-anchor.json)に、修正、較正、ホスト学習、端末学習、精度、実音声を分けて記録した。

## 有声判定の変更

元の実装は1024 sample全体のRMSでloudを判定し、周期の比較には先頭512 sampleを使う。後半だけに音がある場合、比較に使う範囲が一定値でもloud判定を通り、数値誤差で任意の周波数を有声として数える場合があった。

新しい `anchor_ac_v1` では、比較に使う512 sample自身について、平均値を除いたAC RMSを求める。

```text
anchor_ac_rms = sqrt(mean((anchor - mean(anchor))²))
anchor_usable = anchor_ac_rms > max(0.03 * max_valid_anchor_ac_rms, 1e-4)
voiced = 元の周期性判定 AND 元のloud判定 AND anchor_usable
soft_voicing = sigmoid((0.2 - cmndf_selected) / 0.03) * anchor_usable
```

soft voicingも全有効frame数で平均し、使えない区間を有声として加算しない。候補選択、lagの放物線補間、detach、周波数範囲150–800 Hz、hop=640は維持した。閾値の0.03と1e-4は元の振幅判定から引き継ぎ、検証6文を見て調整していない。

YINの差分関数は比較窓内の信号と時間シフトした信号の差を使う。[YIN原論文](https://www.ee.columbia.edu/~dpwe/e6820/papers/deChevK02-yin.pdf)。今回のAC RMS条件は、この実装で確認した比較窓の問題に対する追加条件である。

[anchor_quality.py](../scripts/voice/ozaki2_training_probe/anchor_quality.py)は元の複素数FFTを使う独立した参照実装。[portable_quality.py](../scripts/voice/ozaki2_training_probe/portable_quality.py)は実部・虚部を分けたFFTで同じ条件を実装する。元の研究コードは書き換えず、`legacy`と修正版を明示的に選択する。品質計算はfloat64、TTS・WavLM・更新するTTLはfloat32のまま。

## 修正の検査

| 検査 | 結果 |
| --- | --- |
| 生成音声3文×初期・微小変更の6条件 | 品質値・音声勾配・有声マスクの一致条件を通過 |
| 調和音220/600 Hzの勾配 | 一致条件を通過 |
| 最大長へ詰めた教師29件 | 全件で品質特徴の相対L2差 `1e-4` 以下、有声マスクが一致 |
| 170/220/440/600/750 Hz×DC offset 0/0.2 | 10条件とも既知の周波数とPraatの独立測定で1%条件を通過。修正版の最大中央値誤差は約0.0855% |
| 合成した発声開始frame | 旧判定は有声、修正版は比較窓のAC RMS=0として除外 |
| 無音・一定DC・微小雑音を含む一定DC | 有声数0、soft voicing=0で拒否 |
| Androidで教師29件を再計算 | 全件の品質特徴と有声マスクが修正参照と一致。最大相対L2差は約 `2.98e-7` |
| Androidで問題の2音声を確認 | bright-c-greeting・usual-batteryのframe 11が両方とも非有声。総有声数はそれぞれ49、33 |
| Androidで無音・一定値・微小雑音の入力 | 3件とも有声数0で拒否 |
| Androidの品質損失単体の音声勾配 | 修正参照との相対L2差は約 `5.84e-7`。`1e-4` 条件を通過 |

一致検査の対象は修正後の定義である。意図的に変更した旧YINの値と同じになることは要求していない。

品質損失単体の音声勾配照合では、移植前後を比べるため固定の旧ピッチ・スペクトル係数を使った。再較正済み係数を組み込んだ全体のTTL勾配は、後述の別の検査で評価した。

## 学習用29件からの再較正

[recalibrate_anchor_quality.py](../scripts/voice/ozaki2_training_probe/recalibrate_anchor_quality.py)で、学習用29件の各対応文章について初期TTLの勾配を計算した。初期値、順序、比率、上限、比較条件を `host/protocol.json` に先に固定した。

- ピッチ重み：`min(100, 0.5 * median(話者勾配norm / ピッチ勾配norm))`
- スペクトル重み：`min(100, 0.2 * median(話者勾配norm / スペクトル勾配norm))`
- 表現保持重み：各文章ごとに初期値から独立した話者＋anchorのAdam試行を1回だけ行い、その状態で `min(10000, 0.25 * median(話者勾配norm / TE勾配norm))`

表現保持の試行は元の較正と同じlr=`5e-5`、clip=5、row正規化で、試行後の状態は捨てる。実際の比較学習はlr=`5e-6`。初期の表現保持勾配が0のため、そのまま除算しない設計を維持した。

| 重み | 旧・単一文章の較正 | 修正後・29件の中央値 |
| --- | ---: | ---: |
| ピッチ | 97.656763 | 19.528828 |
| スペクトル | 7.582857 | 0.911539 |
| 表現保持 | 5115.300048 | 1239.606360 |

実効勾配比の中央値は、ピッチ0.5、スペクトル0.2、TE0.25。有効比の10–90 percentileは、ピッチ約0.190–1.550、スペクトル約0.041–0.653、TE約0.051–0.863で、全文章に同じ比率が成立するという意味ではない。

検証6文は較正にも更新にも使わず、3条件の学習終了後に評価した。較正はホストで行う開発時の処理であり、端末がこの29件の較正を実行したという結果ではない。端末用PTEには較正済み係数を固定して組み込む。

## 同じ29更新での比較

3条件は同じ初期TTL、29件の対応文章、seed=42の順序、lr=`5e-6`、persistent Adam、clip=5、row正規化で29更新を完了した。モデル・WavLM・DPは凍結。TTSとWavLMのstate hashが変わらないことを確認した。

評価は全条件を修正後の品質定義と再較正済みの重みで揃えた。旧報告の絶対loss値と、重みの異なる今回の絶対値を直接比較しない。

| PC上の学習条件 | 検証6文の共通平均loss | 初期比 |
| --- | ---: | ---: |
| 初期 | 0.883704 | 1.00000 |
| 修正前の混合精度品質・旧重み | 0.804586 | 0.91047（約8.95%減） |
| 修正後の品質・旧重み | 0.895326 | 1.01315（約1.32%増） |
| 修正後の品質・再較正済み重み | 0.798961 | 0.90410（約9.59%減） |

修正＋再較正の条件では、未加重のピッチ損失が初期比約17.73%減、スペクトル損失が約12.73%減、話者損失は約1.34%増だった。判定だけを直して旧重みを維持する条件は改善しなかった。1つのseedと1 epochでの比較で、統計的な優越性や聴感の改善を確定した結果ではない。

## 実際のINT8音声での比較

上記4条件から各7文、計28 WAVを、PC上の実際のsherpa INT8で生成した。初期・PC3更新・Android3更新の別試験では21 WAVを生成し、合計49ファイルを残した。sid=0、steps=5、seed=42、speed=1、ja、DP・他の9 voice slotは固定し、元のstock voice.binは変更していない。

INT8音声は、同じWavLM距離と修正版のピッチ・スペクトル距離を使い、共通の係数で音声指標を計算した。TEとanchorは含まない。学習グラフ全体のlossとは別の指標である。

| PCで29更新した条件 | INT8音声指標の平均 | 初期比 |
| --- | ---: | ---: |
| 初期 | 0.898398 | 1.00000 |
| 修正前の混合精度品質・旧重み | 0.874538 | 0.97344（約2.66%減） |
| 修正後の品質・旧重み | 0.873515 | 0.97230（約2.77%減） |
| 修正後の品質・再較正済み重み | 0.878996 | 0.97840（約2.16%減） |

再較正条件は初期より下がったが、このINT8指標では旧重みの比較条件を上回らなかった。Float学習グラフの順位を、そのまま実際のINT8推論や声の採用順位に使うことはできない。

検証6文のASR文字列は4条件とも初期と正規化後に6/6一致し、clippingは0/6文。WavLMは学習と同じモデルを使う指標で、独立した本人性の評価ではない。Praat・ASRの補助検査も、自然さや本人らしさの聴感評価を代替しない。

同じ「バッテリーは十分にあります。安心してお使いください。」の比較：

- [初期](../artifacts/ondevice-tts-20261207-anchor/host-native/initial/bright-c-battery.wav)
- [修正前・旧重みでPC29更新](../artifacts/ondevice-tts-20261207-anchor/host-native/legacy_old_weights/bright-c-battery.wav)
- [修正後・旧重みでPC29更新](../artifacts/ondevice-tts-20261207-anchor/host-native/anchor_old_weights/bright-c-battery.wav)
- [修正後・再較正済み重みでPC29更新](../artifacts/ondevice-tts-20261207-anchor/host-native/anchor_recalibrated/bright-c-battery.wav)

## 端末内の固定1文・3更新

[TeacherQualityActivity](../diagnostics/voice-learning-smoke/src/main/java/io/github/ninbyo02/lami/voicelearningprobe/TeacherQualityActivity.java)で29件の品質特徴とマスクをAndroid内で作り直した。変更のない話者特徴は、前回Androidで計算したキャッシュを、PTE・元PCM・特徴のhashを検査して再利用した。前回の品質特徴は再利用していない。今回の品質抽出と検査・回収は約6秒で、WavLMの再計算時間を含む値ではない。

Androidでcentroidを集計し、修正後の全損失・再較正係数を使う固定 `「ありがとう」` のPTEで3更新を実行した。充電・画面消灯のWorkManagerキューは3件ともSUCCEEDED。独立したAdamの照合、NaN品質入力の拒否、有声数0・有声維持率50%のnative出力の保存拒否、保存済みtargetの再要求を検査した。最後の拒否試験は、有限・非ゼロの勾配をホストC++で確認したグラフをAndroidで実行し、step=0を保持することを確認している。

Android3更新後の、修正後float64品質による検証6文の共通lossは、初期比 `1.00227`（約0.23%増）。INT8音声指標も初期比 `1.01620`（約1.62%増）だった。PCの固定1文・3更新でも改善していない。端末内試験は29文章の29更新を再現したものではない。

全体のTTL勾配精度も未達のまま。

| Android更新 | 同じ状態の修正参照に対するTTL勾配の相対L2差 |
| --- | ---: |
| 1 | 約4.023% |
| 2 | 約0.0381% |
| 3 | 約0.1563% |

3件とも `1e-4`（0.01%）条件は不合格。品質損失単体の通過と区別し、基準を免除しない。保存したjointとeagerの差も約 `7.88e-4` で、グラフ化を含む全体の数値問題は残る。3更新後のAndroidとPC対照のTTL RMS差は約 `1.81e-6` だが、小さなTTL差だけで学習経路や音声の同等性を判断しない。

3更新キューは約276秒、計算プロセスで観測したVmHWMの最大は約1,338 MiB。API35・x86_64エミュレーターでの測定で、NX733Jの実機性能・発熱・電力は未測定。ozaki2は今回使用していない。

- [Android内で3更新した比較音声](../artifacts/ondevice-tts-20261207-anchor/native/android3/bright-c-battery.wav)

## 再現と残る作業

診断アプリ・学習PTE・比較voice packだけを変更し、通常LAMIや配布声には反映していない。既存validation6は開発に使用済みで、最終テスト集合には触れていない。聴感評価は未実施。

主要手順は以下。各outputは新規にし、同じAPKで特徴抽出と学習を行う。

```sh
ANCHOR_PYTHON=/home/sato/project/lami-supertonic-voice/clone/model-port/.venv/bin/python
ANCHOR_ROOT=scripts/voice/ozaki2_training_probe

"$ANCHOR_PYTHON" "$ANCHOR_ROOT/assess_quality_port.py" --precision float64 \
  --quality-revision anchor_ac_v1 --output artifacts/anchor-reproduce/assessment
"$ANCHOR_PYTHON" "$ANCHOR_ROOT/validate_anchor_pitch.py" \
  --output artifacts/anchor-reproduce/independent-pitch.json
"$ANCHOR_PYTHON" "$ANCHOR_ROOT/recalibrate_anchor_quality.py" \
  --output artifacts/anchor-reproduce/host
"$ANCHOR_PYTHON" "$ANCHOR_ROOT/export_quality_graphs.py" \
  --assessment artifacts/anchor-reproduce/assessment --output artifacts/anchor-reproduce/quality-export
"$ANCHOR_PYTHON" "$ANCHOR_ROOT/export_full_quality.py" --quality-revision anchor_ac_v1 \
  --calibration artifacts/anchor-reproduce/host/calibration.json --output artifacts/anchor-reproduce/full-export
"$ANCHOR_PYTHON" "$ANCHOR_ROOT/export_quality_guards.py" \
  --reference artifacts/anchor-reproduce/full-export/reference.npz --output artifacts/anchor-reproduce/guards

./gradlew -p diagnostics/voice-learning-smoke --no-daemon --offline assembleDebug

"$ANCHOR_PYTHON" "$ANCHOR_ROOT/run_android_anchor_features.py" --serial emulator-5580 \
  --quality-export artifacts/anchor-reproduce/quality-export --output artifacts/anchor-reproduce/android-features
"$ANCHOR_PYTHON" "$ANCHOR_ROOT/run_android_full_quality.py" --serial emulator-5580 \
  --export-dir artifacts/anchor-reproduce/full-export --features artifacts/anchor-reproduce/android-features \
  --guards artifacts/anchor-reproduce/guards --output artifacts/anchor-reproduce/android-full \
  --session anchorfresh --dataset-name quality-anchorfresh.json
"$ANCHOR_PYTHON" "$ANCHOR_ROOT/audit_full_quality.py" \
  --android artifacts/anchor-reproduce/android-full --export-dir artifacts/anchor-reproduce/full-export \
  --output artifacts/anchor-reproduce/audit
```

話者キャッシュの再利用元は、既定では `artifacts/ondevice-tts-20261207-quality/android-features/`。新しい入力契約では別のdataset名を使い、古いcheckpointとの識別情報の不一致を回避せずに扱う。

共有INT8 rendererはホスト較正試験では `--report-name ablation.json --variants initial,legacy_old_weights,anchor_old_weights,anchor_recalibrated`、端末3更新試験では `--report-name full-quality-audit.json --variants initial,host3,android3` を使う。ASR/Praatはそれぞれ `--host-variant legacy_old_weights`、`--host-variant host3`。WavLM・音声品質指標は追加で `--quality-revision anchor_ac_v1 --calibration .../host/calibration.json` を指定する。

証跡は `artifacts/ondevice-tts-20261207-anchor/`。`host/`が較正と3条件の29更新、`android-features/`が29件の修正特徴、`android-full/`が端末3更新、`audit/`が同一状態照合。`host-native*`が28音声の比較、`native*`が端末3更新由来の21音声の比較。APKとソースは `anchor-quality-tested.apk`・`tested-source/`に保存した。

修正と再較正は確認できた。次の実装課題は、対応する複数文章をAndroid側で学習することと、実際のINT8推論で品質を評価できる形へ揃えること。全体の勾配精度、実機測定、独立した品質評価も残る。
