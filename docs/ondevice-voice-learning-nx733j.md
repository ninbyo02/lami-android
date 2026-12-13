# NX733J実機：音声追加学習の準備と実行制約

このページは初回接続時の記録。充電器に接続した後の検証は
[充電中の実機検証](ondevice-voice-learning-nx733j-charging.md)に記録する。

2026-12-07。NX733Jへ無線ADBで接続し、ARM64の検証用アプリを実行した。
音高・スペクトル計算の勾配照合は実機で合格した。一方、教師特徴をまとめて抽出する
Activity方式は、AndroidによるCPU使用過多の終了を受けた。1音声ずつ保存する
WorkManagerジョブへ変更し、29件を登録した。**記録時点では実機が未充電のため、
修正後の抽出ジョブは充電待ち。TTL更新3回の実機実測は未完了である。**

前段の数値・品質評価は[anchor修正レポート](ondevice-voice-learning-anchor.md)を参照。
実機が接続できたことによって、前段で未達だった勾配精度や音声品質の合格を認定していない。

## 実機で確認したこと

| 項目 | 結果 |
|---|---|
| 端末 | NX733J、SM8750、arm64-v8a、Android 16 / API 36 |
| 初期ストレージ | /dataの空き約134GB |
| 初期メモリ | MemTotal 15,515,316 KiB、MemAvailable 7,479,964 KiB |
| 実行対象 | 独立パッケージ `io.github.ninbyo02.lami.voicelearningprobe` |
| 品質計算のみの勾配 | 修正済みFFT参照との相対L2 **5.8325044e-7**、基準1e-4を通過 |
| 教師特徴の初回抽出 | 6件のmean/stdファイルを書いた後、プロセス終了。29件の完了報告は作成されなかった |
| 終了理由 | `EXCESSIVE RESOURCE USAGE` / `EXCESSIVE CPU USAGE` |
| 修正後の実機キュー | 29件登録。記録時点で先頭ENQUEUED、後続28件BLOCKED |
| 実機TTL更新・Adam保存 | 未実測 |
| 実機学習後の品質 | 未評価 |

品質計算の勾配チェックは固定音声に対する演算の照合であり、TTS全体を通る12,800個の
TTL勾配の照合ではない。この演算チェックには従来の固定係数を使う。学習本体には
train29だけで再較正した係数を使う予定であり、両者を混同しない。

## 初回停止の根拠

端末の[終了記録](../artifacts/ondevice-tts-20261207-nx733j/device/exit-info-before-fix.txt)には
次の情報が残った。

- PID 25938、importance 400、`state=empty`。
- reason 9、subreason 7。
- `excessive cpu 232060 during 300039 dur=272430 limit=25 state=empty`。
- 終了時の記録上のRSSは675MB。

途中で採取した[プロセス状態](../artifacts/ondevice-tts-20261207-nx733j/device/feature-process-status.txt)では
VmHWM 820,300 KiB（約801MiB）、CPU許可範囲0–1。
[cgroup](../artifacts/ondevice-tts-20261207-nx733j/device/feature-process-cgroup.txt)もbackgroundだった。
これは初回抽出プロセスのサンプルであり、学習本体のメモリや恒常的なCPU割り当てではない。

この失敗は、長い処理をActivity内のJavaスレッドだけに任せる実装の問題を具体化した。
Androidの[プロセスライフサイクル文書](https://developer.android.com/guide/components/activities/process-lifecycle)
でも、cached状態の処理は終了され得ることと、継続する仕事を適切な実行APIで扱う必要性が説明されている。
今回の端末記録から、重みファイルの更新自体が禁止されているとは判断できない。

## 変更した抽出処理

`TeacherFeatureQueueActivity`が29件の有限キューを登録し、`TeacherFeatureWorker`が
1音声ずつ凍結WavLMを実行する。実機用の登録では充電・バッテリー残量・空き容量の条件を使う。
PCが勾配や話者特徴を計算して端末へ返すサービスは使わない。

1件の保存結果には、入力要求の正確なバイト列、モデル、パディング済みPCM、有効PCM、
mean/stdのSHA-256を対応づける。再開時に各ファイルの大きさ・ハッシュ・有限値を検証し、
stdの非負性も確認する。検証済みの結果は再利用し、途中保存や破損した結果は計算し直す。
最後のジョブが全件を再検証して、元の順序で集約する。キュー登録後の入力要求変更は拒否する。

凍結モデルの1回のネイティブ呼び出しは、この抽出Workerでは途中停止しない。
呼び出しが戻った後に停止・充電状態を確認し、停止済みなら結果を確定しない。
学習本体で既に使っている別プロセスの即時終了方式とは異なるため、実機の抜線時の
停止遅延も今後測定が必要である。

通常のジョブへ分割しても、夜間に無制限に走り続ける保証は得られない。
Androidの[長時間Workerの文書](https://developer.android.com/develop/background-work/background-tasks/persistent/how-to/long-running)
は端末内ML処理を用途に挙げる一方、Android 16のジョブ実行枠にも言及する。
今回の修正では通常の有限ジョブを使い、実機でのスケジューリングと連続実行の成立を別途確認する。

## 修正後の検証

同じAPKの[エミュレーター統合試験](../artifacts/ondevice-tts-20261207-nx733j/teacher-worker-smoke-r2/teacher-worker-smoke.json)は合格した。

- 未充電ではジョブを待機させ、保存結果を作成しない。
- 充電後に実際のWavLM特徴を計算する。参照との相対L2はmean 3.7885e-6、std 1.3859e-6。
- プロセス再起動後、検証済みの保存結果をバイト単位で同一に再利用する。
- 壊したmeanファイルを再計算し、参照に合う特徴へ修復する。
- 登録後に変更した入力要求を拒否し、既存の正常な保存結果を保つ。

これは修正実装の統合試験であり、実機の29件完了や長時間安定性の代用ではない。
実機の[最新キュー状態](../artifacts/ondevice-tts-20261207-nx733j/android-features-jobs/teacher-queue-latest.json)と
[実行プロトコル](../artifacts/ondevice-tts-20261207-nx733j/protocol-jobs.json)を分けて保存した。
充電が検出されれば端末側のWorkManagerが教師特徴の抽出を開始できる状態である。

## 残る実測

実機での教師29件の特徴と有声マスクを参照と照合した後、固定文「ありがとう」の
充電中・画面消灯での3更新を試す。Adamの独立照合、同一TTL状態での全体勾配照合、
保存・再試行・無効入力の拒否、時間・メモリ・温度を記録する。
勾配の相対L2基準1e-4は維持する。

初回のAPK・モデル・保存済み教師音声の転送と、独立した結果照合にはPCを使っている。
利用者向けの録音・入力準備・開始操作は未実装。任意文章または複数の対応文章による
端末学習、実際のINT8音声との整合、ozaki2のAndroid利用も未実装である。
LAMI本体や本番の音声モデルは更新していない。

再実行のコマンドは[検証アプリREADME](../diagnostics/voice-learning-smoke/README.md#physical-nx733j-and-resumable-teacher-jobs)を参照。
証跡のハッシュは[レビューJSON](reviews/2026-12-07-ondevice-voice-learning-nx733j.json)に保存する。
