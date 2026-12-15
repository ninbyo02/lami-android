# 永続 Task とタスクセンター

Home のドロワーから「タスク」を開く。「端末の状態を確認」は、設定済みの推論先、優先バックエンド、ローカルモデルの設定有無を読み取る。「承認デモを作成」は、状態確認に続いて承認付きの模擬操作を待つ。登録されている機能は `local.runtime.status` と `local.demo.confirmed-noop` の2件。入力はどちらも空の型で、端末内の設定読み取りと模擬の結果記録だけを行う。

各カードから詳細を開くと、手順の現在状態と保存済みの結果を確認できる。承認画面には保存した確認文、実行先、期限を表示する。拒否すると残りの手順を中止する。作成時に会話が存在する場合は論理リンクを保存し、カードの「関連する会話」から開ける。会話を削除するとリンクだけが外れ、タスクと結果は履歴に残る。通常削除、単件の空の仮会話削除、起動時の一括整理に適用する。

## 表示中の実行と復元

- `MainActivity` は可視期間を Runtime に伝える。標準 Android プロセスに Runtime と復旧処理が一つあり、Activity 再作成で新しい実行エンジンは立ち上がらない。タスク一覧の購読とカード表示は Room の状態を読み取る。
- 新しい手順には、作成、承認、再開、再試行の時点で取得した可視期間の識別子が必要。最後の Activity が `onStop` に入ると、その期間に受理した未開始の処理は停止する。画面を開き直した場合も「再開」が必要で、必要に応じて承認を取り直す。受理済み操作の再送で新しい可視期間を与えることもない。
- 承認待ちのまま画面を閉じて戻った場合、確認内容と期限が有効なら、その場で新たに承認できる。Provider への呼び出しに入った手順は画面を閉じたり中止したりした後でも結果を保存し、後続は止まる。OS によるバックグラウンド完遂の保証は対象外。
- プロセス終了後は、`CLAIMED` の手順と中断された読取りを再開できる。成功済みの手順と出力をチェックポイントとして使用する。未消費の承認は無効化する。書き込み相当の `DISPATCHED` に結果が残っていない場合は `UNKNOWN` と表示する。結果不明の手順に再試行、再承認、成功確定の操作は用意しない。中止を選んだ場合も結果不明の記録は残る。

## 永続化と承認

- `ChatDatabase` v17 に `agent_task`、`task_step`、`task_attempt`、`task_approval`、`task_event` を追加した。既存会話のメッセージ処理と同じ Room インスタンスを使う。`chatId` は論理参照で、会話削除とリンク解除は同じトランザクションで行う。
- 確定した1〜3手順を順に取得する。作成元 ID の再送は、手順の順序、登録内容、プロファイル、方針が一致するときに同じタスクを返す。コマンド ID の再送は内容も照合し、画面が見た版を基に状態を更新する。取得時の試行 ID、プロセス ID、fence で遅延した結果を排除する。再試行でも手順の `operationKey` は同じ。
- 承認対象には、確定した手順と入力、方針とプロファイル、Provider と版、主体、実行先、作用、確認文を含める。作用の分類と承認要否は独立している。期限は壁時計と経過時間の両方で60秒。Provider ロックを取得してから承認を消費し、`DISPATCHED` と同じトランザクションに記録する。
- Provider 入口では可視期間、現行の方針、期限をもう一度確認する。消費後に期限を迎え、呼び出しに入っていないと確定できた場合は未適用の試行として保存し、新しい承認を用意する。Provider 呼び出しは DB トランザクションの外で行う。未適用が確認できた失敗や安全に読み直せる失敗に限り、試行回数の範囲で再試行できる。
- 全手順の完了後、別のトランザクションで完了メッセージと `finalMessageId` を同時に保存する。保存失敗時は完了状態を保持し、次回のプロセス起動時に会話への保存だけを再試行する。復元処理は音声再生を開始しない。

## 検証範囲

`app/src/test/java/io/github/ninbyo02/lami/task/` と `app/src/test/java/io/github/ninbyo02/lami/db/` のホスト単体テストで、実 `ChatDatabase` の移行・再オープン、試行の競合、承認の失効、取消境界、結果メッセージの原子性を扱う。標準 Debug のコンパイルとアセンブルの結果は作業ログに記録する。端末での OS 終了、画面操作、音声再生は今回の検証範囲外。

IR、カレンダー、SESAME、Codex、Hermes の実行や外部システムとの結果照合は後続の実装範囲。ADK や WorkManager を追加せず、既存の実行経路から独立したローカルの MVP とする。

## 2026-12-14 のホスト検証結果

main `7d55ce0d44f0d94f9b4fc389b84ae1313c23dc83` を基準に、JDK 21、Gradle 8.13、既存 SDK と依存キャッシュで次を実行した。

| 検証 | 結果 |
|---|---|
| `:app:compileStandardDebugKotlin` | 成功 |
| `:app:assembleStandardDebug` | 成功、APK生成 |
| `:app:testStandardDebugUnitTest`（下記対象） | 19クラス・95件成功、失敗／エラー／スキップ0件 |
| Room schema 16 | KSPで生成。既存13・14・15は元の内容とバイト単位で一致 |
| 差分の空白検査 | `git diff --check` 成功 |

Task／復旧／承認／Runner／Runtime／v15移行の新規テストは33件。実行対象は `io.github.ninbyo02.lami.task.*`、`io.github.ninbyo02.lami.db.*`、`MainActivityStartRouteTest`、`navigation.RoutesTest`、`ChatRepositoryEmptyTempCleanupTest`、`ChatRepositoryAutoTitleTest`、`assistant.AssistantEntryActivityTest`、`assistant.AssistantInvocationSourceContractTest`、`assistant.AssistantSubmissionWiringTest`、`assistant.AssistantModelOverlapContractTest`。

Gradle共通オプションは `--offline --no-daemon --max-workers=2 -Dorg.gradle.jvmargs="-Xmx4096m -XX:MaxMetaspaceSize=1024m -Dfile.encoding=UTF-8" -Pkotlin.compiler.execution.strategy=in-process -Plami.allowMissingQairt244Jni=true`。最後のプロパティは既存の非NPU標準Debug検証用設定で、端末の設定変更ではない。

移行試験では、元のv15 JSONに省略されたnullable情報を実際のDDLと照合し、JSONの省略値をfalseとして扱う。数値・文字列・NULLを混在させるseed値には `List<Any?>` を明示した。移行後の全列の値・型・旧テーブルDDLの一致検査は維持している。

実機・エミュレーター・ADB・インストールは実施していない。Releaseビルド、全機能のテスト、NPU/GPU推論、実際の外部操作を検証したものではない。
