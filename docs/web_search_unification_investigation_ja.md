# AndroidとStrataのWeb検索の調査・共通化案

調査日: 2026-12-02。対象は現在のAndroid作業ツリーと、このPCで稼働中の`lami-strata`コンテナ。今回は調査と設計案の整理までで、アプリ・検索MCP・コンテナ設定は変更していない。

2026-12-03追記: 以下は共通化前の調査記録。実装後の構成は[共通のWeb検索スキル](shared_web_search_ja.md)を参照。検索の共通コードは現在`skills.web`へ移動している。

## 結論

現在有効な検索経路は2系統ある。Androidの端末内検索と、Strataに追加したPC側の検索MCPで、検索エンジンの指定・入力条件・取得内容・出典の管理が別実装になっている。

別の作業ツリーには以前の`web-search` Agent Skillもあるが、現在のAndroidには統合されていない。現在の2経路が同一スキルを呼び出している状態ではない。

共通化では、`SKILL.md`、検索ツールの入出力、実行経路の選択、出典と読み上げの方針を揃える。スマホ単独で使える端末内実行は維持する。スキル文書を置くだけでは検索コードやAPIへの接続は共通にならないため、実行部分との接続も実装対象になる。

## 確認した2経路

| 項目 | Androidのチャット検索 | Strata経由の検索 |
| --- | --- | --- |
| 開始方法 | 地球ボタン、または「ネットで調べて」などの明示依頼 | 設定のウェブ検索を有効にし、`strata_mcp: true`を送る |
| 実行場所 | Android内 | PCのDockerコンテナ内 |
| 実行コード | `DuckDuckGoSearchView.kt`、`WebSearchConversation.kt`、`WebSearchPageClient.kt` | `/home/sato/Applications/lami-strata/web-search/web_search_mcp.py` |
| 検索先 | DuckDuckGoのWebView | DDGS 9.16.1。現在は`backend="auto"`が適用される |
| 検索語の長さ | 最大240コードポイント | 最大500文字 |
| 結果件数 | 最大3件 | 1回のツール呼び出しで最大5件 |
| リンク先の本文 | 上位2件を時間・サイズの上限付きで取得。抜粋は各650文字まで | 現在のMCPは本文を取得せず、検索結果の抜粋を各400文字まで返す |
| 追加検索 | 1回の明示依頼で検索結果を取得 | モデルが検索を判断。最大3ラウンドで、1ラウンドに複数回呼ぶこともある |
| 出典 | アプリが取得したURLと本文確認状態を付ける | モデルが受け取った検索結果を基に回答。Androidには同じ出典管理の接続がない |
| 読み上げ | アプリ専用の出典フッターを除外する | 同じフッター構造を保証する契約がない |

通常のLOCALとSERVERの選択は排他的なので、現状のコードだけから「1回の送信で常に両方が検索する」とは言えない。問題は、別の経路として管理され、同じ依頼でも挙動が揃っていないことにある。

### Android側の根拠

- [明示依頼の解析](../app/src/main/java/io/github/ninbyo02/lami/skills/web/WebSearchRequest.kt)
- [検索と本文取得の状態管理](../app/src/main/java/io/github/ninbyo02/lami/ui/screens/home/WebSearchConversation.kt)
- [DuckDuckGoのWebView](../app/src/main/java/io/github/ninbyo02/lami/ui/screens/home/DuckDuckGoSearchView.kt)
- [本文の取得](../app/src/main/java/io/github/ninbyo02/lami/skills/web/WebSearchPageClient.kt)
- [資料のモデル入力と出典フッター](../app/src/main/java/io/github/ninbyo02/lami/skills/web/WebSearchEvidence.kt)
- [出典の読み上げ除外](../app/src/main/java/io/github/ninbyo02/lami/tts/SpeechWebSearchSources.kt)

### Strata側の稼働構成

インストール先は`/home/sato/Applications/lami-strata`。稼働イメージは`lami-strata:0.2.3-web-search`で、コンテナは`running / healthy`だった。

認証付き`GET /mcp`の参照では、`web`サーバーが`ready`で、登録ツールは`web__search`の1個。設定は`max_rounds=3`、`timeout_s=60`、`max_result_chars=20000`だった。MCPへの接続と公開ツールの存在まで確認したもので、今回新たに検索クエリやLLM生成は実行していない。

ホストとコンテナの`web_search_mcp.py`はSHA-256が一致した。`bootstrap.sh`がこのMCPを登録し、Androidの[APIリクエスト生成](../app/src/main/java/io/github/ninbyo02/lami/viewmodels/OpenAiCompatibleProtocol.kt)が`strata_mcp: true`を付けることで、稼働中のStrataサーバーが検索を実行する構成になっている。

## 共通化前に解消したい相違

### 1. Strata側はDuckDuckGo固定ではない

現在のMCPは`DDGS(...).text(query, ...)`に`backend`を指定していない。コンテナ内の実際のライブラリを確認すると、既定値は`auto`で、検索エンジンの一覧にはDuckDuckGo以外のサービスも含まれていた。

これは「実際の過去の検索が必ず別サービスだった」という意味ではない。コード上、DuckDuckGoだけに限定されていないという確認結果である。利用者のDuckDuckGo指定を共通の方針にするなら、Strata側もそれを明示し、利用不能時の挙動まで揃える必要がある。

### 2. Strata選択中の明示検索がローカル専用の判定に入る

[ChatScreen.kt](../app/src/main/java/io/github/ninbyo02/lami/ui/screens/home/ChatScreen.kt)では、送信時に推論先を問わず`webSearchRequest(userPrompt, webSearchMode)`を評価し、その後でLOCAL以外を拒否している（調査時点の6320〜6330行付近）。

そのため「鶴岡の名産をネットで調べて」のような入力は、Strataへ送る前にAndroid側の検索として扱われ、ローカルモデルを選ぶ案内で止まり得る。既存のコンパイル済みパーサーの単独実行でも、この入力から有効な検索語「鶴岡の名産」が抽出されることを確認した。Strata選択状態での画面操作による再現確認は今回行っていない。

### 3. 検索結果と進捗が共通のデータになっていない

[OpenAiCompatibleProtocol.kt](../app/src/main/java/io/github/ninbyo02/lami/viewmodels/OpenAiCompatibleProtocol.kt)では、`strata_mcp`付きのストリームイベントを読み飛ばしている。Strataの検索結果・呼び出し・終了を、Android側の`WebSearchSource`と同じ出典管理や進捗表示へ渡す接続がない。

### 4. 「ウェブ検索」設定がMCP全体の有効化を使っている

稼働中のStrataサーバーは、`strata_mcp: true`を受けると登録済みMCPツールを追加する。現在登録されているのは検索1個だが、このフラグ自体は検索専用の許可ではない。別のMCPを登録した場合にも同じ前提でよいか、共通化時に明示する必要がある。

## 以前のスキル実装

`/home/sato/project/lami-android-web-skills-20261107`の`feature/agent-skills-web-search-20261107`に、次が存在する。

- `skills/web-search/SKILL.md`とAndroid向け参照文書。
- `AgentSkillParser`、`BundledAgentSkills`、生成アセットへの同梱処理。
- `WebSearchManager`と、HTTPでDuckDuckGoの検索結果を取得する実装。
- 解析・状態管理・検索・履歴のテスト。

現在のAndroidには、このローダーや同梱処理は入っていない。また旧スキルは「検索結果のみ・本文は取得しない」など、現行の本文取得・出典・TTS連携と異なる前提を持つ。丸ごとの統合ではなく、ローダーや標準形式の扱いを再利用候補として評価するのが適切。

## 提案する共通構成

```text
共通の web-search スキル
  ├─ 検索を使う条件・検索先・出典と回答の手順
  └─ 共通の検索実行管理 / 入出力の契約
       ├─ Android実行: WebViewと本文取得
       └─ Strata実行: MCPへの接続と結果の変換

共通の検索結果 → 選択したモデルで回答 → 共通の出典表示・読み上げ制御
```

スキルの正本を1か所で管理し、Androidへはビルド時に同梱する。Strata側の対応ランタイムも同じ正本を読み込む。入力検証、実行権限、検索先、取消、タイムアウト、結果の検証は実行コードで担保し、スキルの自然文だけに任せない。

共通の検索結果には、少なくとも次を持たせる。

- 実行ID、検索語、実際の検索先、取得時刻、終了状態。
- 資料ごとのタイトル、URL、検索結果の抜粋。
- 本文の取得状態と取得した抜粋。検索結果だけの場合はそのことを区別する。

1回の依頼では実行先を1つ決め、その依頼IDに結び付ける。端末内とStrataの二重検索、遅れて届いた結果の別チャットへの反映、回答・TTSの二重処理を防ぐ。モデルの推論先と検索の実行先は区別し、スマホ単独の検索経路も維持する。

### Strataの「Skills画面」とAPIは区別する

公開版Strataのデスクトップには`SKILL.md`をエージェントへ渡す機構がある。ただし、このPCで稼働しているコンテナはAPIと検索MCPの構成であり、Androidの`/v1/chat/completions`がスキル本文を自動で読み込む接続は確認できなかった。実際の`serve/server.py`には`SKILL.md`の読み込みもなかった。

公開版の[スキルの読み込み処理](https://github.com/Niko1221/Strata/blob/03bb4f48bad58361bd44a3a5b360fa20ab0de6a8/app/host/server/skill-files.mjs)と[エージェントへの接続](https://github.com/Niko1221/Strata/blob/03bb4f48bad58361bd44a3a5b360fa20ab0de6a8/app/host/server/agent/preset.mjs)は実装時の参考になるが、稼働版に導入済みとは扱わない。[APIのMCP利用仕様](https://github.com/Niko1221/Strata/blob/03bb4f48bad58361bd44a3a5b360fa20ab0de6a8/docs/DETAILS.md#tools-from-mcp-servers)も、スキルの読み込みとは別の仕組みを説明している。

## 実装へ進む場合の順序

1. 検索先、検索の許可と明示実行、検索語・件数・本文取得の条件を共通契約にする。DuckDuckGoの指定を両経路で守る。
2. 旧スキルの形式・ローダーを評価し、現行の本文取得・TTSを含む共通`web-search`スキルを整備する。
3. 共通の検索実行管理を接続し、Strataへの明示検索がローカル専用として拒否される経路を修正する。
4. Strataの結果と進捗を共通形式へ変換し、同じ出典表示とTTS除外を利用する。API側でスキルをどこから読み込むかも実装する。
5. 端末単独、Strata、検索OFF、取消、推論先の変更、遅延した結果、重複実行、生成途中からのTTSを確認する。

完了条件は、文書が2か所にあることではなく、両方が同じ版のスキルと契約を使い、同じ利用者の依頼に対して一貫した検索結果・出典・読み上げになること。
