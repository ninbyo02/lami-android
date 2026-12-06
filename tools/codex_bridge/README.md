# LAMIから選択中のモデルでPCのCodexを使う

LAMIで選んだ **Strata・Lemonade・Ollamaのモデル**を、PCにインストールしたCodex CLIの推論に使います。「CodexでPC作業」がONならCodexがファイル編集とコマンド実行を行い、OFFならLAMIが従来どおり推論サーバーに直接送ります。切り替えてもサービス、モデル、通常の推論接続先を変更しません。

Codex app-serverはプライベートなstdio接続で起動します。OpenAIのアカウント認証や既定モデルを取り込まず、選択したサーバーのResponses APIを使います。別のサービスやモデルへの自動切り替えはありません。

## PC側

Python 3.11以降、インストール済みのCodex CLI、systemdのユーザーサービス、Landlock ABI 6以降を使えるLinuxが必要です。推論サービスにはResponses APIとツール呼び出しに対応するモデルが必要です。Ollamaは `/v1/responses` 対応版を使い、コンテキスト長を65536以上に設定してください。

```bash
python3 tools/codex_bridge/install.py --host PCのLANアドレス
```

既定のポートは18081、作業先は `~/project/lami-codex-workspace` です。作業先を指定する場合は `--workspace /absolute/path` を付けます。

接続キーなどは `~/.config/lami-codex-bridge/config.json` に所有者だけが読める権限で保存します。`sources` には各サービスのPC側接続先 `base_url` と、LAMI側で選択できる接続先の許可リスト `client_base_urls` を登録します。既定ではStrataの18080番、Lemonadeの13305番、Ollamaの11434番を登録します。実際の構成に合わせて変更してください。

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

## Android側

1. サーバーの種類でStrata・Lemonade・Ollamaを選び、通常の推論接続先と実際のモデルを選択します。
2. 設定の「CodexでPC作業」の下で、PC接続先 `http://PCのLANアドレス:18081/v1` とPC設定ファイルの `token` を登録します。「PC接続を確認して保存」で検証できます。
3. モデル名をタップして開くLamiコントロール、または設定で「CodexでPC作業」をONにします。

ヘッダーにモデル名と「サービス名 · Codex ON／OFF」を表示します。旧「Codex（PC）／codex-pc」設定は起動時に推論サービスとCodexトグルへ移行し、保存済みモデルと接続キーを保ちます。

## HTMLの追加修正と自動検証

HTMLの作成・更新後は、PCに実際に保存されたファイルからダウンロード用コードを付けます。AIにソース全文を書き写させる必要はありません。長いコードはLAMIで折りたたんで表示しますが、ダウンロードには全文を保存します。

実行されなかった `<tool_call>` などの文字列は完成した回答に混ぜず、同じCodex会話・同じ推論サービスとモデルへ差し戻します。保存したHTMLのJavaScript構文をNode.jsで検査し、失敗した場合も実ファイルの修正を指示します。再試行は最大2回です。検証失敗が残る場合は未完了だと表示し、壊れたファイルを完成版として添付しません。修正前のファイルがあれば、その版を明示してダウンロードできます。

Node.js、Chrome/Chromium、インストール済みPlaywrightを用意し、以下のように設定すると、起動時のJavaScriptエラー・スマホ3サイズの横方向のはみ出し・スクロールで戻れないメニュー上端の切れも検査します。

```bash
python3 tools/codex_bridge/install.py --host PCのLANアドレス --playwright-module /absolute/path/to/node_modules/playwright
systemctl --user restart lami-codex-bridge.service
```

現在のPCでは検証用モジュールを `~/.local/share/lami-codex-tools` に配置済みです。ワークスペースの `AGENTS.md` と `.lami/check_html.py` に手順を登録してあり、Strata＋Codexから次のように検査と画面画像の保存ができます。ブラウザの検査もCodexと同じ書き込み制限内で実行します。

```bash
python3 .lami/check_html.py breakout.html --screenshots .lami/qa
```

同じチャット・サービス・接続先・モデルの続きは同じCodex会話に送ります。サービスやモデルが異なる場合は別の会話になります。回答はストリーミングし、端末で停止するとPC側にも中断を送ります。テキストと対応モデルへの画像添付に対応し、音声は端末で文字起こしします。動画を直接送る場合はCodexをOFFにしてください。PCと推論サーバーの起動が必要です。

PC上のファイル操作にはワークスペースと専用実行ディレクトリを許可するLandlockの書き込み制限を適用し、子プロセスにも引き継ぎます。追加権限の要求は自動承認しません。受け付けには接続キーが必要で、ブラウザのOrigin付きリクエストは受け付けません。

## 検証

```bash
python3 -m unittest discover -s tools/codex_bridge -p 'test_*.py'
```

`CodexPcInstrumentedTest` は接続キーの分離と旧設定の移行を、`CodexExecutionControlInstrumentedTest` はトグルとヘッダーを検証します。実PCのファイル操作と会話継続テストは明示的に `codexLiveTest=1` を渡したときだけ実行します。アプリのプライベート領域 `files/codex-connection-setup.json` に、`url`、`token`、`sourceProvider`（`strata`／`lemonade`／`ollama`）、`sourceUrl`、`sourceModel` を用意してください。通常のテストでは実PCで作業しません。

参考: [Codex App Server](https://learn.chatgpt.com/docs/app-server)、[OllamaのCodex接続](https://docs.ollama.com/integrations/codex)、[Linux Landlock](https://docs.kernel.org/userspace-api/landlock.html)。
