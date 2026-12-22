# Android Release の署名と配布

通常のローカルCI・Android CIは未署名の `standardRelease` APK/AABを検証する。
`dispatchExperiment=standard` のみRelease variantを持ち、実験flavorはDebugで検証する。
本番配布候補は、ローカルCIを合格して保護された `main` に昇格済みのコミットを対象に、
[Prepare signed Android release](../.github/workflows/android-release.yml) で作成する。

## GitHub Environment

リポジトリのSettings → Environmentsで、次の環境を使用する。

| Environment | 署名する成果物 | 使用する鍵・照合する証明書 |
| --- | --- | --- |
| `android-release-apk` | 直接配布用APK | アプリの配布署名鍵とその証明書 |
| `android-release-play` | Google Playアップロード用AAB | Play Consoleに登録したアップロード鍵とその証明書 |

両環境とも許可するデプロイ元ブランチは `main` のみとし、リポジトリ所有者の承認を要求する。
管理者による承認ルールのバイパスも無効にする。
実行者はリリース内容と環境を確認し、承認後に環境の署名情報へアクセスできる。
ソースのブランチ保護と環境の保護を併用する。

各環境に以下を登録する。署名用途ごとに環境を選択し、既存アプリの更新時は登録済みの鍵を使う。

| Environment設定 | 内容 |
| --- | --- |
| Secret `SIGNING_KEYSTORE_BASE64` | JKSまたはPKCS12 keystore全体の1行Base64 |
| Secret `SIGNING_STORE_PASSWORD` | keystoreパスワード |
| Secret `SIGNING_KEY_PASSWORD` | 秘密鍵パスワード（PKCS12では同一の場合がある） |
| Secret `SIGNING_KEY_ALIAS` | 承認済みの秘密鍵エイリアス |
| Variable `SIGNING_CERT_SHA256` | 信頼済みの署名証明書のSHA-256（64桁の16進数、コロン区切り可） |

証明書のフィンガープリントは既存の配布APKや信頼済み証明書、Play Consoleの
アップロード鍵証明書から取得する。Play App Signingの配布用アプリ署名鍵はGoogle Play側で
管理される。Play向け環境の証明書はアップロード鍵のものを設定し、Playが生成した配布APKの
証明書はPlay Consoleのアプリ署名鍵証明書と照合する。

keystoreとパスワードは環境のSecretsで管理する。keystoreはサイン処理中だけ
一時ディレクトリに0600権限で作成し、処理終了時に削除する。
パスワードは署名ツールに環境変数で渡す。通常のGradle実行には署名情報を渡さない。

## 手動リリース

1. `main` への昇格とローカルCIの合格を確認し、配布を承認した `versionCode` を記録する。
2. Actionsの「Prepare signed Android release」でブランチ `main`、`target`（`apk` または
   `play`）、承認済みの `version_code` を指定して実行し、対応する環境のデプロイを承認する。
3. ジョブは署名情報を必須とし、Standard ReleaseのAPK/AABをビルド・検証する。実際の
   APKメタデータと署名対象のmanifestからvariant、application ID
   `io.github.ninbyo02.lami`、version code、非Debug構成を確認する。
4. APKは `apksigner`、AABは `jarsigner` で署名し、APK署名またはAABの全署名対象エントリを
   検証する。署名証明書が承認済みフィンガープリントと一致し、署名後のmanifestも一致した
   場合に限り、配布候補と `release.json` がActionsの成果物として取得できる。
   鍵・パスワード不足、入力の署名済み、実験用アプリID、版数・証明書不一致はエラーとなる。
5. `release.json` の成果物SHA-256、version code、署名証明書、対象コミットを確認し、
   APKは承認済み配布先へ、AABはPlay Consoleにアップロードする。
   Play App Signingで配布されるAPKはPlay側のアプリ署名証明書で検証する。

本番のSecrets・証明書を登録するまで、リリースジョブは設定不足で失敗する。
ローカルCIの署名テストは一時テスト鍵を使用するため、本番鍵を必要としない。

関連Issue: [#2815](https://github.com/ninbyo02/lami-android/issues/2815)。
