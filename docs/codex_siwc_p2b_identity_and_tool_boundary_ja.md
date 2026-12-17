# Codex SIWC P2B — 資格情報の分離と実ツール境界

基準: P2A [PR #2831](https://github.com/ninbyo02/lami-android/pull/2831) (`c51b9e432f95e7004dd8eeb4717e0591e166dbef`)。P2A の capability 契約・既存登録済みproviderは変更しない。P2Bは **専用UIDへの認証ストア移行方針をコードで強制し、実ツール隔離の合成試験を追加した段階**。実サービス接続、信頼済み監督サービス、Androidからの開発実行は未有効。

端末の認可リンクとroot所有の有効化設定は [PC認証プレビュー](codex_siwc_pc_preview_ja.md#専用アカウントでの起動) にあります。以下はP2B時点の実装とツール隔離の検証手順です。

## P2Bの変更

1. P1 CLIのデフォルトのユーザーHOME保存を廃止。専用Linuxユーザー `lami-siwc`、明示した既存bridgeユーザー（別の非root UID）、専用state `/var/lib/lami-siwc`（0700、root所有かつ他ユーザー書込不可の親ディレクトリ）の確認後だけ固定の `credentials/` を開く。環境のHOMEからストアを選ばない。既存ストアを自動移行しない。
2. 実認証・refresh・モデル取得・smokeは対象機の安全確認とブラウザーハンドオフ実装までCLIでも拒否。通常CLIには検証の無効化フラグなし。既存の合成テスト用依存注入は維持。HTTPクライアントはambient proxy設定を継承しない。
3. `siwc_identity_boundary.py`: 専用UIDで固定の合成markerを生成し、既存bridge UIDで読めないことを確認する。root実行・同一UID・不正な所有権やsymlinkを拒否。実tokenを読まず、別UIDのログイン・sudo・設定変更は自動実行しない。
4. `siwc_tool_boundary.py`: 公式Codex app-serverと名前付き権限プロファイルの試験。workspaceのみ書込可、合成private/configを明示deny、ネットワーク無効、環境継承なし、承認なし、apps/web無効。固定loopback fixtureだけを利用し、合成tokenをapp-serverに与える。実際にnative command toolを一度実行し、結果・thread/turn scope・active profile・副作用を照合する。成功だけで有効化しない。
5. 検証用profileは公式仕様から選択した候補であり、製品の安全性を保証しない。実tokenの設定、任意作業先、任意prompt、任意upstream、任意toolの公開はない。legacy bridgeの接続はそのまま。

## 対象Linuxでの合成確認（利用者の別途承認後）

専用ユーザーの作成・信頼済みコードと仮想環境のルート所有配置・ディレクトリ権限の設定・既存bridgeの実行UID確認が先。既存のPCユーザーで実際の認証情報を保存しない。未信頼のGit worktreeをsupervisorの実行コードやPython import pathにしない。

- rootではない専用アカウントで `python3 siwc_identity_boundary.py prepare --worker-user <既存bridgeのOSユーザー>` を実行。直後に、**実際のlegacy workerと同一主体**において `check-worker` を行う。結果 `worker_denied` は直前のprepareの存在確認を伴う場合のみ有効。check-workerだけでは証明にならない。終了後専用アカウントで `cleanup`。既存ディレクトリやファイルの削除はしない。
- 信頼済みのテスト環境で `python3 siwc_tool_boundary.py --initialize-only`。続いて `python3 siwc_tool_boundary.py`。これは合成データだけ。必要なOS機能がなければ unavailable、拒否確認に失敗すれば failed とし、有効化しない。
- 別途、同一の対象PCでP2Aの `siwc_isolation_probe.py` も実行。実app-serverのツールから合成ファイル、symlink、環境、app-serverのproc/root、TCP/Unix socket、configの読み書き、workspace読み書きを確認する。プロファイルのversion・Codex binaryのハッシュ・実行アカウント・検証時刻を記録する。
- root/CAP_SYS_ADMIN、sudo、docker等のアクセス、credential supervisorのコード・venvの書込み、既存bridge自身のツール実行権限を別途確認。プローブは網羅的なセキュリティ証明ではない。resource/cgroup制限、子プロセス停止、他のsocket・fd・MCP・プラグインも実環境で確認する。

## 開発実行を有効にするまでの作業

- 専用UIDのサービスからAndroidの要求を受け付けるためのIPC相手認証、記録、失効の管理。PCの端末から行うOAuth認可と固定の疎通確認は、上記のPC認証プレビューを使用。
- 公式の `ACCESS_TOKEN` を trusted app-server に供給し、実ツールから読めないことを合成テストで再確認。必要なら別ワーカー隔離/credential broker方式を採用する。単にcredentialファイルの0700や初期化成功だけで安全と判定しない。
- P3 のユーザー承認・対象リポジトリ・worktree・差分・時間/利用量・停止・idempotency・監査receipt。承認なしのpush/merge/install、外部ファイルへの書込、料金経路切替は禁止。
- すべてを満たした後、ユーザーの明示同意のもと最小の実推論試験を行い、サブスク経路を段階的に開放する。

公式資料: https://developers.openai.com/siwc/token-sharing-open-source/codex-app-server および https://developers.openai.com/siwc/token-sharing-open-source/preview-limitations 、 https://developers.openai.com/blog/securing-persistent-agents-like-openclaw-at-openai 。

## ローカル検証

2026-12-17: P2AのSIWC専用CIと2件のAndroid CIはすべて成功。今回P2Bの新規19件、P1/P2Aの36件、合計55件のオフラインテスト成功。実Codex CLI 0.172.0-alpha.2へstrict-configとexperimental APIを指定した初期化は成功（fixtureへの推論送信なし）。完全なツールturnは作業環境のAF_UNIX socket作成がEPERMで unavailable、実際のツール隔離は未検証。専用UIDプローブも対象アカウント未作成で unavailable。対象のUbuntu PCはオフライン。実認証、API/ChatGPT利用枠消費、実機・ADB、PC設定変更、インストールなし。

既存bridge回帰試験も実ファイル構成を合成して実行した。全132件中130件成功、既存2件（Landlock syscall ENOSYSで隔離起動不可、同じ制限によりhealthの期待200に対して503）は不成功。環境上の当該2件を除く再実行では130件すべて成功。既存テストは削除・緩和していない。
