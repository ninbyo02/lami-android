# LAMI Android 開発ルール

## ブランチと既存作業

- 開発の起点は最新の `origin/future`。機能・修正・調査の変更は用途別の作業ブランチで行い、PRの基点を `future` にする。
- 既存の変更、未追跡ファイル、作業ブランチ、worktreeを保持する。別の作業中のcheckoutでreset、clean、stash、ブランチ切り替えを行わない。並行作業には作業ブランチとworktreeを用意する。
- `main` は合格した配布候補のブランチ。反映経路は同一リポジトリの `future` → `main` のPRに統一する。直接push、保護の回避、force-push、昇格PRのsquash/rebase mergeを使わない。
- `main` へ反映した後は、`main` → `future` の同期PRを作り、合格してからマージする。検証中にベースやheadが変わった場合は最新の候補で再検証する。
- 作業開始時はfetchして、現在のcheckout・未コミット変更・対象PRを確認する。既存PRを進める場合も変更を引き継ぐ。

## ローカルCI

- 共通ビルド契約は `build-env.toml`。バージョン変更時はGradle・ネイティブの宣言を揃え、`bash scripts/check_build_env.sh` と契約テストを実行する。セットアップは `scripts/setup_build_env.sh` を使い、既存SDK・JDK・他のアプリの環境を破壊しない。
- 通常の開発中は `python3 scripts/local_ci.py quick`。関連テストを指定する場合は `--tests '*TestClass*'` を使う。
- `future` 向けPRは `python3 scripts/local_ci.py pr <番号>` でStandard Debugのテスト、Lint、APK、ホスト検証を実行する。
- `main` 向けPRは同じコマンドでStandard Debug・Releaseの全テスト、Lint、APK・AAB、パッケージ検証を合格条件にする。Tokenizerの入力・ビルド構成への変更は再現性・JNI・APK検証も実行する。
- Debug検証は24時間以内の実際の合格記録があり、ソースツリーが一致するかCI制御・手順書だけの差分である場合に再利用できる。Releaseは昇格時の対象コミットで実行する。
- PRの合格ステータスはローカルCIがGitHubのテストマージコミットと、ソースツリーの一致を確認したheadコミットに送信する。実際に合格した検証だけを記録し、手動で成功ステータスを設定しない。
- 1つの専用CI worktree、共有Gradleキャッシュ、デーモンを再利用する。通常はcleanや全タスクの強制再実行を行わない。ローカルCIの同時実行数、時間、空き容量の制限を守る。
- GitHub-hostedの重いCIは明示的な例外時のみ利用する。APK、AAB、モデル、QAIRT等のローカル資産を通常CIでGitHub Actionsにアップロードしない。
- NPU・GPU・ASR・TTS・実機ライフサイクルに影響する変更には必要な実機またはエミュレータ検証を追加し、対象APKと結果をPRに記録する。StandardのホストCIは非NPUスモーク構成で実行する。

詳細は [ローカル開発・昇格手順](docs/update_sh_local_workflow.md) を参照する。
