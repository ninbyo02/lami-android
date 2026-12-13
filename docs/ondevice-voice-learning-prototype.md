# Android内での音声学習・1回更新の試作

2026-12-07。充電中に時間をかけて進める方針に基づき、[50回のホスト検証](ozaki2-voice-training-longitudinal.md)から、Android内での実行確認へ進めた。

**Androidエミュレーター内で、教師音声からの勾配計算、話者パラメータの更新、保存まで実行できた。ただし元のPC学習との勾配一致条件は不合格。製品への採用や音質改善の確認とは区別する。** NX733Jは未接続のため、実機の性能・発熱・安定性は未測定。ozaki2のGPU/NPUはこの試作には接続していない。

判定と証跡は[集計JSON](reviews/2026-12-07-ondevice-voice-learning-prototype.json)。実行・保存の成功と、数値条件の不合格を別のフラグで記録している。

実装は[独立した診断アプリ](../diagnostics/voice-learning-smoke/README.md)。通常のLAMIと別パッケージで、既存のアプリ・声・ONNXを変更しない。モデル配置には開発用ADBを使ったが、勾配、Adam更新、保存はAndroidプロセス内で実行する。ホストへ計算を依頼する処理やネットワーク権限はない。

後続の[詳細検証](ondevice-voice-learning-refinement.md)では、勾配差の主因を4点の分岐変化へ絞り、固定音声での中断・再開、二重更新の防止、充電条件の確認まで追加した。以下は最初の1回更新時点の記録として保持する。

## 今回動かした学習

- train分割の `usual-thanks`、発話「ありがとう」の教師音声1.44秒・24 kHzを入力。通常Trialで保存済みの生成PCMを使用。
- 元の浮動小数点Supertonicを5段で合成し、凍結WavLMの平均・標準偏差による話者損失と初期TTLへの正則化を計算する。
- 更新対象はTTL 12,800値のみ。合成本体、WavLM、DPを学習しない。
- AndroidのExecuTorch 1.4 TrainingModuleで順伝播・逆伝播を実行。Java側で勾配clip=5、Adam、TTL各行の単位ノルムへの投影を実行する。
- 更新値とAdamの一次・二次モーメント、step=1、SHA-256をアプリ専用領域へ一時ファイル経由で保存する。

元の品質目的のうち、ピッチ、スペクトル、テキスト表現保持、train29話者重心は未移植。固定の1文、latent形状、教師音声長を使う機能検証であり、任意の録音・文章をそのまま受け取る実装ではない。入力の音声値は実行時に渡すが、現在の文章と形状は学習ファイルへ固定している。

## 演算対応と数値結果

ONNX変換器のshape/padding等を観測して固定し、元の計算との差を検査した。ExecuTorchの1次元畳み込みの逆伝播が未対応だったため、凍結重みの入力勾配456箇所を随伴の順伝播畳み込みに変換。負のpadding 1箇所は切り出しへ変換した。畳み込み8条件とpadding 4条件の小規模検査を通過し、実際の全グラフでも置換前後を比較した。

| 比較 | 勾配の相対L2差 |
| --- | ---: |
| shape等を固定した後／元のeager計算 | 0.0000411% |
| 学習用の結合グラフ生成後／元のeager計算 | 0.0834546% |
| 畳み込み・padding置換後／置換前の結合グラフ | 0.0001050% |
| ホストC++／置換後のTorch結合グラフ | 0.314729% |
| Android x86_64／元のeager計算（最初の試行） | 1.369293% |

元のeager計算に対して相対L2差≤`1e-4`（0.01%）という精度条件は満たしていない。C++と結合グラフの一致条件も不合格。閾値を緩めて通過扱いにしていない。更新と保存が動いたことから、元と同じ学習品質になるとは判断しない。

ExecuTorchの学習機能は実験的で、今回使った1.4のportable畳み込み逆伝播は非転置2次元に限られる。[公式の学習README](https://raw.githubusercontent.com/pytorch/executorch/v1.4.0/extension/training/README.md)、[対象カーネル](https://raw.githubusercontent.com/pytorch/executorch/v1.4.0/kernels/portable/cpu/op_convolution_backward.cpp)。変換は診断スクリプト内で行い、インストール済みライブラリのソースは改変していない。

## Androidで確認した保存と資源

API 35・x86_64、8 GiBを割り当てた読み取り専用AVDで測定。以下は最初の学習率`5e-5`の実行値であり、NX733Jの予測値ではない。

| 項目 | 結果 |
| --- | ---: |
| 学習用PTE | 653,211,648 bytes（約623 MiB） |
| ロード開始から順伝播・逆伝播の終了 | 120.400秒 |
| 同開始から更新・保存・照合まで | 120.428秒 |
| プロセス最大常駐メモリ VmHWM | 1,449,562,112 bytes（約1.35 GiB） |
| 保存するTTL＋Adam状態＋ヘッダ・hash | 153,648 bytes |
| AndroidのAdam更新と同じ勾配を使ったTorch更新のRMS差 | 3.69e-9 |

実行中のネイティブTTLを書き換え、読み戻しとのバイト一致を確認した。PTE自体のSHA-256は前後一致する。checkpointはAndroid内とホストの両方でhash・TTLを確認し、ホストではAdamのモーメントも独立照合した。checkpointを読み込んで次の学習を継続する機能は、まだ実装・検証していない。

## 1回更新後の学習目的

保存されたAndroid更新を元のPCのeager計算で読み取り専用評価した。学習率`5e-5`では損失が2.180464から2.204065へ増えた。元のeager勾配による同じ更新でも2.204089へ増えており、Androidの差だけを原因にはできない。

同じtrain音声と保存済み勾配で学習率を調べると、`1e-5`と`5e-6`ではこの損失が低下した。`1e-6`では低下しなかった。小さくすれば単調に良くなるとは仮定しない。この調査に開発検証6文やtest分割を使っていない。1件での改善は、音質・一般化・連続更新の品質を保証しない。

続いて学習率`5e-6`をAndroidの実行時設定として渡し、同じPTEを再実行した。勾配、更新、保存まで約107.59秒、VmHWMは約1.36 GiB。保存した値を同じPCの目的関数で評価すると、2.180464から2.175353へ低下した。元のeager更新では2.175328。両更新のTTLのRMS差は`5.86e-7`だった。Adamの独立照合とcheckpoint照合は通過したが、元の勾配との約1.37%差は変わらず、数値精度の判定は引き続き不合格。

## 充電中に使うための残りの実装

まずCPU経路の数値差と複数回更新の安定性を調べ、固定shapeを複数の録音・文章へ広げる。その後、学習率を含む学習設定、入力の進行位置、乱数状態、モデルの識別情報も保存し、プロセス再起動から更新を継続できるようにする。現在のcheckpointは1回診断専用である。

自動実行にはWorkManagerの充電条件を使い、短い単位で保存・終了できる構成を想定する。充電条件が外れるとworkerは停止対象になる。長時間workerにもAndroid 16以降はjob quotaがあるため、充電中なら無制限に走るとは扱わない。[充電条件と停止](https://developer.android.com/develop/background-work/background-tasks/persistent/getting-started/define-work)、[長時間workerの制約](https://developer.android.com/develop/background-work/background-tasks/persistent/how-to/long-running)。このスケジューラーは今回の診断アプリには含めていない。

実機接続後に、短い音声でRAM、所要時間、発熱、中断と再開を測る。ozaki2はそのCPU基準を保ちながら重い行列積から限定して比較する。再生用INT8での評価も必要で、[ピッチ差の切り分け](ozaki2-voice-training-pitch-diagnosis.md)では同じ入力でもFP32とINT8で高さの変化量が異なることを確認した。

生データは `artifacts/ondevice-tts-20261207/`。`speaker-export-static-v11/` が使用した学習グラフ、`android-smoke-v11/` が最初のAndroid更新、`android-update-audit-v2/` が更新・Adam状態の照合とtrain内での学習率調査。途中で停止した試行も別ディレクトリに残している。

学習率を下げた実行は `android-smoke-lr5e-6/`、その保存値の評価は `android-update-audit-lr5e-6/`。両実行の教師入力とPTEは同一であり、元の結果を上書きしていない。再現時にスクリプトが精度条件で非ゼロ終了するのも、今回の不合格を反映した挙動。
