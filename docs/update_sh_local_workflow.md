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

## 実端末の更新と並行作業

同じAndroid端末・アプリIDについて、専用worktreeと共有ローカルブランチ
`local/device/<端末ID>/<アプリID>` を1つだけ使う。端末IDはADBで取得した
ハードウェアシリアルのSHA-256である。Wireless ADBのホストや接続ポートが
変わった場合も同じ管理対象になる。Gitの共通ディレクトリの
`lami-device/<端末ID>/<アプリID>/state.json` にソース、未統合コミット、
APKの検証記録を保存する。ユーザー共通の
`~/.local/state/lami-android/devices/<端末ID>/device.lock` でインストールを直列化し、
別のGit cloneから同じアプリを二重管理する操作も停止する。 複数のPC・アカウントで作業する場合は、
管理ブランチのある1つの更新環境へ実機インストールを集約する。別環境からの直接ADB
置換は共有ロックの対象外なので、管理コマンドの現物照合で検出する。

### 初回の登録

最新の `origin/future` を含むcheckoutから、全worktreeで使用するGitエイリアスを
有効にする。エイリアスはその時点の `origin/future` にある管理スクリプトを読み込む。
古いworktreeでも `git lami-update here-install --host HOST --port PORT` を使用できる。

```bash
./update.sh device enable
git lami-device status --serial HOST:PORT
```

既存の実機インストールについては、ビルドに使用したコミットと同一のAPKを確保し、
初回だけ登録する。既存の端末用worktreeを使う場合は、そのworktreeが
cleanであり、登録するAPKのソースコミットを含むことを確認する。

```bash
git lami-device register --serial HOST:PORT \
  --worktree /path/to/clean-device-worktree \
  --source FULL_COMMIT_SHA --apk /path/to/verified.apk \
  --gradle-arg=--offline --gradle-arg=-Plami.standardNpuRuntimeEnabled=false
```

`--worktree` を省略すると専用worktreeを新規作成する。必要なローカルSDK、
QAIRT、モデルや音声AARなどのignored資産とGradleオプションを専用worktreeに
設定する。`--gradle-arg=...` は登録時に保存し、deploy時の追加引数も使用できる。
複数の値がある場合はこのオプションを繰り返す。Gradleのタスクは管理スクリプトが
選択するため、`--max-workers=4` のようにオプションと値を一体で指定する。
対象アプリが未インストールの場合は最初のdeployで管理ブランチを作成できる。

既に端末が別APKに置き換わった場合でも、過去に実測した正確なハッシュが記録に
あれば、`register` に `--verified-sha256 PREVIOUSLY_VERIFIED_SHA256` を追加して
以前の検証済みソースを管理起点に登録できる。この場合、端末にある現在のAPKとの
不一致が表示され、再照合までインストールは停止する。

### 日常の更新

各作業worktreeでは変更をコミットし、そのコミットを共有管理コマンドに渡す。
標準アプリIDは `io.github.ninbyo02.lami` である。

```bash
git lami-device deploy --serial HOST:PORT --include "$(git rev-parse HEAD)"
# 別の作業ブランチも明示的に含める場合
git lami-device deploy --serial HOST:PORT --include feature/some-fix --include fix/another-fix
git lami-device status --serial HOST:PORT

# 従来の更新コマンドからも同じ管理経路を利用する
./update.sh here-install --host HOST --port PORT
```

管理コマンドは、`--include` で渡されたコミットを排他ロックの待機前に
ローカルの `refs/lami-device/...` に固定する。ロック取得後、最新の `origin/future`、
管理済みのコミット、固定済みの未統合コミットを専用worktreeへマージする。
管理ブランチの過去のheadを先祖として保持する。ロックの待機中に処理が中断された場合や、
ビルド・マージが失敗した場合も、固定済みコミットは次回の統合対象に残る。
作業ブランチやworktreeを削除してもGitのガベージコレクションで失われない。
ビルド中の新たな提出はインストール前に確認し、未統合ならソースを統合し直す。ソース統合だけ実行する場合は
`deploy` の代わりに `prepare` を指定する。競合中や別作業の実行中にソースを
登録するだけの場合は `queue --include <コミット>` を使う。

競合が起きた場合は管理コマンドが専用worktreeのパスを表示して停止する。
そのworktreeで両側の変更を確認し、競合を解消してマージコミットを作成する。
`deploy` を再実行すると残っているコミットと最新のfutureを確認してからビルドする。

端末更新はAPKの実際のアプリID・署名・`BuildConfig.GIT_SHA`・フルGitコミット
およびツリー・SHA-256・同梱のassets/libを照合する。ビルド中にfutureが進んだ場合は
追加コミットを統合して再ビルドする。管理ブランチの先端を作成した以前のAPKや、
以前登録したAPKの資産・ネイティブライブラリを意図せず欠落させたAPKは停止する。
意図的な資産削除には `--allow-removed assets/example.gguf` を対象ごとに指定し、
`--removal-reason '削除理由'` を添える。

実機でLAMIの音声アシスタントが既に選択されている場合はAPK照合後にAndroidとの
サービス接続も確認する。更新直後に接続が戻らない場合は、選択済みコンポーネントの
再接続を試みる。接続できない場合はその状態を表示する。

外部でビルドしたAPKを使う場合は、そのビルド元のcleanなcheckoutで
`install-apk` を実行する。ビルド記録にあるSHA-256を渡す。ソースが管理ブランチ、
待機中のコミットおよび最新のfutureを含む場合に限って、同じ検証でインストールする。

```bash
git lami-device install-apk --serial HOST:PORT \
  --source FULL_COMMIT_SHA --apk /path/to/app.apk --sha256 EXPECTED_APK_SHA256
```

`update`、`here-install`、`test --install`、`promote --install` は全て同じ
管理経路に入る。`test --install` は指定したコミットを最新の管理ブランチに統合した
版をテストする。特定の古いコミットをそのまま確認する場合は `test --build`、
別アプリIDの診断、または専用エミュレータを使用する。`update --stash` で変更が
復元された場合は、実機に含める変更をコミットするか、明示的な `--wip` を使う。
`--dry-run` は引き続きGitの更新だけを実行する。

### APKが入れ替わった場合と中断時の復旧

`status` は端末APKの照合結果に加えて、管理ブランチのソースツリーと既知のfuture、
待機中のコミットの状態を表示する。管理外の操作でAPKが入れ替わると、
`status` と次のdeployで不一致が検出される。観測した異常なAPKのSHA-256と
その時点の管理headを共有管理ディレクトリの `drift/` に保存する。
端末に実際に入っているAPKのビルド記録・ソースコミットを突き止め、両方の履歴を
保持してから更新する。

```bash
git lami-device reconcile --serial HOST:PORT \
  --source OBSERVED_SOURCE_COMMIT --apk /path/to/observed.apk --sha256 OBSERVED_APK_SHA256
git lami-device deploy --serial HOST:PORT
```

大きな競合がある場合は `reconcile --record-only` で現端末の検証済みAPKと
ソースを登録して、統合すべきコミットを共有記録に残せる。別APKへの置換前に
実測したAPKとソースを保存済みの場合は、`--record-only --previously-verified`
で以前の検証記録と資産情報も登録できる。次の `prepare` または
`deploy` がこれらを統合する。ソースやハッシュが特定できないAPKを登録したり、
管理記録を書き換えて不一致を無視したりする運用は避ける。

インストール直前に候補のAPKを共有管理ディレクトリへハッシュ名で保存し、
未完了トランザクションを記録する。端末内のAPKと候補のSHA-256が一致してから
検証済み記録に切り替える。プロセスが中断された場合も次回のstatus/deployで
端末の現物を照合して復旧する。現在と直前の検証済みAPK、および全検証記録を保持する。
端末に対する通常の上書きはデータを保持する。`--clean-install` は明示指定した場合に
候補の検証後にのみ行う。

別アプリIDの診断用APKも `device_update.py probe-install --serial HOST:PORT
--package DIAGNOSTIC_APPLICATION_ID --apk PATH` で端末ロックとSHA-256照合を使う。
管理対象のAPKを指定すると既に検証済みの端末APKとの一致を確認する。別のAPKを使う
診断では、先にdeployまたはinstall-apkで管理対象を更新する。インストルメンテーション
用のtest APKや、専用エミュレータの独立テストは対応する検証手順を使用する。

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

本番の署名・配布候補作成は [Android Releaseの署名と配布](android-release-signing.md) の手順に従う。

## CIの実行環境と上限

ローカルCIはLinux、JDK 21、Android SDK 36、Build Tools 36.0.0、NDK 28.2.13676358、Python 3.11以降、Cargo/Rust、Git、GitHub CLIを使う。Tokenizerのネイティブ検証には既存の固定CMake・Ninjaも必要となる。

- GitHubのPRテストマージコミットを専用のdetached worktreeで検証する。通常の作業checkoutとは別に、元のcheckoutの隣に `<repo>-local-ci` を作る。
- 1つの共通Gitディレクトリにつき公式CIの同時実行は1つ。Gradle・Kotlinデーモンと差分コンパイル、ビルドキャッシュを有効にし、各ビルド種別のテスト・Lintを1回、パッケージ作成を別の1回にまとめる。
- Gradleワーカー数は既定4、`--workers 1` から `4` で調整する。GradleとKotlinデーモンの各ヒープ上限は既定8GiBで、`--heap-gib 4` から `12` で調整する。実行中に空き容量25GiBを確保できなくなった場合は失敗として停止する。
- 既定の総時間上限はquick 20分、integration 60分、promotion 135分。Tokenizer対象のpromotionは225分。`--timeout-minutes` で短くできる。待機やタイムアウトを合格として扱わない。
- `--offline` はキャッシュ済み依存を使う。初回や依存更新時はオンラインで実行する。既存の固定音声資産・ネイティブソースは専用worktreeで再利用する。
- 検証ログと `result.json` は共通Gitディレクトリの `lami-local-ci/` に保存する。直近10回のログを保持し、Tokenizerの一時APKは検証結果の保存後に破棄する。APK/AABの自動アップロードは行わない。

GitHubの必須ステータスはfutureの `Local CI / integration` とmainの `Local CI / promotion`。合否は認証済みのローカルGitHub CLIから、PRのテストマージコミットとheadコミットに登録する。baseがheadの祖先であり両コミットのソースツリーが一致することを検証してから登録する。ブランチ保護で最新baseの取り込みを必須にする。main向けのheadは同一リポジトリのfutureに限る。PR更新後は新しいマージコミットの合格が必要となる。ステータスAPIはリポジトリ所有者の認証を使うため、その認証を保持するPCで信頼できるブランチを検証する。

GitHub-hostedのAndroid、Tokenizer、SIWC、Refactor Loopは例外時の手動実行用として残す。通常運用では無効化し、古いブランチからの重複実行も防ぐ。公開リポジトリなので開発PCに外部PRを自動実行するセルフホストランナーを登録しない。

Kotlin 2.3.20のローカルCIは、差分コンパイルを使えるKotlinデーモンで起動する。コミットSHAとPR番号はAPKのBuildConfigに保持し、コンパイル時定数としてアプリ全体に埋め込まない。

## 依存グラフの棚卸し

通常のintegration・promotion CIは、全有効variantのcompile/runtime classpath、JVM・Androidテスト、
KSPプロセッサ、GenieXのAAR取得構成を `:verifyDependencyAudit` で解決・検証する。
`gradle/dependency-audit.json` はレビュー済みの直接宣言、選択されたモジュールと版、
競合・制約により別の版が選択された要求を記録する。Gradleが解決した結果をこの記録と照合する。
未解決、直接指定からの意図しない版の変更、compile/runtimeの共通モジュールの版不一致、
レビュー済み依存の消失・追加・版変更はCIで失敗する。
`:verifyDependencyClasses` は有効なアプリ・instrumentation APKすべてのAGP重複クラス検証を実行する。

依存を意図して変更した場合は、非NPUの通常CIと同じ構成で実際の解決を確認する。

```bash
./gradlew -Plami.allowMissingQairt244Jni=true -Plami.standardNpuRuntimeEnabled=false \
  -Plami.voiceAuditionSherpaAar=app/libs/sherpa-onnx-1.13.6.aar :reportDependencyAudit
./gradlew -Plami.allowMissingQairt244Jni=true :app:dependencyInsight \
  --configuration standardDebugRuntimeClasspath --dependency okhttp
python3 scripts/verify_dependency_audit.py \
  --graph build/reports/dependency-audit/graph.json \
  --baseline gradle/dependency-audit.json --write-baseline
git diff -- gradle/dependency-audit.json
```

対象variantの `dependencies --configuration <構成名>` と `dependencyInsight`、
ソース・マニフェスト・ネイティブ資産への影響を確認し、意図した差分だけをコミットする。
正式CIの完全なグラフは各実行のログディレクトリの `dependency-graph.json` に保存される。
固定したQAIRTや別のローカル音声AARを使う実験構成は、通常の棚卸しに加えて既存のvariant別ネイティブ検証を行う。
初回の調査結果と維持理由は [依存棚卸し #2975](reviews/2026-12-23-dependency-audit.md) を参照する。

## ネイティブ依存関係の検証

`./gradlew :app:verifyLiteRtLmVariantDependencies` は全有効variantのcompile/runtime classpathから実際に解決されたLiteRT-LM、MediaPipe GenAI、QualcommのAARを取得し、バージョン、JNIメソッド、ABI別のライブラリを検証する。Standard Debug/ReleaseのLiteRT-LMは0.11.0、`npuExperimentDebug`は0.10.0を使用する。`scripts/check_litertlm_flavor_dependencies.sh` は追加でStandard両構成の`dependencies`と`dependencyInsight`の結果を保存する。

各variantの `assemble` と `bundleStandardRelease` は同梱されたライブラリを検査する。個別のJNIマージは `:app:verifyStandardDebugLiteRtLmNativeMerge` のように検証できる。StandardのローカルQAIRT構成はSDK、LiteRT/LiteRT-LMのソースコミット、チェックサムを照合する。独自のQualcommスタックを配置する実験構成はMavenのQNNランタイムを除外する。最小GPU候補のローカルコピーは解決済みAARと同一であることを確認する。異なるJNI API、意図しないネイティブライブラリ、重複プロバイダーを含むAPK/AABは検証に失敗する。

ビルドツールはKotlin 2.3.20、AGP 8.13.2、Gradle 8.13、JDK 21を使用する。公式の互換性範囲は [Kotlin Gradleプラグイン](https://kotlinlang.org/docs/gradle-configure-project.html#apply-the-plugin)、[AGP 8.13のリリースノート](https://developer.android.com/build/releases/agp-8-13-0-release-notes)、[GradleのJava互換性](https://docs.gradle.org/current/userguide/compatibility.html#java)で確認できる。

Debugの重複実行を避けるため、直近24時間の実際の合格記録にDebugテスト・Lint、JNI検証、APK、マニフェスト、Room検証の成功ログが揃い、Gitの差分が空またはAndroidビルド入力に影響しないCI・端末更新制御スクリプトとそのテスト・手順書・AGENTS.mdだけに限られる場合は、Debugの合格記録を再利用する。その他の変更ではDebugを再実行する。ホスト検証とmain向けRelease・必要なTokenizer検証は省略しない。再利用元のSHAと結果への参照を新しいCI結果に記録する。全Debug検証を改めて行いたい場合は `--fresh-debug` を指定する。
