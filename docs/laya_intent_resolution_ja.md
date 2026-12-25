# Laya 意図理解・音声認識誤変換補正（LIR）

2026-12-25。SAD §18 の Laya AUTO、Spark Specification、Agentic Runtime Roadmap、LTES、Memory Architecture と整合する拡張。Core Four は変更しない。Laya は Spark 配下の意図解決・分類を支援する技術であり、独立した Core や実行権限の所有者ではない。

## 責務と契約

確定したユーザー入力（テキスト、ASR final）→ Laya Intent Resolver → Primary Spark / 既存ルーティング → 型付き Capability/Provider 解決（CPRS）→ Policy / Approval → LTES / LWI / 既存 executor → 結果・Task/LSD。推論先の選択（AUTO）とは別の判断。未確定 ASR、TTS、画面内文字、Tool Result、過去会話・モデル出力を新しい操作指示として扱わない。否定、引用、疑問、仮定、複数操作、日時、数量、対象不明を削除・推測して命令に修復しない。

LIR-01 の提案は original、canonical、registered target id/name/category/revision、rule ID を持つ。確信度は数値化・校正していないため、既知規則への完全一致という根拠だけを利用する。提案は許可ではなく、Unknown / NeedsTarget は送信しない。既存の直接操作・予定照会・過去会話に対する回帰を避け、修復した家電依頼は現在の登録済みの型付き操作だけに接続する。未知ボタンや未登録機器へは生成LLM・別Providerで自動フォールバックしない。既存の通常会話として扱う入力は変更しない。

## LIR-01 実装範囲

- Android 純 Kotlin の LayaIntentResolver：全文一致の限定辞書、明示された対象名/カテゴリ、語の表記正規化、単一対象・revision・IDの検査。既存の照明「全頭→全灯」、エアコン「風量台→大」の限定補正は維持。新規例「照明を転倒して」→点灯、「書斎照明のスイッチを切って」→消灯、「テレビの電源を入れといて」→ON。単なる「ライト」はスマホLEDと混同するため新規補正の汎用別名にしない。
- RemoteControlConversationPolicy（チャットとライブで共有）で修復候補を取得し、検証済みの照明ボタンまたはテレビ電源方向と対象が一致する場合だけ Operation にする。原文は会話履歴および再検証に保持。Laya の家電分類が有効な場合は canonical を使った既存 DEVICE_ACTION ゲートを維持（OFF/OBSERVE の意味を変更しない）。未対応・複数候補・添付・未検証信号では修復ルートから送信しない。
- InlineRemoteControlConversation の現行カタログ、権限、前景、取消、送信前再検証を維持。テレビは原文から補正を再計算して型付き引数と照合し、電源トグルの状態確認・明示承認は維持する。照明も既存の原文からの再計算と信号意味検証を通る。送信受付を物理的な状態確認と同一視しない。
- 今週の読み取り専用予定の全文一致（「今週の予程を確認して」「今週の予定を各人して」「今週のスケジュールをチェックして」）を既存 CalendarReadIntent → CalendarReadTask / TaskRuntime へ接続。原文はTaskの作成元・履歴に保持し、確定した日付範囲/タイムゾーン、権限待ち、再開、結果永続化、既存ライブ経路を変えない。DB migration や新しい Task executor は不要。
- 既存の NPU 五分類の学習・量子化・ABI、ASRモデル/認識エンジン、音声の送信先、AUTO 許可、Code Mode サンドボックスを変更しない。#3044 のスマホLED、#3045 の AUTO / Code Mode、SESAME 認証、PC/家電その他の Capability への展開は別段階であり、本PRでの統合済みとは扱わない。

## 次段階

LIR-02: ASR adapter の final/N-best と信頼度（利用可能な場合のみ）、対象/操作ごとの対立候補を比較する。辞書・ユーザー提供の読み方/別名は Memory Manager による明示確認、Profile分離、出典、削除/忘却、版付きで管理。未知や衝突は質問する。文脈の代名詞は対象の確定・有効期限・会話所有者を検証し、無条件で前ターンの操作を継承しない。
LIR-03: 小型ローカルLLM/NPUによる候補抽出、校正済み確信度、意図・対象・操作・値・否定の独立検証。低リスクと高リスクの別閾値、解錠・削除・外部送信等は補正のみで実行せず再確認/認証。モデル出力は未信頼提案。サーバー推論は既存AUTOの個別許可/送信確認を維持し、失敗時の無断クラウド送信/課金を禁止する。
LIR-04: Capability registry と Intent Proposal の共通型、Task/Step/Approval/Attempt/LSDの相関、必要な場合のみTask化。Code Modeは承認済み Capability を扱う実行adapter、Master Coderは開発専用。スマホLED、SESAME、PC起動等は個別の対象・リスク・前景・認証・結果確認を含むadapter評価後に接続。iOS と Android の共通 domain 型に分離し、推論/ASR/OS adapter差し替えを可能にする。

## 受入条件と評価

誤変換・言い換えごとに原文/期待対象ID/操作/結果を固定した日本語評価セットを作る。否定、同音異義、引用、質問、複数対象、未登録、期限/取消、権限OFF、古いrevision、不正提案を含む。評価指標は intent exact match、slot exact match、実操作成功率、誤実行率（危険操作は0件をリリース条件）、確認率、ASR誤り種別、p50/p95遅延・電力・オフライン率。疑義は「未解決」として計上し、成功に含めない。ルールのみ、現行Laya、ローカルLLM支援を同一fixtureで比較する。実際の誤変換は利用者同意・匿名化の上で収集し、認証情報・生音声の恒久保存を前提にしない。
LIR-01 ホストテストは完全一致と拒否、通常/ライブ経路、未検証/曖昧登録、模擬送信権限・catalog変更・テレビ確認、予定Taskの型/期間/原文を検証する。CI結果は対象PRに記録する。音声認識実測、NPU分類精度、実家電・スマホLED動作、電力・応答速度および全Capabilityへの展開は別の受入ゲート。

## LIR-02〜06 詳細設計と段階ゲート（2026-12-25）

| 段階 | 実装・受入 | 残りのゲート |
|---|---|---|
| LIR-02 ASR evidence | Android端末内 SpeechRecognizer に最大3候補を要求。確定した1発話、または単一commit済みsegmentの候補のみを比較。原順位・提供されたconfidenceは発話内メモリに限定し、数値で許可しない。照明/TV等の完全な単一操作候補で対象・方向・否定等の不一致を検出したら言い直し。第2候補を自動採用しない。短い異表記「電気を転倒して」「テレビをつけといて」は登録済み単一対象と検証済み操作のみに接続。 | sherpa/HAASのN-best有無・複数segmentの完全発話候補、実音声コーパスでの認識/確認率、端末の認識器互換性。 |
| LIR-03 local review/model | 既存NPU分類器（OFF/OBSERVE/LIGHTINGのモードを維持）にcanonicalを渡す前と実行直前にrawから型付き操作を再生成し、対象ID、revision、操作引数、catalog、canonicalを照合。不一致はモデルにも実行にも渡さない。モデルのDEVICE_ACTIONは実行承認でない。 | 小型LLM候補生成は別adapterとして明示選択・失効/cancel・既存推論アービタ下で実装。モデル出力は固定schemaの既存候補ID/slotのみ（任意文字列や未登録Capabilityは拒否）。候補生成だけで操作しない。未知/矛盾は確認、confidence校正はheld-out corpusを用いる。実NPU精度・速度測定未実施。 |
| LIR-04 Capability integration | typed appliance再照合、read-only calendar/runtime-statusを既存TaskCapabilityのみにmap。TaskPolicy/Approval、foreground、cancel、Attempt、revision、idempotency、ローカル履歴除外を維持。 | flashlight #3044、AUTO/Code Mode #3045 は未mergeの並行PR。PC/SESAME/ロボット/MCPは各registry/adapter登録後、明示対象・認証・許可・結果／不確定時の確認を個別検証。外部/有償フォールバックなし。 |
| LIR-05 personalization | 現在は既存のユーザー登録機器名を完全一致で利用、汎用カテゴリとの衝突は拒否。 | Memory Managerのaliasレコード（profileId、targetId/revision、alias、provenance＝user-confirmed、created/expiry、version、revoked）と明示登録・一覧/訂正/忘却UIを実装。ASRや履歴から自動的にaliasを永続化しない。衝突時は候補提示、profile変更/削除/期限切れは無効。ユーザー同意なしに生音声を保存・学習・外部送信しない。 |
| LIR-06 compound/context | 初期対応は「今週の予定とLAMIの推論状態を確認して」及び逆順の完全一致。既存の2個のread-only TaskCapabilityで順序を保持し、日付/zone・rawを固定。既存TaskRuntimeがない経路（deferred liveを含む）は未実行の旨を返し、片方だけ実行しない。混合結果もカレンダーのlocal-only履歴型でモデル履歴から除外。 | 物理複合操作・省略/代名詞は同一chat/session/profile、明示的に成功が確認された対象revision、有効期限、取消、候補衝突の検証を導入してから。条件分岐・並列・高リスク・不可逆操作は全Stepの検証と既存Approvalを経由。 |

境界: ASR候補は認識器固有の出力で、Layaの認識結果を承認・状態確認に転用しない。partial/複数segmentの候補は束ねない。既存認識器が候補を提供しない場合は従来の単一文字列経路を維持。候補の比較は現在範囲の完全な発話形に限定し、一般的なASR誤りや全Capabilityの意味判定を保証しない。Android/将来iOSのASR adapterは同じ evidence 契約で、OS権限とは独立。LIR-06のTaskPlanはカレンダー1件＋runtime-status1件のみ、順序と原文の一致を独立検証、書込み混在を拒否する。calendar結果は単独/混合ともCT/モデル履歴に渡さない。新規DB migration、別Taskランナー、独立Coreは作らない。

目標値（未測定）: 登録済み操作のintent/target exact match 99%以上、誤変換fixture 95%以上、ルール判定 p95 50ms以下、ローカル候補推論 p95 1s以下（負荷/機種別に測定）、危険な無承認実行0件。確認率・誤拒否・ASR候補なし率も分母を明示し、低確信度を強制実行して成功率を上げない。評価fixtureには同音・異表現・同名/類似対象、否定、引用、数値、日付、複合、異profile、権限解除、古いrevision、操作途中取消、再開、二重送信を含める。ホストCIと実機/エミュレータの受入は別。前段の実機停止/承認条件を遵守する。
