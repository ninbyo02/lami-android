# MCP 接続 MVP と Google Workspace AI Tools Addendum 対応

## 初回実装の範囲

Home → タスク → **MCP 接続（試験）** から、利用者が HTTPS で接続先を指定し、
ツール一覧・入力スキーマを取得し、引数 JSON と送信先を確認して一度だけ実行する。
汎用サーバーは MCP 2025-11-25 / 2025-06-18 / 2025-03-26 の Streamable HTTP、
JSON・POST 応答 SSE に対応する。Google の接続先は公式資料記載の self-mode に固定する。
自動で REST、非公式 CLI、第三者コネクタへフォールバックしない。

Google Drive / Docs / Sheets / Calendar の対応ツールのうち、明示的な許可リストのみを提供する。
検索・照会と、create_file / update_doc / update_values / create_event は
self-mode で提供される場合に限り、利用者が引数を確認して実行できる候補とする。
共有・削除・大量処理やサーバーから追加のユーザー確認を求められる操作は対象外。
汎用サーバーの効果は未検証として扱い、readOnlyHint を権限の根拠にしない。

## 安全性と運用制約

- Google は AI エージェント用 OAuth クライアントから発行した短期アクセス
  トークンを利用する。Google Cloud の対象 MCP API 有効化、OAuth 同意、必要最小限の
  スコープ、管理者ポリシーが前提。現版は開発者向け手動トークン入力のみ。
  OAuth の初回同意・リフレッシュ・失効はアプリで管理しない。
- Google の self-mode は Google が提供している正式な代替エンドポイント。
  承認が必要なツールを利用可能にするための別経路は作らない。サーバー要求を受けた場合は失敗で終了する。
- HTTPS・リダイレクト禁止・自動リトライ禁止・応答の ID 検証・サイズと時間上限。
  Google 公式アドレスを汎用設定から呼ぶことを防ぐ。任意の HTTPS プロキシが
  Google に接続しないことを機械的に判別するものではないため、ユーザーには禁止を明示。
- 承認は接続先、ツール名、正規化された引数と結び付き、60 秒以内に一度消費する。
  通信切断時や結果不明時に自動再実行しない。既にサーバーに送信した操作は、
  切断・キャンセル後にも完了することがある。
- タスク画面の一時セッションとし、トークン、引数、ツール定義、取得結果を
  Room、DataStore、SavedState、会話履歴、ログ、ベクトル DB、モデル入力へ保存しない。
  15 分以内、切断、画面終了、Activity 停止で画面上のデータ・資格情報を破棄する。
  JVM 管理メモリから即時に物理的に消去される保証ではない。
  画面は SecureFlagPolicy.SecureOn を指定する。
- MCP と Google への接続の解除はローカルセッションを終了する操作。
  Google OAuth 同意を取り消すには Google アカウント側でアプリ接続を解除する。
  セッションのサーバー側 DELETE、標準 OAuth、form elicitation は次段階。
- Google データによる学習、蒸留、評価データセット、体系的収集を行わない。
  アプリ内でモデルに渡さず、自動ポーリング、バックグラウンド処理、無人実行を行わない。
- Google API の利用量・課金・スコープや Google 審査に関しては実環境で別途確認が必要。

## 今後の実装

1. Google Cloud 側の agentic OAuth クライアント作成、Android のユーザー委任 OAuth
   フロー、資格情報保護、失効・接続解除への対応。
2. MCP form elicitation の実装。Google 側の承認要求を表示してユーザーが応答する。
   確認省略や保存済み承認の自動利用はしない。
3. 汎用 MCP 2026-07-28 プロトコル、専用認証 discovery、セッション終了・再接続、
   resources/prompts と server-to-client 要求の対応は別途設計する。
4. Task Center の永続実行・LLM からのツール選択へ拡張するには、機密データを
   永続承認・結果・操作ログに含めず、承認したタスクの期間に限定する別の設計が必要。
   本版は Task Center に入口を追加するが、永続 TaskRunner には接続しない。
5. 既存の Android Calendar Provider によるカレンダー経路は変更していない。
   Google の新規約との適用関係の確認と、実際の OAuth / MCP 照会・登録を検証した後に移行する。
   適合性が不明な接続先を代替手段として使用しない。
6. Google Workspace の技術的規約適合・本番利用・審査完了はこの MVP では主張しない。

## 公式参照先（2026-12-17 確認）

- https://workspace.google.com/terms/ai-tools/
- https://developers.google.com/workspace/guides/quota-usage-tiers
- https://developers.google.com/workspace/guides/configure-mcp-servers
- https://developers.google.com/workspace/guides/mcp-server-tools
- https://developers.google.com/workspace/drive/api/guides/configure-mcp-server
- https://modelcontextprotocol.io/specification/2025-11-25/basic/transports
