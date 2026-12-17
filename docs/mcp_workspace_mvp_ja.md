# MCP 接続と Google Workspace AI Tools Addendum 対応

## 利用方法（第1～第3段階の実装）

- Home → タスク → **MCP 接続（試験）** から接続を開始する。
- チャットの明示的な指示（例：`MCPでGoogleドライブを開いて`、`/mcp Google Calendar`）
  でも接続画面へ移動する。指示は通常のチャット履歴やモデルに送らない。
  明示的な読み取り依頼（例：`MCPでGoogleドライブ「資料」を検索`、
  `MCPでGoogleカレンダーの今日の予定を確認`）ではツールと引数候補を提示する。
  候補は固定ルールで生成し、取得した許可リストに存在する場合だけ表示する。
  候補の自動実行・モデルによる判断は行わない。
- 汎用サーバーは MCP 2025-11-25 / 2025-06-18 / 2025-03-26 の Streamable HTTP と
  JSON・POST SSE に対応する。汎用接続画面から 2026-07-28 stateless MCP も選択できる（tools/list、tools/call のみ）。Google Workspace は固定の公式 `/mcp/v1` を使用し、
  2026-07-28 stateless MCP の各要求にプロトコル、クライアント情報、form elicitation capability を付ける。
  2026年版には Mcp-Method /（ツール呼び出し時）Mcp-Name ヘッダーを付与する。
  REST・非公式 CLI・別の Google エンドポイントには自動フォールバックしない。
- Google Drive / Docs / Sheets / Calendar は許可リストとサーバーから返ったツール一覧の
  共通部分のみ提供する。共有・削除・大量収集は対象外。汎用ツールの効果は未検証とする。
- 読み取り専用が初期値。書き込みモードでは使用サービスに応じた権限を別途同意し、
  認証済みの状態から明示的に接続する。ツール、接続先、引数を確認し承認して1回実行する。
- Google が追加承認を要求した場合、サーバーの確認内容を提示する。
  「今回のみ許可」または拒否を選択し、元の引数と不透明な requestState をそのまま送る。
  永久許可を提示・保存・自動選択しない。タイムアウトや不明な承認形式では停止する。

## Google Cloud の設定（運用者が実施）

1. 専用のAndroidアプリIDを使うWorkspace版をビルドする。Standardの場合は
   `./gradlew :app:assembleStandardDebug -Plami.workspaceMcpOAuth=true` で
   `io.github.ninbyo02.lami.workspacemcp` になる。Gmail、Drive、Tasksのスペース連携には通常版の
   Android OAuthクライアントを使う。汎用HTTPS MCPは両方のビルドから利用できる。
   [GoogleのOAuthクライアント設定](https://developers.google.com/workspace/guides/configure-mcp-servers#rejected_requests_from_user-delegated_oauth_clients)
2. Google Cloud プロジェクトで利用するWorkspaceのMCPサービスと製品APIを有効にする。
   同じプロジェクトでWorkspace版の実際のアプリIDと署名証明書SHA-1をAndroid OAuthクライアントに登録し、
   AIエージェント用の指定を有効にする。開発署名と配布署名に応じて設定する。
3. テストユーザー、組織の管理者ポリシー、対象スコープの審査・API 利用条件を確認する。
4. Android の Google Play services Authorization API で認証する。
   対象サービスと読み取り/書き込みに限定したスコープを要求し、付与不足なら接続しない。
   Drive 書き込みは drive.file の対象ファイルに限定されるため、全ファイル更新は保証しない。
5. セッション終了時、取得トークンを破棄し Play services のキャッシュ消去を要求する。
   Google 側の OAuth 許可そのものの取消は画面から開ける Google アカウント接続管理で行う。
   LAMI は refresh token を取得・保存せず、バックグラウンドで更新しない。

## 安全性と運用制約

- HTTPS・リダイレクト禁止・自動リトライ禁止・応答 ID 検証・サイズと時間上限。
  Google 公式アドレスを汎用設定から呼ぶことを防ぐ。任意の HTTPS プロキシ経由の
  Google Workspace 接続を禁止する旨を利用者に明示する。
- 承認は接続先・ツール名・正規化された引数と結び付き、60秒以内に一度だけ消費する。
  Google の承認も60秒以内、最大3回。通信エラー時や結果不明時に自動再実行しない。
  既にサーバーに送信した操作は切断・キャンセル後にも完了する場合がある。
- トークン、引数、ツール定義、結果、不透明な承認状態は Room、DataStore、SavedState、
  会話履歴、ログ、ベクトル DB、モデル入力へ保存しない。画面を閉じる・切断・Activity 停止・
  15分経過で参照を破棄する（初回の Google 同意用 Activity 遷移のみ例外）。
  JVM 管理メモリから即時に物理消去される保証ではない。SecureFlagPolicy.SecureOn。
- Google データによる学習・蒸留・評価データセット作成・体系的収集を禁止。
  承認されたフォアグラウンド操作だけを実行し、無人・定期実行はしない。
- Google アカウントや API の利用量、課金、審査・管理者許可は実環境での確認が必要。
  本実装は技術対応であり、本番利用の審査完了や法的な規約適合を保証しない。

## 今後の実装・検証

- Google OAuth クライアント実設定・実機アカウントで認証、検索、読み込み、書き込み、
  Google 側の承認・拒否・取消のE2E検証。
- 汎用 MCP の OAuth discovery、resources/prompts、server-to-client 要求は別途対応。
- LLM によるツール選択、永続 TaskRunner への接続は未実装。Google データの外部送信や保存を
  避ける明示的なデータ境界と、ユーザーが承認したタスク期間での実行設計が前提。
- Calendar の公式 MCP 経路は選択できるが、既存の Android Calendar Provider 経路は
  今回置き換えていない。利用規約の適用関係と実機での MCP 照会・登録を確認してから移行する。

## 公式参照先（2026-12-17 確認）

- https://workspace.google.com/terms/ai-tools/
- https://developers.google.com/workspace/guides/configure-mcp-servers
- https://developers.google.com/workspace/guides/mcp-elicitation
- https://developers.google.com/workspace/guides/mcp-server-tools
- https://developers.google.com/workspace/drive/api/guides/configure-mcp-server
- https://developers.google.com/identity/authorization/android
- https://modelcontextprotocol.io/specification/2025-11-25/basic/transports
- https://blog.modelcontextprotocol.io/posts/2026-07-28/
