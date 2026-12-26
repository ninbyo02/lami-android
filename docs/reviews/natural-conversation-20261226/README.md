# LAMI自然対話プロンプトの実生成評価（2026-12-26）

## 方針
人格の中立性、既存の権限・承認・記憶方針を維持しつつ、用件を要求する接客調や不要な質問を減らす。返答は固定文ではなくLLMによる生成とする。ユーザーとの関係や好みを自動記憶・変更する機能ではない（Nurture-First Developmentの記憶/承認境界を維持する）。

## 検証構成と範囲
- 元のブランチ: origin/future acb3ce2a53ac410829cd80a4fbca3605abd60658。
- Android 15、専用の読み取り専用AVD `LAMI_API_35`、ローカル診断アプリ。物理端末は使用していない。
- 生成: Desktop PC X870E-PLUS / Ollama ローカル `gemma4:e4b`。外部の有料APIは使用していない。
- まずエミュレータの既存RemoteStreamingProbeReceiverからOpenAI互換テストプロキシに接続し、各候補のsystem指示を差し替えて実モデル出力を取得。回答はスタブではない。
- 通常の挨拶等: temperature=0.3、top_k=40、top_p=0.9、seed=42、think=false、num_ctx=4096、num_predict=256。第3案以降、長い数学/学習依頼は512に増やして再評価したため、初期案の長文完了率との直接比較はしない。追加の未見9項目はseed=17。
- 元の設定の予備1回 + 比較11項目×8条件 + 第3～7案の追加9項目×5条件 = 134回。
- さらに最終APKの通常チャットを3セッション×4ターン実行。プロキシはアプリが送ったsystem/user/assistantの全履歴をそのまま実モデルに渡す（system指示の上書きなし）。モデル選択とサンプラーは検証用に固定し、SSEとしてストリーミング。UIから送信しRoomに保存されたユーザー/アシスタントの状態、対応する発言、非空の完了応答を計12件確認。

## 比較（基本5件: おはよう・こんにちは・ただいま・ありがとう・おやすみ）

| 条件 | 不要な質問/用件確認 | 課題 |
|---|---:|---|
| baseline（通常チャットのsystemなし） | 4/5 | 接客的な支援申し出、ただいまへの誤反応 |
| p1（先の長い自然会話ポリシー） | 3/5 | 接客表現と質問が残る |
| p2（短縮） | 2/5 | 同様 |
| p3（具体例追加） | 1/5 | こんにちはへの朝の挨拶、支援申し出 |
| p4（短い挨拶への追加指示） | 1/5 | こんにちはへの不要な用件確認 |
| p5（挨拶専用指示） | 0/5 | 接客的な敬語、雑談での支援申し出 |
| p6（柔らかい応答の指示） | 0/5 | こんにちはへの朝の挨拶 |
| p7（発言の種類に応じた指示） | 0/5 | 帰宅時の返事の選択、温度感覚を暗示する表現などに余地 |

p7は追加の社交4項目（おはよー、こんばんは、行ってきます、またね）でも不要な質問なし。2+2=5に対して4と訂正、数学依頼はx=±2と途中式を回答、挨拶に依頼が続く場合は通常の質問として応答することも確認した。測定は限定的で、全モデル/全入力への一般化を保証しない。

## 実装
- `NaturalConversationPolicy`: 通常サーバーチャットのsystem指示。挨拶・感謝・別れの全体一致のみ、種類を示す短い指示を選択する。返答自体の定型テンプレート、削除フィルタ、追加LLM呼び出しは導入しない。
- 明示的systemロール、Codex、添付メディア、検索/天気等の取得文脈付きリクエストは今回の通常チャット方針で置き換えない。挨拶と依頼が混在する入力も短い挨拶に縮退させない。
- 既存のLiveConversationおよびLiteRT-LM Conversation Policyへ共通GUIDANCEを追加。ただし今回は音声/TTS・実機CPU/GPU/NPU・モデル固有ネイティブテンプレートの品質検証ではない。
- システム指示が追加される通常リクエストのトークン予算テストを更新し、役割・元のユーザー内容・承認済み送信先・特化リクエスト保持を検証した。

## 最終ビルド・UI検証
- ソース: `915cc0893`。
- StandardDebug専用エミュレータAPK: SHA-256 `11f875e2638c202645e462cb8f1bae702be31fc793092a9eb8146417856fd0c6`。
- テストAPK: SHA-256 `35d2f4471e535d290464518508dadfe65a42d35bbf62acd0219446ced5f696aa`。
- `git lami-device probe-install` の端末照合成功。
- Gradle `assembleStandardDebug` / `assembleStandardDebugAndroidTest` / 関連単体テスト: BUILD SUCCESSFUL。41件すべて合格（NaturalConversationPolicy 5、LocalConversationPolicy 3、LiveConversationInference 10、OllamaViewModelConnectionFailure 23）。
- `NaturalConversationEmulatorInstrumentedTest.realConversation`: OK (1 test)、12ターン完了。
- 全PR CI/Lintおよび配布ビルドは未実行。実機へのインストールはしていない。作業中のディスク残量がローカルCI規定の25 GiBを下回ったため、空き容量閾値を変更して強行しない。

## 証跡
- [transcript.jsonl](transcript.jsonl): 各生成の実際のsystem/user/assistantメッセージ、モデル応答、終了理由とプロキシ内時間。最後の12レコードは実UIからのpassthrough送信。時間はプロキシ/固定モデル条件の測定であり端末ローカルTTFTではない。
- [emulator-instrumentation.txt](emulator-instrumentation.txt): AndroidJUnitRunnerの完了結果。
