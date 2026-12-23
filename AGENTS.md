# LAMI Android 開発ルール

## ブランチと既存作業

- 開発の起点は最新の `origin/future`。機能・修正・調査の変更は用途別の作業ブランチで行い、PRの基点を `future` にする。
- 既存の変更、未追跡ファイル、作業ブランチ、worktreeを保持する。別の作業中のcheckoutでreset、clean、stash、ブランチ切り替えを行わない。並行作業には作業ブランチとworktreeを用意する。
- `main` は合格した配布候補のブランチ。反映経路は同一リポジトリの `future` → `main` のPRに統一する。直接push、保護の回避、force-push、昇格PRのsquash/rebase mergeを使わない。
- `main` へ反映した後は、`main` → `future` の同期PRを作り、合格してからマージする。検証中にベースやheadが変わった場合は最新の候補で再検証する。
- 作業開始時はfetchして、現在のcheckout・未コミット変更・対象PRを確認する。既存PRを進める場合も変更を引き継ぐ。

## 実端末のブランチ管理とAPK検証

- 同じ物理端末・アプリIDには1つの共有ローカル管理ブランチ `local/device/<端末ID>/<アプリID>` と専用worktreeを使用する。端末IDはハードウェアシリアルのハッシュであり、ADBのIP・ポートの変更で管理対象を増やさない。管理ブランチと端末専用資産はローカルに保持する。 複数のPC・アカウントからADB接続できる場合も、管理worktreeを持つ1つの更新環境に実機更新を集約し、他の環境からはコミットを渡す。
- 最新のfutureのcheckoutで `./update.sh device enable` を1回実行すると、全worktreeから `git lami-device` と `git lami-update` を使用できる。古いcheckoutからは共有コマンドを使う。実機更新は `git lami-device deploy --serial HOST:PORT --include <コミット>` または `./update.sh here-install` を使う。既存の実機版は確かなAPK・ソース・SHA-256を使って `register` する。
- 各並行作業の変更は個別ブランチにコミットしてから管理コマンドに渡す。管理コマンドは排他ロックの待機前に提出されたコミットを共有Git refに固定する。端末単位の排他ロック内で、現在の管理ブランチ、固定済みの未統合コミット、最新の `origin/future` をマージし、統合済みソースからビルドする。待機中の中断や競合、作業ブランチの削除後も、次の実行で固定済みコミットを取り込む。ビルド中に新たな提出があれば検出して統合し直す。
- 管理ブランチは履歴を保持する。reset、rebase、force-push、別worktreeへの切り替えを行わない。競合が生じた場合は専用worktreeで双方の修正を確認して解消し、テストを実行する。管理ブランチを公開PRのheadに使用しない。
- 管理対象へのAPK置換は共有管理コマンドに一本化する。直接の `adb install`、Gradleのinstallタスク、古いAPKの手動上書きを使用しない。別アプリIDの診断や専用エミュレータは `probe-install` でハッシュ照合し、管理対象となる場合は同じ統合・照合条件を適用する。
- ビルドに紐づくGitコミット・ツリー、APK内のコミット識別子、アプリID、署名、APKのSHA-256、同梱assets/libを記録する。インストール直前に端末内APKのSHA-256と最新のfutureを再確認し、インストール後は端末上のAPKのSHA-256が成果物と一致した場合だけ成功を記録する。
- `git lami-device status --serial HOST:PORT` で現物を確認する。管理記録と異なるAPKが入った場合は観測したSHA-256を保存し、正確なAPK・ソース・SHA-256を `reconcile` に渡して既存管理履歴と統合する。ソース不明、未解決の競合、旧い候補、同梱資産の欠落、照合失敗がある間は置換を止める。APKの意図的な資産削除には対象パスと理由を記録する。
- インストールにはデータ保持の上書きを使用する。明示的な `--clean-install` は候補の検証後にのみ実行する。中断時は共有管理記録から実際のAPK状態を照合して復旧する。
- 端末検証結果には管理コマンドが保存したソースSHAと端末APKのSHA-256、関連テスト結果を残す。手順と例は [端末更新の運用](docs/update_sh_local_workflow.md#実端末の更新と並行作業) を参照する。

## ローカルCI

- 通常の開発中は `python3 scripts/local_ci.py quick`。関連テストを指定する場合は `--tests '*TestClass*'` を使う。
- `future` 向けPRは `python3 scripts/local_ci.py pr <番号>` でStandard Debugのテスト、Lint、APK、ホスト検証を実行する。
- `main` 向けPRは同じコマンドでStandard Debug・Releaseの全テスト、Lint、APK・AAB、パッケージ検証を合格条件にする。Tokenizerの入力・ビルド構成への変更は再現性・JNI・APK検証も実行する。
- Debug検証は24時間以内の実際の合格記録があり、ソースツリーが一致するかAndroidビルド入力に影響しないCI・端末更新制御スクリプトと手順書だけの差分である場合に再利用できる。Releaseは昇格時の対象コミットで実行する。
- PRの合格ステータスはローカルCIがGitHubのテストマージコミットと、ソースツリーの一致を確認したheadコミットに送信する。実際に合格した検証だけを記録し、手動で成功ステータスを設定しない。
- 1つの専用CI worktree、共有Gradleキャッシュ、デーモンを再利用する。通常はcleanや全タスクの強制再実行を行わない。ローカルCIの同時実行数、時間、空き容量の制限を守る。
- GitHub-hostedの重いCIは明示的な例外時のみ利用する。APK、AAB、モデル、QAIRT等のローカル資産を通常CIでGitHub Actionsにアップロードしない。
- NPU・GPU・ASR・TTS・実機ライフサイクルに影響する変更には必要な実機またはエミュレータ検証を追加し、対象APKと結果をPRに記録する。StandardのホストCIは非NPUスモーク構成で実行する。

詳細は [ローカル開発・昇格手順](docs/update_sh_local_workflow.md) を参照する。
