# 永続 Task とタスクセンター

Home のドロワーから「タスク」を開く。「端末の状態を確認」は、設定済みの推論先、優先バックエンド、ローカルモデルの設定有無を読み取る。「承認デモを作成」は、状態確認に続いて承認付きの模擬操作を待つ。端末の診断と模擬操作は `local.runtime.status` と `local.demo.confirmed-noop` で、どちらも入力は空の型。

各カードから詳細を開くと、手順の現在状態と保存済みの結果を確認できる。承認画面には保存した確認文、実行先、期限を表示する。拒否すると残りの手順を中止する。作成時に会話が存在する場合は論理リンクを保存し、カードの「関連する会話」から開ける。会話を削除するとリンクが外れ、タスクの詳細と結果は引き続き開ける。通常削除、単件の空の仮会話削除、起動時の一括整理に適用する。

## 完了履歴と削除

最後の手順が成功してから7日経ったタスクは「タスク一覧」から「完了履歴」に移り、手順と結果を引き続き開ける。元のチャットへの結果保存を待っているタスクは、保存が完了するまで一覧に表示する。表示する場所は、一覧を開いたときと表示中の毎分、端末時刻を基に判定する。

完了済みまたは中止済みのタスクは、詳細の「タスクを削除」から確認して削除できる。元のチャットの結果は標準で保持し、確認画面で選んだ場合に限り、保存済みの結果メッセージも削除する。元の依頼と会話は残る。削除時は同じ処理の再送を識別できるよう、作成元 ID のハッシュとコマンドの受理記録を保持する。

## チャットからの予定照会

チャットで「今週の予定を確認」と送信すると、`local.calendar.week` のタスクが作られ、詳細が開く。送信時点の月曜日から日曜日までの期間とタイムゾーンを保存する。端末に同期済みのGoogleカレンダーを読み取り、権限が必要なときは「権限を確認して再開」が表示される。中断後もタスク一覧から元の期間の照会を再開できる。

結果はタスク詳細と元のチャットに表示する。予定の内容はモデルに渡す会話履歴から除外する。タスクの保存上限を超える結果は一部表示と明記する。日付を絞った照会、明示的な読み上げ依頼、ライブ会話では既存のカレンダー経路を使う。

## 表示中の実行と復元

- `MainActivity` は可視期間を Runtime に伝える。標準 Android プロセスに Runtime と復旧処理が一つあり、Activity 再作成で新しい実行エンジンは立ち上がらない。タスク一覧の購読とカード表示は Room の状態を読み取る。
- 新しい手順には、作成、承認、再開、再試行の時点で取得した可視期間の識別子が必要。最後の Activity が `onStop` に入ると、その期間に受理した未開始の処理は停止する。画面を開き直した場合も「再開」が必要で、必要に応じて承認を取り直す。受理済み操作の再送で新しい可視期間を与えることもない。
- 承認待ちのまま画面を閉じて戻った場合、確認内容と期限が有効なら、その場で新たに承認できる。Provider への呼び出しに入った手順は画面を閉じたり中止したりした後でも結果を保存し、後続は止まる。OS によるバックグラウンド完遂の保証は対象外。
- プロセス終了後は、`CLAIMED` の手順と中断された読取りを再開できる。成功済みの手順と出力をチェックポイントとして使用する。未消費の承認は無効化する。書き込み相当の `DISPATCHED` に結果が残っていない場合は `UNKNOWN` と表示する。結果不明の手順に再試行、再承認、成功確定の操作は用意しない。中止を選んだ場合も結果不明の記録は残る。

## 永続化と承認

- `ChatDatabase` v17 で `agent_task`、`task_step`、`task_attempt`、`task_approval`、`task_event` を追加した。v18 は公開版とCodexのHTML履歴を含む開発版の両方のv16に対応する。会話とHTMLマニフェストを引き継ぎ、開発版には添付削除キューと会話削除に連動する外部キーを整える。タスクと会話は同じ Room インスタンスを使い、会話削除とタスクのリンク解除を同じトランザクションで行う。
- 確定した1〜3手順を順に取得する。作成元 ID の再送は、手順の順序、登録内容、プロファイル、方針が一致するときに同じタスクを返す。コマンド ID の再送は内容も照合し、画面が見た版を基に状態を更新する。取得時の試行 ID、プロセス ID、fence で遅延した結果を排除する。再試行でも手順の `operationKey` は同じ。
- 承認対象には、確定した手順と入力、方針とプロファイル、Provider と版、主体、実行先、作用、確認文を含める。作用の分類と承認要否は独立している。期限は壁時計と経過時間の両方で60秒。Provider ロックを取得してから承認を消費し、`DISPATCHED` と同じトランザクションに記録する。
- Provider 入口では可視期間、現行の方針、期限をもう一度確認する。消費後に期限を迎え、呼び出しに入っていないと確定できた場合は未適用の試行として保存し、新しい承認を用意する。Provider 呼び出しは DB トランザクションの外で行う。未適用が確認できた失敗や安全に読み直せる失敗に限り、試行回数の範囲で再試行できる。
- 全手順の完了後、別のトランザクションで完了メッセージと `finalMessageId` を同時に保存する。保存失敗時は完了状態を保持し、次回のプロセス起動時に会話への保存だけを再試行する。復元処理は音声再生を開始しない。

## 検証範囲

`app/src/test/java/io/github/ninbyo02/lami/task/` と `app/src/test/java/io/github/ninbyo02/lami/db/` のホストテストで、実 `ChatDatabase` の移行・再オープン、試行の競合、承認の失効、取消境界、結果メッセージの原子性を扱う。

完了履歴は、7日の境界、結果保存待ちと結果不明の保護、削除操作の再送、チャット結果の選択削除を検証する。 [履歴と削除のホストテスト](../app/src/test/java/io/github/ninbyo02/lami/task/TaskHistoryTest.kt)

画面テストでは、ドロワーから完了履歴を開き、選んだタスクとその結果メッセージを削除したあと、元の依頼と別の応答が残っていることを確認する。 [タスクセンターの画面テスト](../app/src/androidTest/java/io/github/ninbyo02/lami/ui/screens/task/TaskHistoryInstrumentedTest.kt)

IR、カレンダーへの書き込み、SESAME、Codex、Hermes の実行や外部システムとの結果照合は後続の実装範囲。端末内で動作する MVP で、ADK と WorkManager は未統合。

## 2026-12-16 の v18・予定照会の検証

- ホストテストでは、権限待ちからの再開、実行中にプロセスが終了した状態からの復旧、結果の一度だけの保存、モデル履歴からの除外を確認した。 [予定照会テスト](../app/src/test/java/io/github/ninbyo02/lami/task/CalendarReadTaskIntegrationTest.kt)
- Android 35 の専用エミュレーターで、チャットから端末のCalendar Providerを読み、タスクセンターと元の会話にテスト予定が表示されることを確認した。既存の日付指定・ライブ会話の照会も再試験した。 [画面操作テスト](../app/src/androidTest/java/io/github/ninbyo02/lami/ui/screens/home/CalendarReadTaskInstrumentedTest.kt)
- 2種類のv16と公開v17の検証用DBを入れて標準Debug版を起動し、v18への移行と会話、添付参照、HTMLマニフェスト、既存タスクの保持を確認した。 [移行テスト](../app/src/test/java/io/github/ninbyo02/lami/db/ChatDatabaseMigrationTo18Test.kt)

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

## Laya 意図解決との接続（2026-12-25）

[LIR-01](laya_intent_resolution_ja.md) の今週予定の限定補正は既存の CalendarReadIntent / currentWeekCalendarTask に接続する。原文、日付範囲、タイムゾーン、Task作成元、Permission/Policy/再開/結果投影を維持する。補正は新しいCapability/承認を付与しない。家電/SESAME等の永続Task化は従来どおり後続範囲。

### LIR-04/06 の読み取り専用複合Task（2026-12-25）

完全一致の「今週の予定とLAMIの推論状態を確認して」または逆順に限り、既存 CALENDAR_WEEK と RUNTIME_STATUS の2-Stepを発行する。週/zone、原文、順序をTaskPlanに固定し、同じoriginKey・policy・step descriptor・Attempt・再開・既存の承認を使用する。任意のLLM計画・別executor・書込み混在は許可しない。結果はcalendar情報を含むため混合Taskもcalendar local-only source summaryで表示し、モデル履歴から除外する。Task未利用/deferred liveでは部分実行しない。一般の複合書込みは未実装。詳細は [LIR設計](laya_intent_resolution_ja.md)。
