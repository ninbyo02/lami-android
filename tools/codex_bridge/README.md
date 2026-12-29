# LAMIから選択中のモデルでPCのCodexを使う

LAMIで選んだ **Strata・Lemonade・Ollama・OpenAI互換のモデル**を、PCにインストールしたCodex CLIの推論に使います。「CodexでPC作業」がONならCodexがファイル編集とコマンド実行を行い、OFFならLAMIが従来どおり推論サーバーに直接送ります。切り替えてもサービス、モデル、通常の推論接続先を変更しません。

Codex app-serverはプライベートなstdio接続で起動します。OpenAIのアカウント認証や既定モデルを取り込まず、選択したサーバーのResponses API、または明示したモデルのChat Completions互換処理を使います。別のサービスやモデルへの自動切り替えはありません。

## はじめてのセットアップ

PCにsystemdのユーザーサービスとLandlock ABI 6以降が使えるLinux、Python 3.11以降（`/usr/bin/python3`）が必要です。PCとAndroid端末を同じLANに接続します。 SSH で登録する場合は [同じ LAN の PC を SSH で登録する](#同じ-lan-の-pc-を-ssh-で登録する) に進みます。

### PC側

1. Codex CLIをインストールし、`codex --version` で起動を確認します。LAMIからローカルモデルを使う場合、`codex login` と `~/.codex/config.toml` の編集は不要です。 [Codex CLIの公式手順](https://learn.chatgpt.com/docs/cli#quickstart)
2. Lemonade・Ollama・Strataなどの推論サーバーを起動し、Codexで使うモデルを用意します。同じLANのAndroid端末から推論サーバーへ接続できるように設定してください。たとえばLemonadeの既定の待ち受け先は `localhost` です。 [Lemonadeのインストール](https://lemonade-server.ai/docs/guide/install/) · [Lemonadeのネットワーク設定](https://lemonade-server.ai/docs/guide/configuration/#remote-server-connection)
3. GitHubからLAMIのソースを取得します。配布版を使う場合は、そのリリースと同じタグのソースを選びます。Android が信頼する証明書を設定した HTTPS リバースプロキシから、PC 内のブリッジの待受に転送します。次の例ではリバースプロキシの URL が `https://pc.example.com/v1`、転送先が `http://127.0.0.1:18081` です。

   ```bash
   python3 tools/codex_bridge/install.py --host 127.0.0.1 --bridge-url https://pc.example.com/v1
   ```

   `--bridge-url` は QR に載せる外向きの URL です。QR に載せる推論サービスの Android 向け URL は、ブリッジと同じホスト名の URL を `config.json` の `client_base_urls` に指定し、インストーラーを再実行します。接続キーを使うサービスの URL は HTTPS にします。

   スクリプトはPCのLANアドレスを調べ、起動中のLemonade・Ollama・Strata・YASAKANI・vLLM・LM Studioと、PC側で設定済みのOpenAI互換サーバーを検出します。vLLMは8000番、LM Studioは1234番のモデル一覧APIを確認します。追加のサービスを起動した場合は、セットアップを再実行してQRを生成し直してください。

   vLLMは `vllm serve` で起動し、必要に応じて `--host` にPCのLANアドレスを指定します。LM Studioは「Developer」で「Start server」をオンにし、「Serve on Local Network」を有効にします。 [vLLMの起動オプション](https://docs.vllm.ai/en/stable/cli/serve/) · [LM Studioのサーバー起動](https://lmstudio.ai/docs/developer/core/server) · [LM StudioのLAN設定](https://lmstudio.ai/docs/developer/core/server/serve-on-network)

   QRを表示し、`~/.config/lami-codex-bridge/setup-qr.png` にも保存します。端末の表示幅が足りない場合は画像を開いてください。QRには接続キーも含まれます。

   LANアドレスを指定する場合は `--host 192.168.1.50` のように実際のアドレスを渡します。ブリッジの既定ポートは `18081`、PCでの作業先は `~/project/lami-codex-workspace` です。作業先は `--workspace /absolute/path` で指定できます。

Lemonade公式の `lemonade launch codex` はPCのターミナルからローカルモデルでCodexを使う手順です。LAMIから依頼すると、LAMI Codexブリッジが選択中のモデルでCodexを起動します。 [Lemonade CLIの公式手順](https://lemonade-server.ai/docs/guide/cli/#options-for-launch)

### Android側

1. 「設定 → サーバー設定 → QRでPCを追加」でPCに表示したQRを読み取ります。保存した画像は「QR画像を選ぶ」から読み取れます。
2. 登録するバックエンドにチェックを入れ、「接続を確認して登録」を押します。接続できたバックエンドを一括で登録し、失敗したものは画面から再試行できます。登録後は「サーバー設定」の一覧で利用するバックエンドを選べます。
3. Codexに対応するバックエンドでは、チャットでモデルを選び、「サーバー設定」またはチャットのモデル名をタップして開くLamiコントロールで「CodexでPC作業」をONにします。試しに「作業フォルダーに `lami-codex-check.txt` を作り、`LAMI OK` と書いてください」と送ります。PCの作業先にファイルができれば、モデルによるツール呼び出しも確認できます。vLLMとLM Studioの専用設定は通常チャット用です。

手入力するときは「PCを追加」でPCと推論サービスを登録し、「PCの編集 → CodexのPC接続（任意）」に HTTPS のブリッジ URL と PC 接続キーを入力します。推論サービスとブリッジのホスト名が異なる場合も、手入力で登録できます。PC 接続キーは `~/.config/lami-codex-bridge/config.json` の `token` です。「Codexの接続を確認」が成功したら保存します。

Lemonadeの公式資料で使われている `/v1` とLAMIの標準パス `/api/v1` は、Lemonadeで同じ推論APIに接続できます。 [Lemonadeのパス互換性](https://lemonade-server.ai/docs/dev/specs/http-server/#compatibility-with-v202642-and-prior)

旧「Codex（PC）／codex-pc」設定は起動時に推論サービスとCodexトグルへ移行し、保存済みモデルと接続キーを保ちます。

## Linkテスト決済

PCにNode.jsと[公式Link CLI](https://github.com/stripe/link-cli)を用意し、本人のLinkアカウントに接続します。認証ファイルは個人用の非公開ディレクトリに保存します。

```bash
npm install -g @stripe/link-cli
install -d -m 700 "$HOME/.config/lami-link-test"
link_auth="$HOME/.config/lami-link-test/auth.json"
LINK_AUTH_FILE="$link_auth" link-cli auth login --client-name "LAMI test" --no-financial-insights
python3 tools/codex_bridge/install.py --link-cli "$(command -v link-cli)" --link-auth-file "$link_auth"
```

ログイン時に表示されたLinkの公式ページで接続を承認し、ウォレットにカードを登録します。PC接続を登録済みのLAMIチャットから「Linkで100円のテスト決済」と送るか、添付メニューの「Linkテスト決済」を開いてください。金額・カードを確認してテスト要求を作成するとLinkの承認画面が開きます。LAMIに戻ると承認結果とテスト用仮想カード情報の取得結果が表示されます。

この機能はすべての支払い要求に `--test` を強制します。承認期限は30分です。途中で画面を閉じた場合は、同じチャットで「Linkのテスト決済の状況を教えて」と送ると続きの状態を確認できます。PCの接続キーで認証し、要求はチャットに紐づけて保存します。Linkアカウントとの通信と仮想カードの検証はPC側で行います。

Link用の設定は既存の `~/.config/lami-codex-bridge/config.json` に保存されます。接続キーとLink認証情報は別々に保持し、CodexのPC作業をオンにする必要はありません。

## Lemonadeのモデルごとの設定

### LoomのCodex接続

Loom 0.3.0のテキストモデルはChat Completions APIを提供し、Responses APIを提供しません。Lemonade 2026.50.5からResponsesをそのまま転送すると、モデル名の404または未対応エンドポイントの404で終了します。該当モデルだけ、PC側のサービス設定に互換処理を明示します。

```json
{
  "sources": {
    "lemonade": {
      "responses_via_chat_models": ["Qwen4-35B-A3B-Loom"],
      "gpu_memory_guard": {
        "device": "/sys/bus/pci/devices/0000:03:00.0",
        "required_free_mib": 28000
      }
    }
  }
}
```

この例は既存の`base_url`・`client_base_urls`に追加する項目です。GPUのPCIアドレスと必要メモリは実機に合わせます。設定後に`lami-codex-bridge.service`を再起動します。Androidのモデル名・接続先・キーはそのままです。

[3サービス共通のGPUゲートウェイ](../gpu_gateway/README.md)を使用するPCでは、`gpu_memory_guard`を共通側の`min_free_mib`へ移します。旧サービスのモデルを解放した後に空き容量を確認するためです。このPCでは共通ゲートウェイを導入済みで、各サービスの公開URLをそのまま使用します。

互換処理はCodex実行中だけ認証付きのループバック接続を開き、同じLemonade・同じモデルのChat Completionsへ送ります。LemonadeがLoom固有のモデル名へ変換します。テキスト、画像、関数・カスタムツールと名前空間、ツール結果を含む会話継続に対応します。未対応の入力やツールは明示的なエラーにします。正常な終了を受け取った場合にだけ`response.completed`を送り、上流エラーや途中切断には`response.failed`を返します。

GPUメモリの確認ではLoom自身が保持する領域を再利用可能として数え、他サービスが占有して必要量を下回る場合は、モデルを実行する前に解放が必要だと表示します。これはCodex入口での事前確認です。Lemonadeへ直接送る要求の保護や、別サービスの同時起動との競合まで防ぐには、全サービスで共有する排他制御が必要です。Lemonade本体の`/responses`に機能を追加する設定ではありません。

### GGUFのストリーム切断と会話の復旧

`Qwen4-35B-A3B-GGUF`で`stream closed before response.completed`が続く場合も、Lemonadeの`responses_via_chat_models`に同モデルを追加します。既存のLoom設定を残す例です。

```json
"responses_via_chat_models": ["Qwen4-35B-A3B-Loom", "Qwen4-35B-A3B-GGUF"]
```

llama.cppのResponses実装が名前空間付きツールを無視したり、壊れたJSON引数を会話履歴に残した場合、再送のたびに同じ履歴の解析で失敗することがあります。互換処理では名前空間を変換し、過去の不正な関数呼び出しと対応するエラー結果を、未実行であることを示す説明に置き換えて推論に渡します。保存済みのCodex履歴やファイルは変更しません。正常なツール呼び出しと実行結果は保持します。新たな不正JSONのツール呼び出しも、実行可能な完了イベントとして渡しません。

一時的なHTTP障害とストリーム切断は、Codexの同じターン内でそれぞれ最大2回再試行します。中断したストリームの未完了テキストは回答に混ぜません。端末への接続維持はイベントを連続受信している間も行い、互換処理では推論途中の出力を受信している間も10秒間隔でSSEコメントを送ります。[OpenAI公式設定リファレンス](https://learn.chatgpt.com/docs/config-file/config-reference)の`request_max_retries`と`stream_max_retries`を使用します。設定変更後は中継サービスを再起動してください。Androidアプリの更新は不要です。

## 実行時間の上限と読み直しの反復

実行時間の既定上限は2時間（`timeout_seconds: 7200`）、進捗が途絶えた場合の停止時間は10分（`idle_timeout_seconds: 600`）です。PC設定に明示した正の秒数を優先します。モデルの出力、ツール実行、会話要約などの進捗で停止までの待ち時間を更新します。接続維持コメントやトークン数の通知だけでは延長しません。総実行時間の上限は進捗があっても延長しません。

同じコマンドで同じ内容のファイル確認が繰り返される場合、または同じ確認と会話要約を反復する場合は、[Codexの`turn/steer`](https://learn.chatgpt.com/docs/app-server#steer-an-active-turn)で現在のターンに軌道修正を送ります。会話やユーザーの依頼全体を再送しません。出力内容や確認済みファイルの更新を監視し、通常の追加調査、内容が変化するポーリング、編集後の再確認は反復と区別します。軌道修正しても反復が続いた場合は、最大2回の修正後に理由を表示して停止します。

タイムアウトや反復による停止でも保存済みの編集はPCに残ります。同じチャットから続行できます。上限だけに頼らず、会話要約後に最初からファイルを読み直さず、依頼された変更を1つずつ進めるようCodexへ指示します。

## 同じ LAN の PC を SSH で登録する

SSH 対応の LAMI を入れた Android 端末と Linux PC を同じ LAN に接続します。通常の接続には [HTTPS のセットアップ](#はじめてのセットアップ) を使えます。

### PC で SSH ゲートウェイを起動する

1. PC で Codex CLI と使いたい推論サーバーを用意します。すでに Codex ブリッジが稼働していれば、その設定を使います。宅内 SSH 用にブリッジを新規導入する場合は、リポジトリのルートで次を実行します。

   ```bash
   python3 tools/codex_bridge/install.py --host 127.0.0.1
   ```

2. リポジトリのルートで、初回だけ SSH ゲートウェイ用の仮想環境と依存パッケージを用意します。

   ```bash
   python3 -m venv ~/.local/share/lami-ssh-venv
   ~/.local/share/lami-ssh-venv/bin/pip install -r tools/codex_bridge/requirements-ssh.txt
   ```

3. ゲートウェイを起動し、登録用の QR を表示します。LAMI を使う間はこのターミナルでゲートウェイを動かしておきます。画面に QR が表示されない場合は、表示されたパスの `pairing.png` を PC で開きます。

   ```bash
   ~/.local/share/lami-ssh-venv/bin/python tools/codex_bridge/ssh_gateway.py serve --pair
   ```

ゲートウェイはブリッジの設定にあるサービスへの転送を受け付けます。同じ LAN では、Android から PC の TCP 2223 番へ到達できれば使えます。ゲートウェイのアドレスやポートを指定する場合は、`serve` や `pair` の前に `--host` や `--port` を付けます。

### Android で登録する

1. LAMI の **「設定 → サーバー設定 → QRでPCを追加」** を開き、PC の画面に表示した QR をカメラで読み取ります。権限の確認が出たらカメラの使用を許可します。QR の登録コードは発行から 5 分間、1 回だけ使えます。
2. 使うバックエンドを選び、**「接続を確認して登録」** を押します。Android が生成した秘密鍵は端末に保存され、ブリッジと推論 API は同じ SSH 接続を使います。

PC を再起動したら、手順 3 と同じコマンドから `--pair` を外してゲートウェイを起動します。登録済みの Android は保存した端末鍵で接続します。ゲートウェイの起動中に新しい端末を追加したり、期限切れの QR を出し直したりするときは、別のターミナルで `serve --pair` の箇所を `pair` に変えて実行します。登録済みの端末鍵は `clients` で一覧でき、`revoke <fingerprint>` で次回の SSH 認証から無効にできます。

### Android 実機で再接続を確認する

1. **接続直後**。サーバー設定で使いたいサービスを選び、モデル一覧が表示されることを確認します。通常チャットと、対応モデルで **「CodexでPC作業」** をオンにしたチャットの両方で同じ短い依頼を送り、応答を確認します。例として「ファイルやコマンドを使わず、2 + 3 の答えだけを返してください」と送れます。
2. **画面消灯後**。応答が終わったら画面を消し、15 秒ほど待って LAMI に戻ります。同じサービスで通常チャットと Codex の新しい依頼を送り、QR を読み直さずに応答が返ることを確認します。
3. **Wi-Fi 切り替え後**。応答が終わったら Wi-Fi をオフにし、オンに戻します。別の Wi-Fi に切り替える場合は、切り替え先から同じ PC に届くネットワークを選びます。接続が戻ったら LAMI で両方の依頼を送り、QR を読み直さずに応答が返ることを確認します。

Wi-Fi の経路が変わると、LAMI は次の要求時に端末鍵で接続し直します。

## 推論サービスの詳細設定

接続キーなどは `~/.config/lami-codex-bridge/config.json` に所有者だけが読める権限で保存します。`sources` には各サービスのPC側接続先 `base_url` と、LAMI側で選択できる接続先の許可リスト `client_base_urls` を登録します。既定ではStrataの18080番、Lemonadeの13305番、Ollamaの11434番を登録します。実際の構成に合わせて変更してください。

推論サーバーのポートやAPIパスを変更したときは、Androidの「サーバー設定」で該当サービスの「詳細」を開き、PC側の `sources` と合わせて更新します。たとえばLemonadeで `LEMONADE_API_KEY` を使う場合は、LAMIでLemonadeの「詳細」を開いて接続キーを入力し、PCの設定ファイルの `sources.lemonade.api_key` にも同じキーを設定します。

Ollamaは `/v1/responses` 対応版を使い、コンテキスト長を65536以上に設定してください。

Ollamaの設定例（接続キーは省略）:

```json
{
  "sources": {
    "ollama": {
      "base_url": "http://127.0.0.1:11434/v1",
      "client_base_urls": ["http://PCのLANアドレス:11434/v1"],
      "context_window": 65536
    }
  }
}
```

`context_window` はOllamaサーバーの `OLLAMA_CONTEXT_LENGTH` と合わせます。モデルに `num_ctx` が設定されている場合はそちらを使用します。Codexモードではツール呼び出し非対応のOllamaモデルをエラーにし、モデルのダウンロードや置き換えは行いません。認証が必要な推論サーバーには、そのサービス設定の `api_key` を登録します。このキーとLAMIからPCへの接続キーは別です。

設定変更後はサービスを再起動します。会話と実行データは `~/.local/state/lami-codex-bridge`、Codexの専用設定はその下の `local-providers/サービス名` に保存し、デスクトップ側のCodex設定を変更しません。

```bash
systemctl --user status lami-codex-bridge.service
systemctl --user restart lami-codex-bridge.service
journalctl --user -u lami-codex-bridge.service
```

## OpenAI互換サーバー（YASAKANIなど）

OpenAI互換サーバーは、`sources.openai_compatible` に明示登録できます。YASAKANI v0.7.3のQwen4では、以下の `responses_via_chat_models` 指定で既存のChat Completions変換処理を使います。
`base_url` はPCから到達する推論API、`client_base_urls` はAndroid側で選択するURLです。
既存の `sources` は保持して以下を追加し、`api_key` には推論サーバーのキーを設定します。

セットアップは、YASAKANIのヘルス情報またはPC設定の `yasakani_work.base_url` で識別できた接続先を、QRで **YASAKANI** として扱います。認証が有効な場合は、PC設定の `sources.openai_compatible.api_key` を使用します。

```json
{
  "openai_compatible": {
    "base_url": "http://127.0.0.1:8765/v1",
    "client_base_urls": ["http://PCのLANアドレス:8765/v1"],
    "api_key": "推論サーバーのキー",
    "responses_via_chat_models": ["qwen4-35b-a3b-max-quality-32gb"],
    "max_request_images": 16,
    "context_window": 131072
  }
}
```

`context_window` はサーバーの起動設定に合わせてください。通常チャットでは設定の「OpenAI互換 接続キー」を使用し、
Codex実行ではPCの上記 `api_key` を使用します。どちらもCodexのPC接続キーとは別です。
OpenAI互換のキーはStrataのキーと別に保存され、一致する接続先にだけ送信します。

### 画像トークン上限と会話の継続

`image input: total image tokens (8368) exceed per-request limit (8192)` は、履歴に残った添付画像と
`view_image` のスクリーンショットの合計が、推論サーバーの画像専用上限を超えたエラーです。
文字だけの追送でもCodexの画像履歴が再び送られるため、同じエラーになります。
テキストのコンテキスト長や出力上限を増やしても、この画像専用上限は変わりません。

このPCではYASAKANIの起動設定に `--vision-max-request-image-tokens 16384` を追加し、
1画像最大1,024トークン・1要求最大16,384トークンにしています。上記の
`max_request_images: 16` を設定して中継サービスを再起動します。
YASAKANIを既定の1要求最大8,192トークンで動かす場合は `max_request_images: 8` にします。
YASAKANIの起動設定を変更したときは推論サービスも再起動してください。Chat Completions変換時に、
上限を超える古い画像を説明文へ置き換えます。最新のユーザー入力に付けた画像と、最後に画像を含む
メッセージ・ツール結果の全画像は保持します。それだけで上限を超える場合は、画像を減らすよう
400エラーを返します。テキスト・ツール呼び出し・実行結果・保存済みCodex履歴・元画像は保持します。
必要な古いスクリーンショットはCodexから再度開けます。

この枚数設定はサーバーの「1要求の画像トークン上限 ÷ 1画像の最大トークン数」以下にします。
`responses_via_chat_models` で指定したモデルに適用され、未設定のサービスには制限を追加しません。
上流の400などのHTTPステータスも保持し、入力の上限エラーを502として再試行しません。

### YASAKANIの手動アンロードと中断した作業

PCの `yasakani-control unload` は、実行中のCodexターンを終えてからモデルを解放する。対象モデルと共有する状態ディレクトリはPC設定の `yasakani_work` に指定する。ターン中に接続が切れた場合、同じLAMIのチャットから続きを依頼すると、保存済みのCodexスレッドと作業ディレクトリを使う。PCは最後に確認できたファイル変更、コマンドの終了状態、ディスク上の差分を記録する。

YASAKANIのサービス詳細からモデル解放を依頼した場合も、PCブリッジが設定済みの接続先・モデルを照合して、既存の作業終了待ちに登録します。

## HTMLの追加修正と自動検証

HTMLの作成・更新後は、PCに実際に保存されたファイルからダウンロード用コードを付けます。AIにソース全文を書き写させる必要はありません。長いコードはLAMIで折りたたんで表示しますが、ダウンロードには全文を保存します。

実行されなかった `<tool_call>` などの文字列は完成した回答に混ぜず、同じCodex会話・同じ推論サービスとモデルへ差し戻します。保存したHTMLのJavaScript構文をNode.jsで検査し、失敗した場合も実ファイルの修正を指示します。再試行は最大2回です。検証失敗が残る場合は未完了だと表示し、壊れたファイルを完成版として添付しません。修正前のファイルがあれば、その版を明示してダウンロードできます。

検証を通った単体HTMLは、ファイル名がチャットの自動タイトルになります。コードカードの **履歴** から過去の版をブラウザで開けます。**この版に戻す** を選ぶと、PCの同じファイルを更新して復元結果を新しい版として記録します。PCブリッジの既存のSQLiteに作品ごとの直近10版を保存し、同じ内容の再検証では現在の版番号を使います。

**最新版をダウンロード** をもう一度押すと、スマホの「ダウンロード → LAMI」に保存済みの同じファイルを更新します。復元後も、このボタンでスマホのファイルに反映できます。履歴・復元・最新版の取得には、更新したLAMIアプリとPCブリッジへの接続が必要です。PCブリッジを更新したら `systemctl --user restart lami-codex-bridge.service` で読み込み直します。

LAMIはチャットごとにランダムな会話IDを保存します。アプリを再起動しても同じチャットで使い続け、チャットを削除するとローカルのIDも削除します。既存のCodex会話やHTML履歴を引き継ぐには、アプリより先にPCブリッジを更新してください。更新前からあるチャットの照合にだけ旧会話ID全体のハッシュを使用します。Androidの端末ID自体はPCへ送信しません。

Node.js、Chrome/Chromium、インストール済みPlaywrightを用意し、以下のように設定すると、起動時のJavaScriptエラー・スマホ3サイズの横方向のはみ出し・スクロールで戻れないメニュー上端の切れも検査します。

```bash
python3 tools/codex_bridge/install.py --host PCのLANアドレス --playwright-module /absolute/path/to/node_modules/playwright
systemctl --user restart lami-codex-bridge.service
```

現在のPCでは検証用モジュールを `~/.local/share/lami-codex-tools` に配置済みです。ワークスペースの `AGENTS.md` と `.lami/check_html.py` に手順を登録してあり、Strata＋Codexから次のように検査と画面画像の保存ができます。ブラウザの検査もCodexと同じ書き込み制限内で実行します。

```bash
python3 .lami/check_html.py breakout.html --screenshots .lami/qa
```

同じチャット・サービス・接続先・モデルの続きは同じCodex会話に送ります。継続時は現在のシステム指示と最新のユーザー入力だけを渡し、Codexに保存済みの履歴は再送しません。失敗した依頼も、新しいメッセージの一部として繰り返し実行しません。サービスやモデルが異なる場合は別の会話になります。回答はストリーミングし、端末で停止するとPC側にも中断を送ります。テキストと対応モデルへの画像添付に対応し、音声は端末で文字起こしします。動画を直接送る場合はCodexをOFFにしてください。PCと推論サーバーの起動が必要です。

PC上のファイル操作にはワークスペースと専用実行ディレクトリを許可するLandlockの書き込み制限を適用し、子プロセスにも引き継ぎます。追加権限の要求は自動承認しません。受け付けには接続キーが必要で、ブラウザのOrigin付きリクエストは受け付けません。

## 検証

```bash
python3 -m unittest discover -s tools/codex_bridge -p 'test_*.py'
```

`CodexPcInstrumentedTest` は接続キーの分離と旧設定の移行を、`CodexExecutionControlInstrumentedTest` はトグルとヘッダーを検証します。実PCのファイル操作と会話継続テストは明示的に `codexLiveTest=1` を渡したときだけ実行します。アプリのプライベート領域 `files/codex-connection-setup.json` に、`url`、`token`、`sourceProvider`（`strata`／`lemonade`／`ollama`／`openai_compatible`）、`sourceUrl`、`sourceModel` を用意してください。通常のテストでは実PCで作業しません。

PC側のQR生成には、同梱した [Nayuki QR Code generator v1.8.0](https://github.com/nayuki/QR-Code-generator/tree/v1.8.0/python)（MIT License）を使います。

参考: [Codex App Server](https://learn.chatgpt.com/docs/app-server)、[OllamaのCodex接続](https://docs.ollama.com/integrations/codex)、[Linux Landlock](https://docs.kernel.org/userspace-api/landlock.html)。
