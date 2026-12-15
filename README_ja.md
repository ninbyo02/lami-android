# LAMI Android

[English README](README.md)

LAMI（ラミィ）は、Edge AI、LiteRT、オンデバイス推論、Qualcomm NPU アクセラレーション、表情豊かなスプライトキャラクター、将来的な共有可能AIパーソナリティを重視する Android-first なローカルAIアシスタントプラットフォームです。

## 概要

LAMI は、Android端末上でローカルAIアシスタント体験を作るためのAndroidアプリプロジェクトです。AndroidネイティブのチャットUI、オンデバイス推論、Qualcomm NPU アクセラレーション、キャラクターUI、音声インタラクション、開発者向け診断、将来的な共有可能AIパーソナリティ形式を主な対象にしています。

Ollama・Strata・Lemonade・LM Studio・OpenAI互換サーバーへのリモート接続と、LiteRT-LM・GenieXによる端末内推論を扱います。Qualcomm NPUを含むアクセラレーター経路は、対応ビルド・モデル・端末の条件を満たした場合に利用する実験機能です。

パッケージ名:

```text
io.github.ninbyo02.lami
```

## Project Scope

LAMIはOllama用UIだけを目的にしたアプリではありません。Android-nativeなローカルAIプラットフォーム方向のプロジェクトとして、Edge AIワークフロー、ローカル推論ランタイム、キャラクター指向のインタラクション、モバイル向け診断を実験・整理していきます。

## 機能

**2026-12-08確認**。対象は[PR #2773](https://github.com/ninbyo02/lami-android/pull/2773)のマージコミットと一致するmain `6e9fcb7`です。**実装済み**は利用導線と処理がソースに存在することを表し、すべての端末・モデル・サーバーでの動作保証ではありません。**実験段階**は実装があり、追加のランタイムや検証条件があるものです。**未実装 / 計画**は一連の機能がまだ揃っていないものです。

### 実装済み / 利用可能

| 分野 | 実装されている範囲 |
|---|---|
| チャットと履歴 | Jetpack Composeのチャット、ストリーミング表示、Markdown・コードブロック、添付、Roomによる会話保存、チャットタイトル検索。 |
| リモートモデル | Ollama・Strata・Lemonade・LM Studio・OpenAI互換サーバーへの接続とモデル選択。メディア・ツール対応は選択したサーバー／モデルと機能確認結果に依存。 |
| ローカルモデルの操作 | モデルの取り込み・選択、バックエンド選択、ライフサイクル管理、推論統計、診断。推論ランタイム自体は下記の実験段階。 |
| エージェントのツールとスキル | 回数に上限のあるツール実行、Web検索、端末時刻・天気ツール、対象を限定した家電操作。同梱の `web-search`・`google-calendar`・`device-motion` スキルをアプリから読み込み。 |
| カレンダー | 日本語の文章／端末内日本語OCRから、確認後に日時指定の単発予定を登録。端末に同期されているカレンダーの予定を照会。 |
| 水平器 | 加速度センサーによる傾き・揺れの測定、継続測定、音声案内、中心保持中の無音化。 |
| HTML | 完成したHTMLを「ダウンロード → LAMI」へ保存し、インストール済みブラウザで実行。センサーAPI向けのローカル実行経路も実装。 |
| PCのCodex | 選択中のStrata・Lemonade・Ollamaとモデルを使う、認証付きのCodex CLIブリッジ。PC側の別途設定が必要。 |
| 音声入出力 | 対応端末のAndroid端末内日本語音声認識、Android TTS、音声選択、返答の再生制御。 |
| スプライト | 状態別アニメーション、設定の永続化、設定 → デバッグツール内のPNGスプライトエディタ。 |
| モデル動作確認 | 画像・動画の映像・動画の音声トラック・関数呼び出しの結果を永続化。各項目の最新50件を保持。 |

### 実験段階

- LiteRT-LMによるローカルCPU／GPU推論、モデルに依存する画像・音声・動画入力、エンジン保持・再利用、性能調整。
- Qualcomm NPU推論。条件付きのConversation API経路と非同期の部分応答を実装。Automaticの選択候補にも適格な設定済みNPUモデルを含みますが、対応ビルド・native runtime・モデル・端末が必要です。
- GenieXによるGGUF推論とストリーミング。バックエンド・モデル・端末ごとに利用条件があります。
- Qwen・Supertonicなどのニューラル音声、ストリーミング発話、読み・韻律調整、アクセラレーター別の音声ランタイム。対応するモデル資産とランタイムが必要です。
- 独立したReazonSpeech／Sherpa ASRの基盤。現在のチャットのマイク導線はAndroidの端末内認識を使い、この基盤を標準の認識器とはしていません。
- モデルとツールの互換性、対応端末の拡大。機能確認の成功は、その確認時の構成に対する証拠です。

### 未実装 / 計画

- 汎用的なTask／Step／承認を永続化する実行エンジンと長期記憶マネージャー。会話履歴と個別用途のキャッシュは実装済みです。
- ADK Kotlinランタイムの統合。
- 任意の外部スキルパッケージの取り込みと実行。
- QRによるスプライト／パーソナリティ共有と、キャラクター画像・アニメーション・設定・スキルをまとめた共有形式。
- コントリビューションとリリース手順の追加整備。

### ライブ会話の操作ロック

ライブ会話画面右上の開いた錠のボタンを押すと、閉じた錠に切り替わります。音声会話とカメラを続けたまま、タッチ操作や「戻る」による誤終了を防ぎます。解除するには「2秒長押しでロック解除」を連続して2秒押してください。指を離したりボタンの外へ移動した場合は長押しをやり直します。

ライブ会話は画面外のタップでは閉じず、ロック解除後も終了ボタンや「戻る」で確認画面を表示します。会話中は自動消灯を防ぎ、終了時に元の設定へ戻します。

### Googleカレンダーへの予定登録と照会

予約画像を添付して「この予約をGoogleカレンダーに登録して」と送信するか、**＋ → カレンダーに登録**を選んでください。同梱の端末内日本語OCRで予定の情報を読み取り、選択中のチャットモデルに画像処理機能は必要ありません。文章だけでも利用できます。下書きを確認・修正し、カレンダーの読み書き権限を許可して、書き込み可能で同期が有効なGoogleカレンダーを選び、**登録**を押してください。

医療機関名は元画像の切り抜きを確認画面に表示し、照合を求めます。OCR候補が一致しない場合は自動で決めません。医療機関名を直すと、自動生成したタイトルと場所にも反映されます。日時が不明・曖昧な場合は保存前に確定してください。

「8時45分から9時30分まで移動時間を入れてください。19日。」でも、場所の指定なしで45分の移動予定の下書きを作れます。「19日」のように月を省略した場合は、端末の今日以降で次に来る指定日を使い、補った年月日を確認画面に表示します。

AndroidのCalendar Providerへ保存後、読み返して内容を確認し、同じ保存先・タイトル・日時・場所の予定は重複登録しません。同期を要求しますが、Google側への同期完了を保証するものではありません。登録は日時指定の単発予定に対応します。この導線では既存予定の編集・削除、繰り返し予定・終日予定の新規作成は提供していません。

「12月19日の予定を教えて」「19日の予定を教えて」「今日の予定は？」「今週の予定は？」「来週の予定は？」「再来週の予定は？」で、端末に同期されている実際の予定を照会できます。「来週のスケジュール」のような短い入力や、入力欄の「＋」→「予定を確認」からも利用できます。週は月曜〜日曜の7日間です。読み取り専用カレンダー、終日予定、繰り返し予定も対象です。月を省略した場合は次に来る指定日を使い、回答に実際の年・月・日を表示します。照会にはカレンダーの読み取り権限を使い、モデルを介さず読み出した結果をチャットに直接表示します。権限不足・同期先なし・読み取り失敗は、予定がない場合と区別して表示します。最大100件を表示し、超過時は省略を知らせます。Googleカレンダーを強制停止している場合は、一度手動で起動してください。

ライブ会話でも「来週の予定を教えて」と話すと、予定がその場に表示されます。ライブ会話の読み上げをオンにすると、結果を音声でも聞けます。予定の内容はライブ会話の画面で確認でき、後続の会話モデルへ渡す履歴には入りません。

TTSがオンの場合は、照会結果と保存確認済みの内容を選択中の音声で読み上げます。同期状態・タイムゾーンなどの表示用情報は省き、画面を開き直しても過去の結果は自動再生しません。Supertonicの日本語読み補正は音声に適用し、画面表記は変更しません。

### HTMLの保存とブラウザ実行

完成したHTMLコードの**ダウンロード**から、**ダウンロード → LAMI**にUTF-8の `.html` ファイルを保存します。インラインのCSS・JavaScriptも保持します。生成中のコードにはこれらの操作を表示しません。保存後の**保存ファイルを開く**はAndroidのアプリ選択画面から開きます。

**ブラウザで実行（センサー対応）**は、端末内のloopback限定プレイヤーを介して現在のHTMLをインストール済みブラウザで実行します。先に保存する必要はありません。**センサー診断**も利用できます。センサー機能の可否はブラウザの許可・API対応・端末のセンサーに依存します。単体で動作するHTMLはオフラインで使えますが、外部ライブラリ・APIには通信やブラウザ側の対応が必要です。プレイヤーは通知からの終了操作またはセッション期限で停止し、期限後の再読み込みにはLAMIから開き直してください。

### 水平器と音声案内

「水平器を開始して」などの依頼で、加速度センサーによる継続測定を開始します。傾きと揺れを表示し、音声間隔は3／5／10秒、水平の目安は0.5／1／2度を選べます。中心を保持している間は繰り返し発話を抑えます。測定画面から停止でき、角度は端末センサーによる目安です。

### 三相Y結線の一括検算

**＋ → 数値を検算 → 三相Y結線を一括検算**で、同じ負荷の平衡Y結線を最大256件まとめて検算できます。行ごとに線間電圧を入力します。相電圧・線電流・消費電力の解答を空白かタブで続けると、行ごとの一致と検算値が表示されます。

SM8750でNPUを試す場合は、lami-ozaki2の検証済み `sm8750_htp_context.bin` を `artifacts/ozaki2/` に置くか、`-Plami.ozaki2HtpContext=/path/to/sm8750_htp_context.bin` で指定し、QAIRTを含むStandardビルドを作成します。NPUの積和はCPUで厳密に照合し、NPU経路が失敗した場合はCPUで検算します。

### エージェントのツールとCodex

用途を限定したツールの処理と、回数に上限のある家電操作エージェントを実装しています。実行可能な操作は、設定したサービス・権限・モデルの対応・各処理の確認ルールに依存します。同梱スキル文書の読み込みは、任意のスクリプトや外部スキルを実行する仕組みではありません。

**CodexでPC作業**をオンにすると、PCブリッジが選択中のStrata・Lemonade・Ollamaとモデルを専用のCodex app-serverプロセスへ渡します。オフにすると通常の推論接続へ戻ります。PCにインストールしたCodex CLIでファイル編集・コマンド実行を行う機能で、PC接続先・接続キーと、Responses APIおよびツール呼び出しに対応したサービスが必要です。[PC側の設定と制約](tools/codex_bridge/README.md)を参照してください。

### スプライト編集とアニメーション設定

**設定 → デバッグツール**から**Sprite Editor**と**Sprite Settings**を開けます。エディタではPNG取り込み、選択領域の編集、コピー／貼り付け、Undo／Redo、パレット・色の調整、背景除去、リサイズ、ローカル保存、PNG書き出し、現在のスプライトへの適用ができます。端末内のSaveとPNGのExportは別の操作です。

Sprite Settingsでは、状態別のフレーム列・間隔・挿入アニメーションを調整し、プレビュー・保存・設定JSONのコピーができます。これらのツールは実装済みで、QR共有とパーソナリティ一式の共有形式は計画段階です。

## モデルのダウンロードとセットアップ

NemotronのGGUF・mmproj、日本語音声認識、LAMI Supertonic 3 Light5とLayaの配布準備状況は、[モデルのセットアップ](docs/model-setup.md)を参照してください。`takaX15`向けのHugging Face配布資料は[distribution/huggingface](distribution/huggingface/README.md)にあります。

Light5の基本セットとGPU・NPU用追加データは、**設定 → 音声・補助モデルの取り込み**からフォルダまたはZIPを選んで取り込めます。保存後は音声モデル試聴で確認し、チャットの読み上げに適用します。対応端末・ランタイムの条件はセットアップ案内を参照してください。Layaの取り込みはDebug版のみです。

## CodexでPC作業

LAMIで選んだローカルモデルで、Linux PC上のCodexにファイル編集やコマンド実行を依頼できます。PCのセットアップでLemonade・Ollama・Strata・YASAKANIなどを検出し、LAMIの **「設定 → サーバー設定 → QRでPCを追加」** から複数のバックエンドを一括登録できます。 [LAMI Codexの導入手順](tools/codex_bridge/README.md#はじめてのセットアップ)

### 自宅の PC に SSH で接続する

通常の接続は HTTPS が標準です。同じ LAN の PC に SSH で接続する場合は、次の手順で登録します。

1. PC で Codex ブリッジと推論サーバーを起動し、SSH ゲートウェイを `serve --pair` で起動します。 [PC 側の導入コマンド](tools/codex_bridge/README.md#同じ-lan-の-pc-を-ssh-で登録する)
2. LAMI の **「設定 → サーバー設定 → QRでPCを追加」** を開き、PC に表示された QR をカメラで読み取ります。使うサービスを選び、**「接続を確認して登録」** を押します。
3. 通常チャットと **「CodexでPC作業」** で応答を確認します。画面消灯からの復帰後と Wi-Fi 切り替え後にも、同じサービスに接続できるかを確認します。 [Android 実機での確認手順](tools/codex_bridge/README.md#android-実機で再接続を確認する)

## Current Focus

- LiteRTローカル推論実験
- Android Edge AIワークフロー
- スプライト状態システムとキャラクターフィードバック
- チャット、ローカル推論、TTS向けのストリーミングUX
- ローカル推論診断とランタイム可視化
- NPU／GPU／GenieXの実装・検証証拠と配布条件の整合

## Why LAMI?

LAMIは次の方向性を重視しています。

- **Local-first:** 可能な範囲で、端末上またはユーザーが管理できる推論経路を優先します。
- **Android-first:** Androidを主な実行環境として扱い、単なるデスクトップ向けサービスの薄いクライアントにはしません。
- **Character-oriented UI:** 表情豊かなスプライトキャラクターとアシスタントの個性をプロダクトの方向性として維持します。
- **Experimental Edge AI direction:** LiteRT、MediaPipe系ローカルLLM API、tokenizerメトリクス、モバイルアクセラレータ経路を検証します。
- **Privacy-conscious direction:** ローカル推論と診断を重視し、不要なデータ移動を減らす設計を目指します。
- **Future AI personality sharing:** スプライトやパーソナリティの概念を、将来的に端末間で共有できる形へ発展させます。

## Design Philosophy

LAMIは、単一の大きなAI機能よりも、小さく理解しやすい要素を積み上げる方針を取ります。Android-nativeなUX、local-firstなワークフロー、キャラクター指向の対話、Edge AI実験をアーキテクチャ上で見える形に保つことを重視します。オフライン対応の方向性、privacy-consciousな挙動、小さく表情豊かなスプライト、共有可能なAIパーソナリティは設計指針であり、すべてのワークフローが完成済みという意味ではありません。

## Why Sprite Characters?

スプライトキャラクターは、Android上でアシスタントの状態を軽量に伝えるための仕組みです。待機中、思考中、発話中、エラー、将来的なパーソナリティ状態などを、重いアバター基盤なしに表現できます。目標は、モバイルUIとして実用的で、将来的にスプライト / パーソナリティ共有形式へ発展できる、感情的に読み取りやすい対話モデルです。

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
- 会話履歴・タイトル検索・個別用途のキャッシュは利用可能です。汎用的な長期記憶と永続的な自律タスク実行は計画段階です。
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
| Ollama / Strata / Lemonade / LM Studio / OpenAI-compatible | リモート連携は実装済み | サーバーの設定が必要。メディア／ツール対応はモデル・Providerごとに確認。 |

## アーキテクチャ概要

| 層 | 現在の実装 |
|---|---|
| Android UI | Composeチャット、スプライト編集・設定、音声操作、カレンダー・水平器・HTMLの導線 |
| 保存 | Roomのチャット・メッセージ履歴、設定、機能ごとの診断履歴 |
| 推論 | リモートProvider、LiteRT-LM CPU／GPU、条件付きNPU Conversation、GenieX |
| ツール | 同梱スキル、対象を限定したツール実行、家電操作ループ、任意のPC Codexブリッジ |

これらは既存の構成要素です。汎用的な永続タスクエンジン・長期記憶マネージャー・ADK統合は、別の計画項目です。

## アーキテクチャ / バックエンド

### リモートバックエンド

Ollama・Strata・Lemonade・LM Studio・OpenAI互換サーバーへの接続を実装しています。モデル・メディア・ツール対応はProviderに依存します。任意のPC Codexブリッジは、選択した対応サービス／モデルを使い、専用のPC接続先と認証が必要です。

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

## スクリーンショット

以下はリポジトリにあるLAMI Androidのスクリーンショットです。機能の例として掲載しており、最新mainのすべての画面状態と一致することを確認したものではありません。

### チャット + スプライトUI

<img src="assets/screenshots/hero-chat.jpg" alt="チャットとスプライトUI" width="360">

### スプライト状態システム

<img src="assets/screenshots/sprite-state.jpg" alt="スプライト状態設定" width="360">

### スプライトエディタ

<img src="assets/screenshots/sprite-editor.jpg" alt="スプライトエディタ" width="360">

### Streaming / TTS状態

<img src="assets/screenshots/streaming-tts.jpg" alt="StreamingとTTS状態" width="360">

### ローカル推論統計

<img src="assets/screenshots/local-inference-stats.jpg" alt="ローカル推論統計" width="360">

### LiteRT Experimental Flow

<img src="assets/screenshots/litert-experimental.jpg" alt="LiteRT experimental local inference flow" width="360">

バックエンド選択、ローカルランタイム詳細、device compatibility checkなどを示す開発者向け診断スクリーンショットは、今後追加歓迎です。ただし、現在のSM8750 development-preview validationを超えた広範なNPU対応が完成済みであるような見せ方は避けます。

## Project Direction

- Android-native AI experience
- Local-first AI workflows
- Character + AI integration
- Edge AI and local inference experiments
- Shareable personality direction
- Developer diagnostics for mobile AI runtimes

## 今後の方向性

- ローカル推論・メディア入力・モデルとツールの互換性を安定化する
- NPU Conversation／Automatic経路を意図する配布ビルドで検証する
- NPU／GPUの対応端末とストリーミング・ライフサイクル検証を広げる
- ニューラル音声の品質・遅延と、独立したローカルASR統合を改善する
- 会話履歴を超える永続タスク実行と長期記憶を実装する
- スプライト編集とキャラクター表現を拡張する
- パーソナリティ共有形式とQR共有を定義する

## ロードマップ

- [ ] 配布対象ビルドに合わせてスクリーンショットを確認する
- [x] SM8750隔離NPU開発milestoneを完了する
- [x] 条件付きNPU ConversationストリーミングとAutomatic選択を実装する
- [ ] NPU配布昇格と製品全体・ライフサイクルの結合検証を完了する
- [ ] NPU／GPUの対応端末検証を広げる
- [ ] ローカル推論・メディア・ツール互換性を安定化する
- [x] Android端末内日本語音声入力を接続する
- [ ] 独立したローカルASRランタイムの統合と検証を完了する
- [x] デバッグツールでPNGスプライト編集・書き出しと状態別アニメーション設定を提供する
- [x] カレンダー登録・照会、水平器、HTML保存・ブラウザ実行を提供する
- [x] 選択中のリモートサービス／モデルを使う任意のPC Codexブリッジを接続する
- [ ] 汎用的な永続タスクエンジンと長期記憶マネージャーを実装する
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

## Project Maturity

LAMIは現在、活発に変化しているExperimentalなプロジェクトです。Android Edge AIのツールや端末ごとの挙動が明確になるにつれて、アーキテクチャ、ローカル推論ワークフロー、診断、キャラクターシステムは変わる可能性があります。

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
