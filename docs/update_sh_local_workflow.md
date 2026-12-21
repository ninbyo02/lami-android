# update.sh local workflow

`update.sh update` is safe by default for local Codex CLI work. It updates only
when the worktree is clean. If local changes exist, it prints `git status -sb`,
shows a short diff stat when available, and stops without committing, stashing,
or resetting anything.

Use one of these explicit modes when you want the script to handle local changes:

```bash
./update.sh update --stash
./update.sh update --wip
./update.sh wip
./update.sh stash
```

- `update --stash` runs `git stash push --include-untracked -m "stash(auto): before update.sh"`,
  performs the fast-forward update, then runs `git stash pop`.
- `update --wip` is the legacy explicit mode. It creates a local commit with
  `wip(auto): before update.sh`, then updates.
- `wip` only creates that WIP commit when the worktree is dirty.
- `stash` only creates that stash when the worktree is dirty.

Other commands that previously used automatic WIP commits now require explicit
`--wip` before creating a WIP commit.

The stash mode includes untracked files so update does not overwrite new local
files. Ignored files are left in place and should be reviewed manually if they
matter for a local run.

The update path prefers the current branch upstream. If no upstream is set, it
falls back to the historical `origin/future` target when available. Updates use
fast-forward-only merging and stop on detached HEAD, dirty default state, update
failure, or stash pop conflicts.

## futureを起点とする開発と昇格

通常の開発では最新の `origin/future` から作業ブランチを作る。作業ブランチからfutureへのPRを作り、ローカルCIの合格後にマージする。配布候補を作るときはfutureからmainへのPRを作り、総合検証の合格後にマージコミットで昇格する。昇格後はmainからfutureへ同期PRを作る。同期PRで両ブランチのソースツリーが一致する場合は履歴の同期だけを検証する。

```bash
git fetch origin main future
git worktree add -b feature/my-change ../lami-my-change origin/future

# 機能開発中の短い検証
python3 scripts/local_ci.py quick
python3 scripts/local_ci.py quick --tests '*ExampleTest*'

# PR番号に対して、合格判定をGitHubへ登録
python3 scripts/local_ci.py pr 1234

# cleanな作業ブランチで、GitHubへの状態登録なしに検証
python3 scripts/local_ci.py integration
python3 scripts/local_ci.py promote
```

`./update.sh promote` はcleanかつ最新のfuture上でのみ使用する。futureからmainへのPR、ローカル総合CI、PRマージ、mainからfutureへの同期を行う。`--no-push` は総合検証だけを実行する。個別機能の変更は先にfuture向けPRへ入れる。

## CIの実行環境と上限

ローカルCIはLinux、JDK 21、Android SDK 36、Build Tools 36.0.0、NDK 28.2.13676358、Python 3.11以降、Cargo/Rust、Git、GitHub CLIを使う。Tokenizerのネイティブ検証には既存の固定CMake・Ninjaも必要となる。

### デスクトップ・ノートPC・GitHub Actionsの共通ビルド仕様

`build-env.toml` を共通契約とし、Gradle Wrapper、AGP、Kotlin/KSP、SDK・NDK、Rust、
Tokenizerツールのバージョンを管理する。Gradle側の宣言も検査し、不一致はCIで失敗とする。
Android Studioのバージョン自体は強制しない。IDEでは Gradle JDK 21 と同じSDKを指定する。
JDKのベンダー・パッチ、Pythonのパッチ、Android platform-toolsは同一バイナリまで固定していない。
GitHub ActionsはUbuntu 24.04、Python 3.12、JDK 21を使用する。

Ubuntu 24.04 x86_64（WindowsのノートPCの場合はWSL2 Ubuntu 24.04）で実行する。
リポジトリの変更を保護し、未コミットの既存作業をstash/reset/cleanしない。
ノートPCをオンラインにしたら、最初に現在のOS、メモリー、空き容量、既存SDKを確認する。
以下は通常の開発用であり、モデル・QAIRT・端末・署名鍵の移行を行わない。

```bash
# 読み取り専用（何もインストールしない）
bash scripts/check_build_env.sh --native

# 既存のSDK Command-line Toolsとrustupを使って不足分だけ導入。
# JAVA_HOMEが古い場合は --jdk で明示する。
bash scripts/setup_build_env.sh --install --sdk "$HOME/Android/Sdk" \
  --write-env "$HOME/.config/lami/build-env.sh"

# 新規Ubuntuのみ。不足するOSパッケージの追加にはsudoが必要（対話あり）。
# システム全体のアップグレードや既存JDK削除は行わない。
bash scripts/setup_build_env.sh --install-system --install \
  --sdk "$HOME/Android/Sdk" --write-env "$HOME/.config/lami/build-env.sh"

source "$HOME/.config/lami/build-env.sh"
bash scripts/check_build_env.sh --native
```

- SDK Command-line Toolsがない場合は [Android公式ダウンロード](https://developer.android.com/studio) からLinux用を取得し、対象SDKの `cmdline-tools/latest/bin/sdkmanager` になるよう展開する。未承諾のAndroidライセンスは `--accept-licenses` を付けて対話で確認する。
- Rustが未導入の場合は [rustup公式](https://rustup.rs/) の利用者向け手順で導入後、セットアップを再実行する。固定Rust・Clippyを利用者領域に導入し、システム既定のRustは変更しない。
- 既存のJDK 17や旧SDKは削除せず、LAMI用プロセスの `JAVA_HOME`・`PATH`・`ANDROID_HOME`・`ANDROID_SDK_ROOT` のみを揃える。明示的に不正なJAVA_HOMEや矛盾するSDK環境変数はエラーとし、`--jdk`・`--sdk` で正しい場所を選択する。
- OSパッケージ追加、SDK・Rust・ネイティブツールの導入は明示的なオプション実行時のみ。ダウンロード前に対象の25GiB空き容量を確認する。自動起動、バックグラウンド更新、他のアプリへの設定変更は行わない。
- ノートPCの性能に応じてCIを軽くする（例: `python3 scripts/local_ci.py quick --workers 1 --heap-gib 4`）。合格基準を下げず、十分なRAMと容量があるときのみ総合CIを行う。低スペック機ではホスト検証やコンパイルのみを行い、公式PRの合否はデスクトップで登録する。
- 通常のローカルCIは契約から環境を選択し、実効ツールバージョンとフィンガープリントを `result.json` に記録する。旧結果・環境が異なる結果からはDebugの合格を再利用しない。CIをノートPCで代替するときも、同時にデスクトップから同じPRのステータスを登録しない。

- GitHubのPRテストマージコミットを専用のdetached worktreeで検証する。通常の作業checkoutとは別に、元のcheckoutの隣に `<repo>-local-ci` を作る。
- 1つの共通Gitディレクトリにつき公式CIの同時実行は1つ。Gradle・Kotlinデーモンと差分コンパイル、ビルドキャッシュを有効にし、各ビルド種別のテスト・Lintを1回、パッケージ作成を別の1回にまとめる。
- Gradleワーカー数は既定4、`--workers 1` から `4` で調整する。GradleとKotlinデーモンの各ヒープ上限は既定8GiBで、`--heap-gib 4` から `12` で調整する。実行中に空き容量25GiBを確保できなくなった場合は失敗として停止する。
- 既定の総時間上限はquick 20分、integration 60分、promotion 135分。Tokenizer対象のpromotionは225分。`--timeout-minutes` で短くできる。待機やタイムアウトを合格として扱わない。
- `--offline` はキャッシュ済み依存を使う。初回や依存更新時はオンラインで実行する。既存の固定音声資産・ネイティブソースは専用worktreeで再利用する。
- 検証ログと `result.json` は共通Gitディレクトリの `lami-local-ci/` に保存する。直近10回のログを保持し、Tokenizerの一時APKは検証結果の保存後に破棄する。APK/AABの自動アップロードは行わない。

GitHubの必須ステータスはfutureの `Local CI / integration` とmainの `Local CI / promotion`。合否は認証済みのローカルGitHub CLIから、PRのテストマージコミットとheadコミットに登録する。baseがheadの祖先であり両コミットのソースツリーが一致することを検証してから登録する。ブランチ保護で最新baseの取り込みを必須にする。main向けのheadは同一リポジトリのfutureに限る。PR更新後は新しいマージコミットの合格が必要となる。ステータスAPIはリポジトリ所有者の認証を使うため、その認証を保持するPCで信頼できるブランチを検証する。

GitHub-hostedのAndroid、Tokenizer、SIWC、Refactor Loopは例外時の手動実行用として残す。通常運用では無効化し、古いブランチからの重複実行も防ぐ。公開リポジトリなので開発PCに外部PRを自動実行するセルフホストランナーを登録しない。

Kotlin 2.3.0のローカルCIは、差分コンパイルを使えるKotlinデーモンで起動する。コミットSHAとPR番号はAPKのBuildConfigに保持し、コンパイル時定数としてアプリ全体に埋め込まない。

Debugの重複実行を避けるため、直近24時間の実際の合格記録にDebugテスト・Lint、JNI検証、APK、マニフェスト、Room検証の成功ログが揃い、Gitの差分が空またはCI制御スクリプトとそのテスト・手順書・AGENTS.mdだけに限られる場合は、Debugの合格記録を再利用する。その他の変更ではDebugを再実行する。ホスト検証とmain向けRelease・必要なTokenizer検証は省略しない。再利用元のSHAと結果への参照を新しいCI結果に記録する。全Debug検証を改めて行いたい場合は `--fresh-debug` を指定する。
