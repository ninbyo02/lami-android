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
