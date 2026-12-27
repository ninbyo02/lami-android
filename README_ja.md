# LAMI Android

[English README](README.md)

LAMI（ラミィ）は、Android端末内のモデルや自分で運用する推論サーバーと会話できるAIアシスタントです。ラミィのスプライトが聞き取り・考え中・発話の状態を表情で伝えます。テキストや添付に加え、対応端末ではライブ会話も使えます。

**開発中 · Android 14以降**

[はじめ方](#はじめ方) · [機能](#機能) · [開発](#開発)

## スクリーンショット

| [ラミィとのチャット](assets/screenshots/emulator-chat.png) | [モデルの選択](assets/screenshots/emulator-inference-target.png) | [スプライトエディター](assets/screenshots/emulator-sprite-editor.png) |
| :---: | :---: | :---: |
| <img src="assets/screenshots/emulator-chat.png" alt="ラミィと出発前の準備についてやり取りしているチャット" width="236"> | <img src="assets/screenshots/emulator-inference-target.png" alt="サーバーとローカルの推論先やモデルを選べるLami コントロール" width="236"> | <img src="assets/screenshots/emulator-sprite-editor.png" alt="ラミィの9つの表情が並ぶスプライトエディター" width="236"> |

Android 15エミュレーターでStandard Debugを撮影しました。チャットにはテスト用サーバーのサンプル応答を使っています。 [撮影情報](assets/screenshots/README.md)

## はじめ方

### ビルドとインストール

Android 14以降の端末またはエミュレーター、JDK 21、[開発欄に記載したAndroidビルドツール](#開発)を用意します。`adb` にAndroid端末を1台接続した状態で実行します。

```bash
git clone https://github.com/ninbyo02/lami-android.git
cd lami-android
./gradlew -Plami.allowMissingQairt244Jni=true :app:assembleStandardDebug
adb install -r app/build/outputs/apk/standard/debug/app-standard-debug.apk
```

### 最初のメッセージを送る

#### 推論サーバーに接続する

1. PCで推論サービスを起動し、モデルを用意します。**設定**の下部にある **サーバー設定 → PCを追加** でPCのLANアドレスを入力します。同じPC上のエミュレーターからは `10.0.2.2` を使います。
2. プリセットを選ぶか、PCの登録後に **サービスを追加 → OpenAI互換** を選びます。サービスの詳細で必要なポート・APIパス・接続キーを入力し、**接続を確認**して保存します。一覧から接続先を選びます。
3. チャット上部のモデル名から **Lami コントロール** を開き、推論先の **サーバー** とモデルを選んで短い文章を送ります。

#### 端末内でモデルを動かす

**設定 → ローカルモデル**から、対応するLiteRT-LMモデルまたはGenieX用GGUFを取り込みます。チャットで **Lami コントロール** を開いて **ローカル** を選び、短い文章を送ります。使える推論経路はビルド・モデル・端末に依存します。 [モデルのダウンロードとセットアップ](docs/model-setup.md)

## 機能

**[ユーザー向け全機能カタログ](docs/user_feature_catalog_ja.md)** — 細かな操作・設定条件・現行実装と開発中の機能を区別した一覧です。

開発版の機能を紹介します。実験段階の機能には、追加のランタイムや端末の条件があります。`main` で確認した構成は[検証状況](#検証状況)を参照してください。

### 実装済み / 利用可能

| 分野 | 実装されている範囲 |
|---|---|
| チャットと履歴 | Jetpack Composeのチャット、ストリーミング表示、Markdown・コードブロック、添付、Roomによる会話保存、チャットタイトル検索。 |
| ライブ会話 | ラミィを見ながら音声で会話。カメラの切り替えと操作ロック。チャット用モデルと対応する音声認識が必要。 |
| 画面についての音声質問 | 標準アシスタントとして呼び出した時点の画面を取得し、画像対応モデルで回答。[設定と操作方法](#表示中の画面について音声で質問する) |
| リモートモデル | 推論サーバーを登録し、チャットでモデルを選択。メディア・ツール対応はサーバー／モデルと機能確認結果に依存。 [対応サーバー](#リモートバックエンド) |
| ローカルモデルの操作 | モデルの取り込み・選択、バックエンド選択、ライフサイクル管理、推論統計、診断。推論ランタイム自体は下記の実験段階。 |
| エージェントのツールとスキル | 回数に上限のあるツール実行、Web検索、端末時刻・天気ツール、対象を限定した家電操作。同梱の `web-search`・`google-calendar`・`device-motion`・`link-test-payment` スキルをアプリから読み込み。 |
| 日常生活支援 | 現在時刻・天気・現在地、タイマー・単発リマインダー、対応センサー。 |
| Spaces | HTML/TypeScriptの個人用画面の保存・改版・復元、配置、対応サービスの閲覧連携。 |
| タスクセンター（限定MVP） | 永続Task/Step/承認、端末状態確認・承認デモ・今週のカレンダー照会、履歴・対応する再開。 |
| Drive Lite | 数値の検算・単位換算・しきい値比較、平衡三相Y結線の計算・一括検算。 |
| 飲み物メニュー | 端末内OCRによる撮影メニューの読取・候補確認、料理に合う飲み物の提案。 |
| カレンダー | 日本語の文章／端末内日本語OCRから、確認後に日時指定の単発予定を登録。端末に同期されているカレンダーの予定を照会。 |
| Linkテスト決済 | 認証済みのPC接続とLink CLIを使い、円建てのテスト支払い要求を作成し、本人承認とテスト用仮想カードの発行を確認。[設定と使い方](tools/codex_bridge/README.md#linkテスト決済) |
| 水平器 | 加速度センサーによる傾き・揺れの測定、継続測定、音声案内、中心保持中の無音化。 |
| HTML | 完成したHTMLを「ダウンロード → LAMI」へ保存し、インストール済みブラウザで実行。センサーAPI向けのローカル実行経路も実装。 |
| PCのCodex | 選択中の対応サービスとモデルを使う、認証付きのCodex CLIブリッジ。 [PC側の設定と対応サービス](tools/codex_bridge/README.md) |
| 音声入出力 | 対応端末のAndroid端末内日本語音声認識、Android TTS、音声選択、返答の再生制御。 |
| スプライト | 状態別アニメーション、設定の永続化、設定 → デバッグツール内のPNGスプライトエディタ。 |
| モデル動作確認 | 画像・動画の映像・動画の音声トラック・関数呼び出しの結果を永続化。各項目の最新50件を保持。 |

### 実験段階

- 汎用HTTPS MCP・Google Workspace MCP：明示的なツール選択・引数確認・今回のみの承認。Google連携は専用の認証設定と実環境での検証が必要です（[MCP接続手順](docs/mcp_workspace_mvp_ja.md)）。
- SESAME／WiFiモジュール2連携（2026-12-14追加）：接続設定、クラウドの状態・電池表示、確認付き施錠、端末の本人確認を伴う解錠を実装。**設定 → セサミの鍵**、またはチャットの「セサミ」から開けます。実際の鍵と端末での検証は未実施です。[設定方法と動作範囲](docs/sesame-wifi2-integration.md)。
- LiteRT-LMによるローカルCPU／GPU推論、モデルに依存する画像・音声・動画入力、エンジン保持・再利用、性能調整。
- Qualcomm NPU推論。条件付きのConversation API経路と非同期の部分応答を実装。Automaticの選択候補にも適格な設定済みNPUモデルを含みますが、対応ビルド・native runtime・モデル・端末が必要です。
- GenieXによるGGUF推論とストリーミング。バックエンド・モデル・端末ごとに利用条件があります。
- Qwen・Supertonicなどのニューラル音声、ストリーミング発話、読み・韻律調整、アクセラレーター別の音声ランタイム。対応するモデル資産とランタイムが必要です。
- 対応するQualcomm Voice Activation端末での省電力DSP待機。設定の「LAMIのADBペア設定」からワイヤレスデバッグの6桁コードを通知へ入力して初回の接続を許可できます。端末再起動後はワイヤレスデバッグが有効な場合に接続を再試行します。従来のShizuku接続はLAMIのペア設定まで利用できます。
- 独立したReazonSpeech／Sherpa ASRの基盤。現在のチャットのマイク導線はAndroidの端末内認識を使い、この基盤を標準の認識器とはしていません。
- モデルとツールの互換性、対応端末の拡大。機能確認の成功は、その確認時の構成に対する証拠です。

### 計画中

- 永続Task／Step／承認の限定MVPを汎用的な作業実行に拡張すること、および汎用長期記憶マネージャー。会話履歴・個別用途のキャッシュ・限定Task基盤は実装済みです。
- ADK Kotlinランタイムの統合。
- 任意の外部スキルパッケージの取り込みと実行。
- QRによるスプライト／パーソナリティ共有と、キャラクター画像・アニメーション・設定・スキルをまとめた共有形式。
- コントリビューションとリリース手順の追加整備。

<details>
<summary>機能ごとの操作・連携手順</summary>

### ライブ会話の操作ロック

ライブ会話画面右上の開いた錠のボタンを押すと、閉じた錠に切り替わります。音声会話とカメラを続けたまま、タッチ操作や「戻る」による誤終了を防ぎます。解除するには「2秒長押しでロック解除」を連続して2秒押してください。指を離したりボタンの外へ移動した場合は長押しをやり直します。

ライブ会話は画面外のタップでは閉じず、ロック解除後も終了ボタンや「戻る」で確認画面を表示します。会話中は自動消灯を防ぎ、終了時に元の設定へ戻します。

### 表示中の画面について音声で質問する

Androidの標準アシスタントにLAMIを選択し、画面の内容とスクリーンショットの使用を許可します。画像入力に対応したモデルを選び、読み上げを有効にしてください。別のアプリを開いた状態でAndroidのアシスタント操作またはウェイクワードで呼び出し、「この画面を説明して」「このエラーの原因は？」「この問題を解いて」と質問できます。

呼び出し時に取得した画面は、画面についての質問を受け付けた場合だけ画像添付として使用します。端末内の画像対応モデルを選択すれば端末内で処理できます。画面の取得を許可していない場合は取得できない旨を案内します。

### 飲み物メニューからのおすすめ

チャットの **＋ → 飲み物メニュー** で店のメニューを撮影し、読み取った候補を確認してください。ラミィがその中から飲み物と合わせやすい料理を提案します。ページは追加撮影でき、料理やノンアルコールで候補を絞れます。

撮影と文字の読み取りは端末内で行います。写真は候補の確認後に、読み取った候補は **会を終了** したときに破棄します。日本酒・焼酎の銘柄検索では、選んだ銘柄名をDuckDuckGoに送信し、取得できた資料を飲み方や料理の提案に使います。

### Googleカレンダーへの予定登録と照会

予約画像を添付して「この予約をGoogleカレンダーに登録して」と送信するか、**＋ → カレンダーに登録**を選んでください。同梱の端末内日本語OCRで予定の情報を読み取り、選択中のチャットモデルに画像処理機能は必要ありません。文章だけでも利用できます。下書きを確認・修正し、カレンダーの読み書き権限を許可して、書き込み可能で同期が有効なGoogleカレンダーを選び、**登録**を押してください。

医療機関名は元画像の切り抜きを確認画面に表示し、照合を求めます。OCR候補が一致しない場合は自動で決めません。医療機関名を直すと、自動生成したタイトルと場所にも反映されます。日時が不明・曖昧な場合は保存前に確定してください。

「8時45分から9時30分まで移動時間を入れてください。19日。」でも、場所の指定なしで45分の移動予定の下書きを作れます。「19日」のように月を省略した場合は、端末の今日以降で次に来る指定日を使い、補った年月日を確認画面に表示します。

AndroidのCalendar Providerへ保存後、読み返して内容を確認し、同じ保存先・タイトル・日時・場所の予定は重複登録しません。同期を要求しますが、Google側への同期完了を保証するものではありません。登録は日時指定の単発予定に対応します。この導線では既存予定の編集・削除、繰り返し予定・終日予定の新規作成は提供していません。

「12月19日の予定を教えて」「19日の予定を教えて」「今日の予定は？」「今週の予定は？」「来週の予定は？」「再来週の予定は？」で、端末に同期されている実際の予定を照会できます。「来週のスケジュール」のような短い入力や、入力欄の「＋」→「予定を確認」からも利用できます。週は月曜〜日曜の7日間です。読み取り専用カレンダー、終日予定、繰り返し予定も対象です。月を省略した場合は次に来る指定日を使い、回答に実際の年・月・日を表示します。照会にはカレンダーの読み取り権限を使い、モデルを介さず読み出した結果をチャットに直接表示します。権限不足・同期先なし・読み取り失敗は、予定がない場合と区別して表示します。最大100件を表示し、超過時は省略を知らせます。Googleカレンダーを強制停止している場合は、一度手動で起動してください。

ライブ会話でも「来週の予定を教えて」と話すと、予定がその場に表示されます。ライブ会話の読み上げをオンにすると、結果を音声でも聞けます。予定の内容はライブ会話の画面で確認でき、後続の会話モデルへ渡す履歴には入りません。

TTSがオンの場合は、照会結果と保存確認済みの内容を選択中の音声で読み上げます。同期状態・タイムゾーンなどの表示用情報は省き、画面を開き直しても過去の結果は自動再生しません。Supertonicの日本語読み補正は音声に適用し、画面表記は変更しません。

### スペース

Homeのスペースから、チャットで作ったHTMLとTypeScriptを端末内で開けます。改版履歴、画像素材、サイドバーやタブへの固定に対応します。時計は端末時刻で更新され、天気はスペースで選択した地域の予報を表示します。受信一覧やファイル情報はAndroid側の画面で確認できます。

### Google Workspace MCPとSign in with ChatGPT

Workspace MCPはHomeのタスク画面、またはチャットの `/mcp Google Drive` などから開きます。Googleへの接続には専用OAuthクライアントを設定したWorkspace版を使います。ツールの実行前に引数を確認できます。 [Workspace接続手順](docs/mcp_workspace_mvp_ja.md)

Sign in with ChatGPTは、専用LinuxアカウントでCLIを開き、同じPCのブラウザーで認可します。設定画面からAndroidの開発実行経路の状態を確認できます。 [PC認証プレビュー](docs/codex_siwc_pc_preview_ja.md)

### スペースのGmail連携

スペースの **Gmail連携** を開き、Googleアカウントを選んで許可します。受信トレイの最新15通まで、差出人・件名・受信時刻・未読状態を表示します。スペースを開いたときと表示中の1分ごとに受信トレイを確認します。バックグラウンドでは15分間隔のAndroid定期ジョブを使い、実行時刻は通信状態や電力管理に従います。取得済みの一覧は端末内に保持し、最後の連携を解除したアカウントの一覧は削除します。 [Androidの定期ジョブ](https://developer.android.com/reference/android/app/job/JobInfo.Builder#setPeriodic(long))

実アカウントでの連携には、端末のGoogle Play開発者サービスと、Google CloudでのGmail APIの有効化、OAuth同意画面、Android用OAuthクライアントの設定が必要です。クライアントには、インストールするAPKのアプリIDと署名証明書のSHA-1を登録してください。開発ビルドの値は `./gradlew :app:signingReport` で確認できます。OAuthをテスト公開する場合は、使用するGoogleアカウントをテストユーザーに追加します。受信一覧の読み取りには `gmail.metadata` を使います。公開時には、このスコープに適用されるGoogleの確認手続きを進めてください。 [AndroidでのGoogle認証](https://developer.android.com/identity/authorization) · [Android用OAuthクライアントの設定](https://support.google.com/googleapi/answer/6158849) · [Gmail APIのスコープ](https://developers.google.com/workspace/gmail/api/auth/scopes)

### スペースのHotmail連携

スペースの **Hotmail連携** から、個人用のHotmailまたはOutlook.comアカウントでサインインします。受信トレイの最新15通まで、差出人・件名・受信時刻・未読状態を表示します。GmailとHotmailは同じスペースにそれぞれ連携でき、表示中は1分ごとに確認し、バックグラウンドではAndroidの定期ジョブで更新します。 [Microsoft Graphの受信一覧API](https://learn.microsoft.com/ja-jp/graph/api/user-list-messages?view=graph-rest-1.0)

配布するAPKで連携を有効にするには、Microsoft Entraで個人用Microsoftアカウントに対応するアプリを登録します。認証のAndroidプラットフォームにAPKのアプリIDと署名ハッシュを登録し、Microsoft Graphの委任されたアクセス許可 `Mail.ReadBasic` を追加します。署名ハッシュには、インストールするAPKの署名証明書のSHA-1をBase64にした値を使います。 [Androidの認証設定](https://learn.microsoft.com/ja-jp/entra/identity-platform/tutorial-v2-android) · [Microsoft Graphの権限](https://learn.microsoft.com/en-us/graph/permissions-reference#mailreadbasic)

ビルド時にGradleプロパティ `lami.hotmailClientId` にアプリケーション（クライアント）IDを、`lami.hotmailSignatureHash` に同じ署名ハッシュを指定します。利用者は初回の接続時にMicrosoftの画面で読み取りを許可します。

### スペースのGoogle Drive連携

スペースの **Google Drive連携** でGoogleアカウントを選びます。マイドライブのフォルダを開くか、共有フォルダのGoogle Driveリンクを指定して **このフォルダを表示** を押してください。スペースごとに1フォルダを連携でき、その直下にある更新日時の新しいファイルを15件まで表示します。ファイル名を押すとGoogle Driveで開きます。 [Drive APIのフォルダ内検索](https://developers.google.com/workspace/drive/api/guides/search-files)

スペースの表示中は1分ごとに確認します。バックグラウンドでは15分間隔のAndroid定期ジョブを使い、実行時刻は通信状態や電力管理に従います。取得したファイル一覧は端末内に保存され、連携を解除するとそのスペースの一覧を削除します。 [Androidの定期ジョブ](https://developer.android.com/reference/android/app/job/JobInfo.Builder#setPeriodic(long))

実アカウントで使うには、LAMIのAndroid用OAuthクライアントがあるGoogle CloudプロジェクトでDrive APIを有効にし、OAuth同意画面に `drive.metadata.readonly` を追加します。この権限はDrive全体のファイル情報を対象とし、連携後に定期確認する対象は選んだフォルダです。公開時には、制限付きスコープに適用されるGoogleの確認手続きを進めてください。 [AndroidのGoogle認証](https://developer.android.com/identity/authorization) · [Drive APIの権限](https://developers.google.com/workspace/drive/api/guides/api-specific-auth)

### スペースのGoogle Tasks連携

スペースの **Google Tasks連携** でGoogleアカウントを選び、表示するリストを1つ選びます。予定日が今日のタスクと予定日を過ぎたタスクを、未完了のものから各15件まで表示します。予定日は端末の暦日を基準に判定します。 [Google Tasks APIの予定日](https://developers.google.com/workspace/tasks/reference/rest/v1/tasks)

スペースの表示中は1分ごとに確認します。バックグラウンドの定期ジョブは15分間隔で登録し、実行時刻はAndroidの通信状態や電力管理に従います。取得した一覧は端末内に保持し、連携解除時にそのスペースの一覧を削除します。 [Androidの定期ジョブ](https://developer.android.com/reference/android/app/job/JobInfo.Builder#setPeriodic(long))

実アカウントで使うには、LAMIのAndroid用OAuthクライアントがあるGoogle CloudプロジェクトでGoogle Tasks APIを有効にします。OAuth同意画面にはタスクを読み取る `tasks.readonly` と、アカウント確認用の `openid`、`userinfo.email` を追加します。 [Google Tasks APIの権限](https://developers.google.com/workspace/tasks/auth) · [AndroidでのGoogle認証](https://developer.android.com/identity/authorization)

### HTMLの保存とブラウザ実行

完成したHTMLコードの**ダウンロード**から、**ダウンロード → LAMI**にUTF-8の `.html` ファイルを保存します。インラインのCSS・JavaScriptも保持します。生成中のコードにはこれらの操作を表示しません。保存後の**保存ファイルを開く**はAndroidのアプリ選択画面から開きます。

**ブラウザで実行**は、実行ごとにランダムな `.localhost` ホストと新しいポートを割り当て、ブラウザのサンドボックスで現在のHTMLを実行します。インラインCSS・JavaScript・埋め込みメディアはオフラインで動作できます。Content Security Policyで外部リソース、スクリプトからの通信、フォーム送信、フレーム、ワーカーを拒否し、サンドボックスでブラウザの保存領域へのアクセスも制限します。Chrome 152以降などのConnection Allowlist対応ブラウザでは、現在のページへの再アクセスだけを許可し、外部ページへの遷移・DNSプリフェッチ・WebRTCも制限します。旧ブラウザでは各ブラウザが対応するポリシーが適用されるため、信頼できない生成HTMLにはConnection Allowlist対応ブラウザを使用してください。[Connection Allowlists](https://developer.chrome.com/blog/connection-allowlist-announcement)

モーションセンサーは実行ごとに既定で無効です。傾き・加速度を使うHTMLでは、実行時に**モーションセンサーを許可**を選択してください。**センサー診断**も利用できます。センサー機能の可否はブラウザの許可・API対応・端末のセンサーに依存します。実行中のJavaScriptを止めるにはブラウザのタブを閉じてください。通知の終了操作またはセッション期限で端末内のサーバーが停止し、再読み込みにはLAMIから開き直す必要があります。保存・共有したHTMLファイルには元のソースが保持され、外部アプリで開く際はそのアプリのポリシーが適用されます。

### 水平器と音声案内

「水平器を開始して」などの依頼で、加速度センサーによる継続測定を開始します。傾きと揺れを表示し、音声間隔は3／5／10秒、水平の目安は0.5／1／2度を選べます。中心を保持している間は繰り返し発話を抑えます。測定画面から停止でき、角度は端末センサーによる目安です。

### 三相Y結線の一括検算

**＋ → 数値を検算 → 三相Y結線を一括検算**で、同じ負荷の平衡Y結線を最大256件まとめて検算できます。行ごとに線間電圧を入力します。相電圧・線電流・消費電力の解答を空白かタブで続けると、行ごとの一致と検算値が表示されます。

SM8750でNPUを試す場合は、lami-ozaki2の検証済み `sm8750_htp_context.bin` を `artifacts/ozaki2/` に置くか、`-Plami.ozaki2HtpContext=/path/to/sm8750_htp_context.bin` で指定し、QAIRTを含むStandardビルドを作成します。NPUの積和はCPUで厳密に照合し、NPU経路が失敗した場合はCPUで検算します。

### エージェントのツールとCodex

用途を限定したツールの処理と、回数に上限のある家電操作エージェントを実装しています。実行可能な操作は、設定したサービス・権限・モデルの対応・各処理の確認ルールに依存します。同梱スキル文書の読み込みは、任意のスクリプトや外部スキルを実行する仕組みではありません。

**CodexでPC作業**をオンにすると、PCブリッジが選択中の対応サービスとモデルを専用のCodex app-serverプロセスへ渡します。オフにすると通常の推論接続へ戻ります。PCでのファイル編集・コマンド実行には、Codex CLI、PC接続先・接続キー、Responses APIとツール呼び出しに対応したサービスが必要です。 [PC側の設定と制約](tools/codex_bridge/README.md)

### スプライト編集とアニメーション設定

**設定 → デバッグツール**から**Sprite Editor**と**Sprite Settings**を開けます。エディタではPNG取り込み、選択領域の編集、コピー／貼り付け、Undo／Redo、パレット・色の調整、背景除去、リサイズ、口枠の設定と合成プレビュー、ローカル保存、PNG書き出し、現在のスプライトへの適用ができます。端末内のSaveとPNGのExportは別の操作です。

Sprite Settingsでは、状態別のフレーム列・間隔・挿入アニメーション、通常枠・顔アップ枠、口枠の部分合成と口形を調整し、プレビュー・保存・設定JSONのコピーができます。チャット、ライブ会話、Aboutの実表示をライト／ダークで確認できます。QR共有とパーソナリティ一式の共有形式は計画段階です。

キャラクター画像の推奨仕様は透過PNG、288×288px、3×3（各セル96px、通常切り出し88px）です。[スプライト画像の制作ガイドと設定方法](docs/ui/SPRITE_IMAGE_SPEC_JA.md)には、透過PNG/SVGのガイド、推奨表情配置、口枠の作り方、顔アップ範囲の調整方法を掲載しています。

</details>

## モデルのダウンロードとセットアップ

セットアップガイドでは、版を固定したNemotronのGGUF・mmprojと日本語音声認識モデルの入手方法を案内しています。LAMI Supertonic 3 Light5とLaya SM8750は、GitHubと同じアカウント名 `ninbyo02` で配布を準備中です。 [モデルのセットアップ](docs/model-setup.md) · [Hugging Faceのプロフィール](https://huggingface.co/ninbyo02) · [配布資料](distribution/huggingface/README.md)

Light5の基本セットとGPU・NPU用追加データは、**設定 → 音声・補助モデルの取り込み**からフォルダまたはZIPを選んで取り込めます。保存後は音声モデル試聴で確認し、チャットの読み上げに適用します。対応端末・ランタイムの条件はセットアップ案内を参照してください。Layaの取り込みはDebug版のみです。

## CodexでPC作業

LAMIで選んだローカルモデルで、Linux PC上のCodexにファイル編集やコマンド実行を依頼できます。PCのセットアップでLemonade・Ollama・Strata・YASAKANIなどを検出し、LAMIの **「設定 → サーバー設定 → QRでPCを追加」** から複数のバックエンドを一括登録できます。 [LAMI Codexの導入手順](tools/codex_bridge/README.md#はじめてのセットアップ)

### 自宅の PC に SSH で接続する

通常の接続は HTTPS が標準です。同じ LAN の PC に SSH で接続する場合は、次の手順で登録します。

1. PC で Codex ブリッジと推論サーバーを起動し、SSH ゲートウェイを `serve --pair` で起動します。 [PC 側の導入コマンド](tools/codex_bridge/README.md#同じ-lan-の-pc-を-ssh-で登録する)
2. LAMI の **「設定 → サーバー設定 → QRでPCを追加」** を開き、PC に表示された QR をカメラで読み取ります。使うサービスを選び、**「接続を確認して登録」** を押します。
3. 通常チャットと **「CodexでPC作業」** で応答を確認します。画面消灯からの復帰後と Wi-Fi 切り替え後にも、同じサービスに接続できるかを確認します。 [Android 実機での確認手順](tools/codex_bridge/README.md#android-実機で再接続を確認する)

## Edge AI / Local Inference

ローカルモデルの選択と推論実行は実装されていますが、ランタイムの互換性・性能は実験段階です。LiteRT-LMは取り込んだローカルモデル、会話履歴、ストリーミングUI、診断、モデルに応じたメディア入力経路を扱います。GenieXによるGGUF経路もあります。

Automaticはビルド／ランタイムの条件を満たす場合に、適格な設定済みNPUモデルを候補に含めます。汎用モデルの推論ではGPUを試し、CPUへフォールバックします。通常のStandard Release APKでNPUが利用可能になったという意味ではありません。条件付きのNPU Conversation経路には `sendMessageAsync` による非同期の部分応答を実装し、旧診断経路には確定テキスト・疑似ストリーミングを使うものも残っています。

ランタイムの実装、プローブの成功、配布APKの検証を区別してください。既存のSM8750での証拠は、すべてのSnapdragon端末の対応を示しません。

## 検証状況

main `6e9fcb7`に対する12月6日の[Android CI](https://github.com/ninbyo02/lami-android/actions/runs/47610663340)で、Standard Debug／Standard Releaseのユニットテスト・lint・ビルドが成功しています。[Tokenizer native CI](https://github.com/ninbyo02/lami-android/actions/runs/47610663359)も成功しています。2026-12-08に既存結果を確認したもので、この確認ではテストを再実行していません。

[PR #2773](https://github.com/ninbyo02/lami-android/pull/2773)には別途、Standard Debug 4,001件・Standard Release 3,164件、各失敗0・スキップ6件と、追加のローカル・エミュレーター・実機検証が報告されています。この件数はPR本文の報告値であり、成功時のXML成果物を独立に再集計した値ではありません。

ホストCIのdebug APKはNPUを含まないスモーク検証用で、通常ReleaseのpackagingチェックもNPUランタイムの同梱無効を確認しています。CI成功は、端末固有の推論性能・音声品質・すべての画面操作を保証しません。

## 現在の制約

- ローカルCPU／GPU／NPUとGenieXの互換性は、モデル・native runtime・ビルド種別・端末に依存します。ハードウェアアクセラレーションは実験段階です。
- 通常のStandard Releaseでは、ローカルで用意するQAIRT NPUランタイムを有効にしません。実験ビルドや条件付きのAutomatic選択は、汎用的なNPU対応を意味しません。
- 条件付きNPU Conversation経路のnative部分応答ストリーミングは実装済みです。全ランタイム・モデル・キャンセル経路・端末の検証は引き続き必要です。
- Android音声入力には、動作する端末内日本語認識サービスが必要です。ニューラルTTSには対応資産／ランタイムが必要で、音質は評価を継続しています。
- リモートモデル・Web検索・PCのCodex・カレンダーのクラウド同期には、それぞれ設定した接続が必要です。すべての処理がオフラインで完結するわけではありません。
- 会話履歴・タイトル検索・個別用途のキャッシュ、限定した永続Taskは利用可能です。汎用的な長期記憶と無人・自律的なタスク実行は未完成です。
- スプライト編集はデバッグツールで利用可能です。QR共有とパーソナリティ一式の交換形式は未実装です。
- LAMIは開発中のプロジェクトであり、すべての実験経路の製品品質を保証するものではありません。

## ユーザー向けバックエンド

| バックエンド | 状態 | 補足 |
|---|---|---|
| Automatic | 選択処理は実装済み・ランタイム依存 | 対応する有効化済みビルドでは適格な設定済みNPUモデルを候補に含みます。汎用モデルではGPUを試し、CPUへフォールバック。 |
| CPU | 実装済み・ローカル推論は実験段階 | 互換性・速度はモデルとランタイムに依存。フォールバック経路でも使用。 |
| GPU | 実験段階 | 明示選択とAutomaticの経路があります。ソースの接続だけで出力品質・安定性を保証せず、モデル／端末ごとに確認。 |
| Qualcomm NPU | 実験段階・ビルド条件あり | ConversationストリーミングとStandardソースへの接続は実装済み。通常のStandard Release配布物はNPU有効版ではありません。 |
| GenieX | 実験段階のGGUFランタイム | モデル選択とCPU／GPU／NPUの経路選択があり、バックエンド・端末・モデルの条件に依存。 |
| リモートサーバー | 接続機能は実装済み | サーバーの設定が必要。メディア／ツール対応はモデル・接続先ごとに確認。 [対応サーバー](#リモートバックエンド) |

## アーキテクチャ概要

| 層 | 現在の実装 |
|---|---|
| Android UI | Composeチャット、スプライト編集・設定、音声操作、カレンダー・水平器・HTMLの導線 |
| 保存 | Roomのチャット・メッセージ履歴、設定、機能ごとの診断履歴 |
| 推論 | リモートProvider、LiteRT-LM CPU／GPU、条件付きNPU Conversation、GenieX |
| ツール | 同梱スキル、対象を限定したツール実行、家電操作ループ、任意のPC Codexブリッジ |

これらに加え、限定した永続Task／Step／承認基盤、Spaces、試験的MCP経路があります。汎用タスク実行・長期記憶マネージャー・ADK統合は後続の計画項目です。

## アーキテクチャ / バックエンド

### リモートバックエンド

サーバー設定にはOllama・Lemonade・Strata・YASAKANI・LM Studio・vLLM・LAMI（Termux）のプリセットと、OpenAI互換のカスタム設定があります。モデル・メディア・ツール対応は接続先に依存します。PC Codexブリッジは選択した対応サービスを使い、専用のPC接続先と認証が必要です。

**設定 → サーバー設定**の一覧で、登録済みサービスの「モデル解放」からロード済みのモデルを選んで解放できます。YASAKANIは登録済みのCodexブリッジを使い、Codexが作業中の場合は完了後に解放します。vLLMはサーバーがスリープAPIを提供している場合に、同じ画面からスリープと復帰を操作できます。LAMI（Termux）は解放API対応版のLAMI Gatewayが必要です。OpenAI互換はllama.cppのルーターモードのモデル管理APIに対応しています。

### ローカルLiteRT-LM / MediaPipeバックエンド

モデル取り込み・選択、Engine／Conversation接続、非同期応答、エンジン保持と解放、メディア入力経路、推論統計を実装しています。将来用のフックやプローブだけではありませんが、モデル・端末の互換性は実験段階です。

### Qualcomm NPU開発経路

Standardソースには、nativeの非同期部分応答を扱うNPU Conversation候補を実装しています。実行はビルド設定・モデル適格性・nativeライブラリの有無に依存し、対応する実験ビルドではAutomaticの候補にもなります。

既存のSM8750検証記録には、隔離Custom Debugと、明示的に有効化したローカルStandard Debug／Release候補が含まれます。通常のStandard Releaseはローカルで用意するQAIRTランタイムを除外します。対応端末拡大、製品全体とライフサイクルの結合検証、配布条件は、引き続き別の昇格条件です。

既存成果物と昇格条件は[NPUの配布・検証境界](docs/npu_release_boundary.md)、実装は[現在のConversation経路](app/src/main/java/io/github/ninbyo02/lami/ui/screens/home/NpuKotlinConversationProductRoute.kt)を参照してください。境界文書には旧native-adapter経路の記述もあり、古いテンプレート・ストリーミング説明を全経路に当てはめないでください。

### GenieXローカル推論

GenieXには、本体アプリのサービスを使うGGUFモデル・ストリーミングの実験経路を実装しています。モデルとバックエンドの選択は端末・native runtimeとの互換性に依存し、単一固定モデルのデモに限定されません。[ランタイム実装](app/src/main/java/io/github/ninbyo02/lami/geniex/GenieXClient.kt)

### 音声とスプライト

現在のチャットのマイクはAndroidの端末内日本語認識を使用します。Android TTSと音声選択は実装済みで、Qwen／Supertonicなどのニューラルランタイム候補は対応資産・検証条件に依存します。PNGスプライト編集と状態別アニメーション設定はデバッグツールで利用可能です。QR共有とパーソナリティ一式の共有形式は計画段階です。

## 対応プラットフォーム

- Android 14 以降（`minSdk 34`）
- Android 16 を compile / target 対象とします（`compileSdk 36`、`targetSdk 36`）
- 推論サーバーや Codex ブリッジの URL でスキームを省略すると HTTPS を使います。接続キー付きの HTTP は端末内のループバックに限ります。鍵なしで明示指定した HTTP は、ループバック、プライベート LAN、リンクローカル、Tailscale のアドレス範囲に直接接続する場合に利用できます。
- CPU / GPU / NPU の利用可否は、端末・モデル・ランタイムの組み合わせに依存します。

## Supported / Tested Devices

| Device | Status | Notes |
|---|---|---|
| Nubia Z70S Ultra | NPU development-preview validation device | SM8750隔離Qualcomm NPU route validation |
| Android Emulator | UI・開発テスト | アクセラレーター利用の証拠とは区別 |

Androidローカル推論、LiteRT / MediaPipe挙動、アクセラレータ診断に関するdevice reportを歓迎します。

## ロードマップ

- [ ] 配布対象ビルドに合わせてスクリーンショットを確認する
- [x] SM8750隔離NPU開発milestoneを完了する
- [x] 条件付きNPU ConversationストリーミングとAutomatic選択を実装する
- [ ] NPU配布昇格と製品全体・ライフサイクルの結合検証を完了する
- [ ] NPU／GPUの対応端末検証を広げる
- [ ] ローカル推論・メディア・ツール互換性を安定化する
- [x] Android端末内日本語音声入力を接続する
- [ ] ニューラル音声の品質と遅延を改善する
- [ ] 独立したローカルASRランタイムの統合と検証を完了する
- [x] デバッグツールでPNGスプライト編集・書き出しと状態別アニメーション設定を提供する
- [ ] スプライト編集とキャラクター表現を拡張する
- [x] カレンダー登録・照会、水平器、HTML保存・ブラウザ実行を提供する
- [x] 選択中のリモートサービス／モデルを使う任意のPC Codexブリッジを接続する
- [x] 限定した永続Task／Step／承認MVPを実装する
- [ ] 汎用的なタスク実行への拡張と長期記憶マネージャーを完成させる
- [ ] QR共有とパーソナリティ一式の共有形式を追加する
- [ ] コントリビューションとリリース手順を整備する

## 開発

Android StudioまたはリポジトリのGradle wrapperを、**JDK 21以上**で使ってください。CIはJDK 21を使用します。アプリのJava／Kotlinバイトコード対象は11のままで、Gradleとテストを実行するJDK要件とは別です。

現在の設定は[app/build.gradle.kts](app/build.gradle.kts)、[build.gradle.kts](build.gradle.kts)、[version catalog](gradle/libs.versions.toml)、[wrapper properties](gradle/wrapper/gradle-wrapper.properties)で定義しています。

- Application ID: `io.github.ninbyo02.lami`
- Minimum SDK: 34
- Target SDK: 36
- Compile SDK: 36
- Android Build Tools: 36.0.0
- Gradle wrapper: 8.13、Android Gradle Plugin: 8.13.2、Kotlin: 2.3.0
- Gradle／テスト実行: JDK 21以上（CI: 21）
- Java source／target compatibility・Kotlin JVM target: 11
- Android NDK: 28.2.13676358、CMake: 3.22以上、Ninja、Python: 3.11以上、Git、tar

初回ビルドでは、固定バージョンのnativeソース・依存・音声資産を取得します。アプリのビルド中に行う音声資産の準備にPython 3.11以上が必要です。

QAIRT JNIをローカルに配置していないクリーンな取得状態から、Standard Debugのスモーク検証用APKをビルド:

```bash
./gradlew -Plami.allowMissingQairt244Jni=true :app:assembleStandardDebug
```

この指定はローカルJNI入力の欠落を許可するもので、常にNPUを無効にするスイッチではありません。QAIRT JNI未配置の場合は、ホストCIと同じNPUなしのスモーク検証用構成です。

`./scripts/emulator.sh chat-smoke` で、固定応答の送信・生成中の停止・再送・アプリ再起動後の履歴確認をエミュレーターで実行できます。 [AVDの指定方法](docs/emulator_development_workflow_ja.md#現行のstandarddebugで会話を検証する)

同じクリーンな取得状態からStandardのユニットテストを実行します。

```bash
./gradlew -Plami.allowMissingQairt244Jni=true :app:testStandardDebugUnitTest :app:testStandardReleaseUnitTest
```

通常のStandard Release成果物をビルド:

```bash
./gradlew :app:assembleStandardRelease :app:bundleStandardRelease
```

これらはビルド／ユニットテスト用で、実機テストのコマンドではありません。通常Releaseでは `lami.standardNpuRuntimeEnabled` を初期値 `false` のままにします。CIの検証タスクは[.github/workflows/ci.yml](.github/workflows/ci.yml)、ローカルNPU候補の作成条件は[NPU検証境界](docs/npu_release_boundary.md)を参照してください。

任意の単独開発者向け補助スクリプト `update.sh` には、更新・ビルド・インストール・テスト・公開の機能があります。利用前に引数と動作を確認してください。[ローカル更新方針](docs/update_sh_local_workflow.md)のとおり、`./update.sh update` はdirty worktreeで自動WIP commitを作らず停止します。

## ドキュメント

- [ユーザー向け全機能カタログ](docs/user_feature_catalog_ja.md): 利用導線、細かな操作、必要条件、実装・試験・開発中の境界。
- [永続Taskとタスクセンター](docs/persistent_task_mvp_ja.md): 現在の実行範囲、承認、復旧、履歴。
- [PC Codexブリッジ](tools/codex_bridge/README.md): 選択したサービス／モデルでの実行、PC要件、接続設定、テスト範囲。
- [NPUリリース境界](docs/npu_release_boundary.md): 配布条件と既存の検証成果物。過去の経路説明は現在のソースと区別してください。
- [現在のNPU Conversation実装](app/src/main/java/io/github/ninbyo02/lami/ui/screens/home/NpuKotlinConversationProductRoute.kt): ビルド条件、ストリーミング、ライフサイクル。
- [ADK Kotlin導入評価](docs/adk_kotlin_adoption_plan_ja.md): 評価時点の設計案であり、最新の実装一覧ではありません。
- [音声試聴](docs/voice-audition.md): モデル資産と実験音声。
- [ローカル更新方針](docs/update_sh_local_workflow.md)
- [UIレイアウト方針](docs/ui/LAMI_STANDARD_LAYOUT.md)
- [Android CI](.github/workflows/ci.yml)

## コミュニティ

Issues、Discussions、feature requests、device reportsを歓迎します。

特に次のような報告が役立ちます。

- Android端末とOSバージョン
- Ollamaバックエンドの挙動
- LiteRT / MediaPipeローカル推論の挙動
- TTS / ASRへの期待
- QNN / NPU診断結果
- スプライトキャラクターやパーソナリティ共有のアイデア
- 端末互換性レポート
- Edge AI実験メモ
- バグ報告とパフォーマンス診断
- スプライトやUXのアイデア

## Attribution

LAMIは独自のAndroidプロジェクトですが、リポジトリ履歴およびnoticeには以前のOllama Android client由来の作業への言及があります。現在のattributionの詳細は `NOTICE` を参照してください。このREADMEは、アプリをOllama専用クライアントとしてではなく、現在のLAMIの方向性として説明するためのものです。

## ライセンス

このプロジェクトには、Apache License, Version 2.0 を含む `LICENSE` ファイルがあります。

MITライセンスのupstream materialを含む第三者attributionについては `NOTICE` を参照してください。

<!--
Suggested GitHub Topics:
edge-ai, local-ai, local-llm, litert, mediapipe, android-ai,
on-device-ai, ai-assistant, sprite-animation, local-inference,
offline-ai, character-ai
-->
