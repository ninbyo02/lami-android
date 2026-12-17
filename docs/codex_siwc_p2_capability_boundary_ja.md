# Codex SIWC P2A — 接続仕様と隔離ゲート

基準: main `3617f4284ffe9f807ffcfdf916ddb7d338f207ba` + P1 [PR #2830](https://github.com/ninbyo02/lami-android/pull/2830)（`13c1704db694f0eddcfa845f221b70b623fab431`）。設計PR [#2829](https://github.com/ninbyo02/lami-android/pull/2829) に従う。P2A は接続プロトコル・状態表示・拒否境界まで。P2B の実トークン接続、ツール実行、Android からの有効なクラウド開発スタートは未完成。

## 実装

- `GET /v1/development/capabilities` は既存PC認証を使用する。バージョン1は静的な能力一覧のみ。推論、app-server 起動、OAuth store 読取り、アカウント・モデルの資格確認を行わず、token、config、ファイル名を応答に含めない。
- 現在の登録済み推論サービスを `registered_provider` と明記する。既存 OpenAI 互換接続を常に local / 無料とは扱わない。旧Androidの billing_route 未指定は既存通り。Android新バージョンは既存接続に明示値を付加する。
- `chatgpt_plan` を指定すると HTTP403 `siwc_isolation_unverified`、`api_key` は HTTP403 `api_route_disabled`。未知・曖昧な形式も拒否し、ローカル経路や別料金経路へのフォールバックを行わない。設定ファイルの flag や token の存在、初期化成功によって実行許可状態は変わらない。
- Androidの「サーバー設定 → 登録PCのCodex接続」下に「ChatGPTサブスク開発（プレビュー）／状態確認」を追加する。既存のHTTPS/SSH認証付き client と URL 検証を再利用。古い PC は未対応表示、未知の仕様・改変された enabled 表示は拒否する。実行開始は提供しない。AndroidにOAuth資格情報は渡さない。
- Androidの保存形式・既存 Codex ON/OFF・モデル選択・Task Center は変更しない。実行選択が可能になった時点で別プロトコル版と承認を追加する。

## app-server のオフライン動作確認

`siwc_appserver_preview.py` は公式 SIWC provider 設定を関数として保持するが、実際に起動する経路は必ず LAN/外部へ露出しない loopback の合成 Responses fixture を指す。実token、P1 credential store、既存 Codex 認証、実リポジトリ、実ユーザー入力は一切使用しない。空の一時作業先、独立 CODEX_HOME、許可した環境変数のみ、固定入力、1回のfixture推論、RPC timeout を使用する。任意の tool item・server request・不一致の thread/turn・失敗 turn は拒否する。これはプロトコル試験であり、コード実行の安全な隔離を立証するものではない。

```sh
cd tools/codex_bridge
python3 siwc_appserver_preview.py --initialize-only
# 完全な fixture turn は隔離機構が利用できる検証用 Linux に限る。
python3 siwc_appserver_preview.py
```

実インストール済み Codex の初期化と mock RPC の完了条件を別々に確認できる。実推論への送信は実装していない。

## P2B 解除条件

P1 の owner-only token file は暴露を抑えるが、同一 UID の既存 local Codex tools からの read access を遮断しない。安全検証前は同じOSユーザーの既存bridgeからアクセス可能な場所へ実credentialを保存しない。

暫定境界プローブ: `python3 tools/codex_bridge/siwc_isolation_probe.py`（新規ファイル／環境変数／プロセスは合成データのみ。root 操作や設定変更なし）。bwrapで隔離した診断用プロセスから、ホストファイル・環境・別プロセス・loopback を参照/接続できないことを検査する。成功しても実行有効化はしない。

P2Bの候補構成（未実装）:

- credential を別Linuxユーザーの trusted supervisor にのみ保存し、既存ローカル worker も読めないことを検証する。既存ユーザーの認証ファイルや環境変数を移さない。必要なインストール・OS権限変更は別承認。
- app-server の untrusted tool process は credential 保持プロセスと同一 UID・同一 /proc・同一可読 mount・ホストネットワークに置かない。専用 worktree、read/execute allowlist、ネットワーク namespace、secret-free env、Git 認証なし。trusted credential broker と worker のプロトコルを分離する設計を比較し、公式利用条件・app attribution と整合する方法で実装する。
- 実際の app-server と tool subprocess から合成 secret を読む、env・/proc を読む、symlink / socket / localhost を経由する、任意 upstream URL を指定する等の試験を行い、すべて拒否されることを物理対象PCで確認する。現在の環境ではこれを証明できない。単に bwrap が起動することや setting が true であることを根拠にしない。
- 推論の送信方法について公式 SIWC の preview 要件（OAuth認可済み access token、公式 Responses URL、対応 tools/fields、モデル・app 帰属、HTTP/SSE、利用枠停止）を模擬 upstream で確認し、ユーザー本人の同意・課金経路の承認後だけ最小実サービス試験を実行する。
- 開発ジョブは P3 の receipt と idempotency、承認境界が完成するまで Android から実行不可。API key 経路は別機能として無効を維持。

## 検証（2026-12-17）

- P1専用GitHub Actions: [成功](https://github.com/ninbyo02/lami-android/actions/runs/49994109709)。Android CIは確認時点で進行中。
- 新規 P2A offline tests 9件成功。P1 27件、既存bridge 75件と合わせた111件も成功。前回と同じLandlock非対応の2件は除外。該当試験を削除/緩和していない。
- Codex CLI 0.172.0-alpha.2: 実 app-server の隔離用一時状態で initialize の成功を確認。完全な offline turn は thread/start 時に bwrap のネットワーク namespace 作成失敗（NETLINK_ROUTE permission denied）。隔離 probe も unavailable。いずれも成功扱いしない。
- Androidの新規 Robolectric contract tests 4件は追加済み。Android SDK/Gradle の揃った環境がないためローカル実行せず、GitHub Android CI で確認する。
- 対象PCのremote deviceは確認時点でオフラインのため対象Linuxでの隔離確認未実施。OpenAI実アカウント認証、実推論、課金、PC設定変更、実機・ADB・インストールなし。

公式資料:
- https://developers.openai.com/siwc/token-sharing-open-source/codex-app-server
- https://developers.openai.com/siwc/token-sharing-open-source/preview-limitations
- https://developers.openai.com/codex/app-server
