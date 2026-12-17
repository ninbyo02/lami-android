# LAMI Codex サブスクリプション連携・自己開発 準備設計

- 日付: 2026-12-17
- 基準: main `3617f4284ffe9f807ffcfdf916ddb7d338f207ba`
- ステータス: 実装前設計 / opt-in の実験機能。以下の API・型名は新規提案であり実装済みではない。

## 1. 目的と非目標

LAMI Android から、利用者自身の ChatGPT 契約で認可されたモデルと PC 上の Codex app-server を使用し、利用者が管理するリポジトリの調査・変更・テスト・レビューを行う。LAMI 自身のリポジトリも明示的に登録した場合だけ対象にする。
通常チャット、オンデバイス推論、既存の local Codex (Strata / Lemonade / Ollama / OpenAI 互換) の動作・認証・接続先を維持する。
Codex app-server、Android の Task Center、汎用 MCP クライアントは責務を分ける。OpenAI 認可は MCP サーバーへの OAuth ではない。
本準備 PR ではソースの動作・端末・PC の設定、ログイン、外部推論、課金、公開サービスを変更しない。無人で本番を更新する仕組み、アクセス権回避、契約枠の回避、既存 Codex の認証ファイル流用は非目標。

## 2. 現行コード監査

| 現行箇所 | 活用するもの | 変更の必要性 |
|---|---|---|
| `tools/codex_bridge/server.py` | Bridge / Rpc / stdio, thread/start・resume・turn/completed, Bearer 認証, SSE, 実行ロック | local-v1 ハッシュと local-only provider 選択; PC 全体の固定 workspace、approvalPolicy=never、失敗文字列への縮退、切断時停止をそのまま自己開発機能に使用しない。 |
| `tools/codex_bridge/sources.py` | 接続先 allowlist、明示モデル選択、codex_arguments | 現状は4種の source、lami_local_ provider ID、/models の data 配列を前提とする。ChatGPT plan は別の認可とカタログ、固定 URL、課金経路にする。汎用互換 URL だけで分類しない。 |
| `tools/codex_bridge/registration.py`, `install.py`, `ssh_gateway.py` | PC 登録・HTTPS / SSH ペアリング | PC 接続キーと OpenAI OAuth は完全に別。QR に OAuth トークンを入れない。導入済み systemd unit / bridge の設定を上書きしない。 |
| `tools/codex_bridge/sandbox_runner.py` | Landlock による書込み境界 | 現状は通常ユーザー権限での読取り/実行を残す。OAuth、Git、SSH 鍵を守るには追加の読取り・プロセス・通信分離が必須。 |
| `app/.../viewmodels/CodexExecutionSettings.kt` | PC 接続検証 / リクエスト生成 | PC 作業 ON/OFF に課金経路を重ねず別に選択。現行 provider・URL 照合は保持。 |
| `app/.../task/TaskCapabilities.kt`, `TaskModels.kt`, `TaskRepository.kt`, `TaskRunner.kt` | Task/Step、operationKey、fence、期限付き承認、UNKNOWN の保存 | 現在の能力は2種のローカルデモのみ、TaskPlan は1〜3固定手順。実ユーザー入力・PC ジョブの照合・外部書込みの確定/未確定は未実装。現行の可視期間制約を黙って解除しない。 |
| PR #2828 | 並行開発中の汎用 MCP / OAuth / Google 対応 | main マージ後に差分を再確認し、汎用 MCP の認可情報とは保管・同意・実行境界を独立させる。 |

## 3. 実行構成と課金経路

```
LAMI Android (接続済PC / リポジトリ / モデル / 課金経路を明示選択)
  | SSH または証明書検証済 HTTPS、既存PC認証
  v
PC bridge / job supervisor (信頼境界、承認、実行記録)
  |-- local_model: 既存 local Codex 経路 (変更しない)
  |-- chatgpt_plan: Sign in with ChatGPT (SIWC) + Codex app-server
  |-- api_key: 個別の API project / key (別途、初期無効)
  +-- workspace worker (専用 worktree、秘密情報なし、隔離したツール実行)
        -> diff / build / test -> 承認済み PR -> CI -> 明示マージ承認
```

- PC を OAuth ホストとする。初回 MVP は PC のブラウザーで本人が同意し、Android は既存の安全な PC 接続で実行と状態だけを扱う。モバイルに access/refresh/ID token を転送しない。PC と Android 上の既存認可情報をコピーしない。
- 経路は job ごとに固定する。失敗、残量不足、認証切れ、モデル不一致の際は待機し、勝手に API key、別アカウント、別モデルへフォールバックしない。
- UI ではローカル、ChatGPT利用枠、API（別料金の可能性）を区別する。既存 OpenAI 互換は必ずしもローカルとは限らないため、本当にローカルかは登録先と運用設定で判断する。
- ChatGPT Pro/Plus の利用枠は共有・上限あり。アプリ別利用制限設定へのリンクを提供する。利用回数や token から正確な残額を捏造しない。
- 資料 [6] の Pro 等向け API クレジット特典は API key 認証の Codex 利用には適用されない。データ共有の条件付き無料トークン [7] は別制度で、対象モデル・組織 / project・データ共有方針・上限が必要。上限超過時は課金され得る。無料枠のあることを仮定して開発を実行しない。
- API 経路は初期無効、ユーザーが別途明示的に設定・承認するまで一切使用しない。経路ごとの制限（ターン、時間、見積トークン）はローカルで保守的に適用、上限不明なら停止。API project の予算アラート等は必ずしも強制上限ではない。課金ゼロを保証できない場合、API 経路を有効にしない。

## 4. SIWC 認可設計（PC 側）

公式 OSS / locally hosted preview [1-5] に従う。LAMI は OSS として対応するが、有料アプリやリモートホスト提供の場合は対象条件・申請を確認する。利用可否は実際の認可と推論完了で検証する。

1. 初回はホストごとの永続 opaque ID を生成し、ユーザーが PC 上で公式認可画面へ進む。初回 dynamic registration、アプリ識別子、loopback `127.0.0.1` callback、state / nonce / PKCE S256 を使用する。
2. 公式ガイドに従い発行された client_id、ID token の署名（JWKS、issuer、audience、exp、nonce、sub）、grant scope を確認。ChatGPT plan 使用許可がなければ推論しない。account registration と host ID を別管理する。複数登録は email が同じでも混同しない。
3. `~/.config/lami-codex-bridge/` の既存 config.json や QR から独立した credential store を信頼ホスト内に新設。credential dir 0700 / file 0600、atomic write、symlink 防止、保存ログなし。平文トークンの API 応答、Android Room、git、URL、CI・プロンプト・診断への混入を禁止。refresh の単一所有と排他、失敗時の再認可、同意取消・sign out / revoke も実装する。
4. app-server は PC 内の private stdio、公式の `https://api.openai.com/v1` Responses provider。起動時の token は信頼された app-server 子プロセスだけに環境変数で渡す。CLI args、既定 OPENAI_API_KEY、既存 ~/.codex/auth.json / config.toml、汎用互換URL、Android には渡さない。別の CODEX_HOME と account-bound thread state を使う。
5. **リリース阻止条件**: 現在の write-only Landlock + approvalPolicy=never では、ツールから secret file や process env の読取りを阻止した証拠がない。shell child の環境 allowlist、専用 UID または検証済みコンテナ等の読み取り/プロセス境界（/proc や同一 UID の process inspect を含む）、network egress / credential store 分離、Git/SSH 認証なしを設計・実証する。app-server と untrusted tool process の分離が未達成ならツール付きクラウド実行を無効のままにする。単なる env 名変更や chmod だけを安全性の根拠にしない。
6. `GET /v1/models` の SIWC モデルカタログは `models[].slug/display_name/visibility` を利用。account ごとに更新する。Codex RPC model/list は entitlement の証明にはしない。
7. `store:false` / `stream:true`、HTTP/SSE、WebSocket 無効、hosted MCP/tool_search 等非対応の機能を使用しない。実際の送信 JSON を fixture/mock で検査してから実サービス試験へ。RPC initialize clientInfo の識別子を OAuth 登録名と整合させる。更新 token を取得したら app-server を必要に応じ安全に再起動し account-bound thread/resume。進行中の不明な変更を再実行しない。
8. 403 (対象外/同意なし)、429 (plan/app 上限)、503 (一時的に利用不可) の構造化エラー、response.failed / incomplete / stream 切断を区別して UI に返す。429 は新規依頼を停止し設定画面へ誘導。503 は変更未適用と確定できる場合だけ上限付き backoff。成功は turn/completed の completed と対応する実行証跡で判定する。

## 5. PC ジョブ / Task 統合の境界

Phase 2 以降に新規の feature-gated バージョン付き job API を導入する案。既存 /v1/chat/completions の挙動は維持する。

- `GET /v1/development/capabilities`: 認可状態（未設定 / 同意拒否 / ready / 再認可 / 停止）、選択可能なモデルと課金経路、登録 repo id。token / raw credential path は返さない。ready は実際のモデル利用可能を保証しない。
- `POST /v1/development/jobs`: operationKey, expected repository/base revision, opaque account registration ref, execution route, model, canonical input hash, approved policy/job limits を PC 側で再検証。クライアント指定の任意 cwd / URL / shell command / key を許さない。operationKey + request hash の重複は同じ job receipt、異なる内容は conflict。承認は事後生成不可。
- `GET /v1/development/jobs/{jobId}`: 永続的な job state と event sequence、turnID、diff hash、検証結果、CI への正規リンク。登録端末からだけ閲覧。 `POST .../cancel` は冪等。未適用確認と結果不明を区別する。
- PC が実行の真実源。Android Room は TaskAttempt.receiptId 等で PC job と紐付け、切断時は再接続後に job 状態を読む。同じ依頼を自動で開始しない。
- session key に route, account registration/host, repository/worktree, model, conversation, policy revision を含め、legacy local-v1 と分離。端末やアカウントの切替で履歴を他主体に渡さない。
- Android TaskPolicy/TaskPlan/TaskCapability の動的な入力と版管理を小さく拡張し、入力量上限・正規化済み hash・承認対象・operationKey・fence を維持する。既存の1〜3手順制約も変更が必要。手順の追加は既存デモへの回帰試験付きの独立 PR とする。
- 現行 Task MVP は Android 表示期間に制約がある。初回は表示中の明示起動と状態照合のみ。将来 PC を主体に継続する場合、事前にユーザーが許可した bounded job だけを対象とした別ポリシーを定義し、勝手に新しいタスクを追加したり無制限に動作させない。

## 6. 自己開発ワークフロー

1. 登録済み repo の base commit を読む。PC supervisor が専用 branch/worktree を作る。元の作業ディレクトリや bridge の稼働中コードは触らない。
2. 調査・編集・テストは専用 worker。限定された workspace 内の変更を事前承認された範囲で許可し、コマンドは環境制限、ネットワークは必要な依存取得など許可された用途のみ。未信頼の repo 内スクリプトから credentials と他の個人ファイルへ到達できないことを必須とする。
3. diff と commit candidate、テスト結果、未検証箇所を返す。ビルド成功を捏造せず、Android 実機が必要なら別途承認を取る。
4. GitHub push / PR 作成は信頼された supervisor が action-specific approval（repo, branch, diff/commit hash, 操作, 期限）後に行う。worker に GitHub/SSH keys を渡さない。CI 結果を read-only で取得し、head SHA と成功チェックを照合する。
5. main merge は同一 head/CI の新規承認が必要。承認後に SHA が変わったら拒否。release、署名、端末 install、サービス切替はいずれも独立した承認。自動 merge / install / release を初期実装に含めない。
6. 旧アプリ/bridge を残し、自己開発の候補が壊れても別 supervisor から状態照会/停止できる。回復方法は候補版の配布前に検証する。

## 7. 実装順序と完了ゲート

| フェーズ | 主な変更候補 | ゲート |
|---|---|---|
| P0 (本PR) | 設計、既存ツール/制約監査、mock baseline 検証 | 実行経路の変更なし |
| P1 | PC の SIWC CLI / credential store / account selection / feature flag。まず固定モデルの最小 read-only Responses smoke と private stdio の起動・完了イベント。 | mock OAuth / token refresh / revoke / 403/429/503、secret 非漏洩。本人が明示した1回の実サービス接続試験。課金経路未確認なら停止。 |
| P2 | security worker / capability と job receipts, route/provider separation, Android 設定 & status | 別プロセス・別 repo・別 account の境界と mock transport、既存 local mode の回帰試験。隔離が未検証なら tool enable 禁止。 |
| P3 | Task Center に bounded job 登録、approval、cancel / reconcile | 重複 operationKey、切断、PC/Android 再起動、state/receipt/fence、結果不明の扱い、既存 Task テスト。 |
| P4 | 開発対象 repo の worktree、確認付き commit/PR/CI 監視 | fixture repo で編集〜CI 相当まで。外部 push/merge/install は個別承認。 |
| P5 | 実 repo の小規模な自己改修 PoC、独立 supervisor と復旧 | test/CI 結果、実機不要の範囲で検証し、意図しない課金・権限拡大なし。 |
| P6 | API key オプション、利用表示・予算機構、ローカル補完 | 明示切替のみ。無料枠適用の根拠と課金停止の仕組みを確認。 |

P1/P2 は PR を分け、#2828 と変更箇所が重なった場合は main 更新後に再ベースする。機能 flag の既定値は off。API route は SIWC とは別 flag、既定 off。

## 8. 受入テスト（追加予定）

| ID | 検証 | 期待結果 |
|---|---|---|
| A01 | 未ログイン / consent decline / scope missing / ID token 不正 / callback replay | 推論も保存上書きも0 |
| A02 | 複数アカウント / host ID 復元 / 並行 refresh / revoke | 資格情報・thread の混線なし、最新 token 一組だけを原子的に保存 |
| A03 | child shell env, /proc、ホームや Git 認証ファイル、symlink、stderr、ログへの token 読取試行 | 読めない/持ち出せない。隔離失敗時ツール付き実行を開始しない |
| A04 | SIWC vs API vs local, 偽 upstream URL、既存環境の OPENAI_API_KEY / CODEX_HOME | 明示経路だけが呼ばれ、既存環境不変、fail closed |
| A05 | /models schema、unsupported Responses fields/tools、token expiry、403/429/503/stream failure | 間違った成功判定と自動課金フォールバックなし |
| A06 | duplicate request、cancel と完了競合、途中停止、PC reboot、Android reconnect | 未適用/成功/UNKNOWN を区別、勝手な再送/再編集なし |
| A07 | repo/worktree escape、host/port 差替え、他端末/他アカウント | 不許可、対象以外の編集と漏洩0 |
| A08 | approval 期限、変更 SHA、CI 不一致、push/merge/install 権限 | 不許可、承認範囲を超えない |
| A09 | local providers・existing bridge settings・Task Center・MCP | 既存動作を維持、テスト通過 |
| A10 | account scoped 模擬ジョブの read-only smoke → fixture worktree diff → unit test | 証跡付きの完了、live 課金・実機なし |

## 9. 今回の検証（準備のみ）

基準 main の tools/codex_bridge の Python / JS ファイルを一時作業環境に取得し、Python 3.12.16 で既存テストを実行。実サービス・実機・ADB・インストールや本番の PC 設定は触っていない。

```sh
cd tools/codex_bridge
python3 -m unittest test_server test_execution test_chat_responses test_registration test_artifacts test_verify_html test_yasakani_recovery
```

77件中75件成功、1 failure・1 error。今回の実行カーネルで Landlock syscall が ENOSYS (Function not implemented) を返すことを確認した。以下は実装の不具合と断定しないが、対象 Linux 上で再実行する必要がある。

- `test_server.BridgeTest.test_kernel_write_boundary_blocks_sibling_and_symlink_writes`: Landlock 起動で error。
- `test_server.BridgeTest.test_health_reports_unavailable_until_configured_codex_answers_initialize`: sandbox 下で fixture 起動できず期待 200 に対して 503。
- 上記2件のみ除外した再実行: 75件成功。全77件成功とは扱わない。
- SSH Gateway suite、Android Gradle CI、実際の SIWC 認証・モデル推論、token 漏洩防止は未検証。Landlock ABI6 以上を用意した環境で未除外試験を行う。既存セキュリティ試験を削除/緩和しない。

## 10. 公式参照 (2026-12-17 確認)

1. [Sign in with ChatGPT / OSS overview](https://developers.openai.com/siwc/token-sharing-open-source)
2. [Registration and sign-in](https://developers.openai.com/siwc/token-sharing-open-source/sign-in)
3. [Accounts and sessions](https://developers.openai.com/siwc/token-sharing-open-source/profiles-and-sessions)
4. [Models and inference](https://developers.openai.com/siwc/token-sharing-open-source/models-and-inference), [Codex app-server](https://developers.openai.com/siwc/token-sharing-open-source/codex-app-server)
5. [Preview limitations](https://developers.openai.com/siwc/token-sharing-open-source/preview-limitations), [Errors and recovery](https://developers.openai.com/siwc/token-sharing-open-source/errors-and-recovery)
6. [API credits for ChatGPT subscribers](https://developers.openai.com/api/docs/guides/chatgpt-api-credits), [Codex plan usage](https://help.openai.com/en/articles/11369540-using-codex-with-your-chatgpt-plan)
7. [API data sharing complimentary token program](https://help.openai.com/en/articles/10306912-sharing-feedback-evaluation-and-fine-tuning-data-and-api-inputs-and-outputs-with-openai)
