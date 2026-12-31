# LAMI NFDとLLM Wikiの比較調査と採用案

調査日: 2026年12月5日  
対象: LAMIのGoogle Drive設計仕様、公開一次資料、現在のlami-android作業ツリー  
実装の参照点: HEAD 254f0e3887a37fbb564bc81cdabbd355aa87cebdと未コミット変更を含むソース  
位置付け: 調査結果と設計提案

追記（2026-12-31）: この調査時点の提案・観測を保持したまま、通常会話への記憶の利用条件（成熟段階とapproval/lifecycle/validity/qualityの独立、承認済みGrowing、検索前のscope/Disclosure、忘却の派生文脈への伝播、persona/styleとNGL/LEEの分離）は最新版の[Conversation Manager / Memory Manager連携契約](conversation_memory_contract_ja.md)を適用する。§8の検索案も同契約で適格性・予算・実providerを検証する。自動注入の解禁や過去の実装状況の更新ではない。

LAMIに適しているのは、Memory Managerの内部に、出典付きの知識を編纂して必要な範囲だけ読み出す仕組みを加える構成である。NFDが定める知識の成長・承認・権限の管理に、LLM Wikiの継続的な編纂を接続する。AndroidのRoomを正本として維持し、Wikiは閲覧・検索・説明・交換のための表現として生成する。

優先する要素は、原資料への追跡、知識候補と承認済み知識の区別、変更箇所だけの再編纂、日本語の全文検索、段階的な読み込み、誤記憶の訂正と忘却である。既存製品の実行基盤をそのままAndroidに持ち込むより、これらの仕組みを既存の責務境界へ実装する方が適合する。

## 1 採用判断

| 判断 | LAMIへの適用 |
| --- | --- |
| 最優先 | Memory Recordと出典、手動保存、訂正、忘却、Profile分離、日本語FTSを成立させる |
| 優先して追加 | 承認済みRecordからのWiki表示、主張と根拠の対応、根拠変更による再確認、差分レビュー |
| 小さく取り込む | 概要から詳細への読み込み、型付きリンク、時点と適用範囲、失敗事例の記録 |
| 独立した実験 | Layaによる記憶処理の分類・重複候補選択・検索候補の並べ替え |
| 品質を測って追加 | ベクトル検索、複数段のLLM検索、大規模グラフ、KVキャッシュによる常駐コンテキスト |
| 開発環境の候補 | OpenWikiやKnowledge Compilerによる、Hermes側のProject Memory編纂 |

この順序は、既存のAgentic Runtime Roadmapにある「Task Engine → Spark Skeleton → Approval Gate → Local Tool Execution → Task Card → Memory v0.1 → Hermes Delegation」と整合する。Wiki導入を理由に、先行する制御基盤を飛ばさない。[L5]

## 2 LAMIのNFDが定めていること

### 2.1 LAMI独自の育成モデル

LAMI-NFDは、外部のNurture-First Development論文をLAMI向けに再構成した開発思想である。会話、技術検証、レビュー、承認を経て知識を結晶化し、それを設計と実装へ反映し、実装結果を次の知識へ戻す。対象はアシスタントの個人記憶だけでなく、プロジェクトの設計・API・ADR・UIルールまで含む。[L1]

元のNFD論文は、対話から専門知識を再利用可能な資産へ変えるKnowledge Crystallization Cycleを提案している。論文のConstitutional・Skill・Experientialという分類と、LAMIのWorking・Growing・Crystallizedという分類は同一ではない。前者は知識の役割や変化しやすさ、後者は知識の成熟と承認の扱いを表す。元論文は事例を中心とする方法論であり、LAMI上の性能を実証した資料ではない。[S22]

LAMIの実装で守るべき点は次のとおりである。

- Working Memoryは、そのまま承認済みの長期知識にならない。
- Growing Knowledgeで候補を保ち、根拠・矛盾・適用範囲をレビューする。
- Crystallized Knowledgeには、承認と出典を結び付ける。
- Memory Managerが候補生成、保存、検索、昇格、忘却を所有する。
- Sparkが判断と調停、LWIが外界との接続、Driveが計算を担当する。
- Android単体で記憶の閲覧・検索・承認を成立させる。[L1][L2][L3]

NFD本文にはSparkによる候補の識別・ルーティングの記述があるが、実装上の候補生成とCommitの所有者は、ConstitutionのCross-Spec Responsibility PrincipleとMemory仕様の後続章に合わせてMemory Managerとする。[L2][L3]

### 2.2 正本を情報の種類で区別する

| 情報 | 正本と役割 |
| --- | --- |
| プロジェクトの承認済み設計 | Google DriveのConstitution、NFD、Architecture、ADRなど |
| 実装の内容 | リポジトリの特定commitと作業差分 |
| 実機で起きたこと | 端末・モデル・設定・測定時点を特定できる検証結果 |
| 個人記憶、World Memory、承認履歴 | Android Primary Store |
| Wiki、要約、FTS、埋め込み | 上記の記録から作る表現または検索用データ |

Google Driveを設計のSSOTとすることと、Androidを実行時のPrimary Storeとすることは両立する。Wikiへ転記した設計には元文書の版を残し、Androidではオフライン参照できるようにする。[L1][L2]

また、設計の承認と実機の観測は異なる情報である。「NPUで動作する設計」と「この端末・モデルでは失敗した観測」を双方保持し、差異を調査対象にする。承認済み設計を理由に実機の失敗を消すことも、単発の成功から設計上の対応範囲を広げることも避ける。

### 2.3 三つの軸を分ける

7月1日の初期構想にはCore・Operational・Ephemeralという分類がある。後続のNFDとMemory仕様では、成熟段階に加えdomainやtypeを具体化している。初期案の分類を、そのまま最新版の成熟段階と同義にしない。[L6][L1][L2]

| 軸 | 分類例 | 決めること |
| --- | --- | --- |
| 成熟と統治 | working / growing / crystallized、承認状態 | 通常回答に使えるか、正式なルールへ昇格したか |
| 表現 | 原資料 / Memory Record / Wikiページ / 概要 / 検索索引 | どの形で保存・表示・検索するか |
| 内容と範囲 | fact / preference / episode / procedure、personal / project / world / safety | 何について、誰・どの世界に適用するか |

LLM Wikiのraw・wiki・schemaを、そのままWorking・Growing・Crystallizedへ対応付けると誤る。原資料にも承認済みの仕様があり、整ったWikiページにも未確認の推測がある。文章の完成度から成熟段階や権限を推定しない。

### 2.4 NFDとLLM Wikiの対応

| 観点 | LAMI NFD | LLM Wikiの基本形 | LAMIでの組み合わせ |
| --- | --- | --- | --- |
| 目的 | 利用者とシステムが継続的に成長する | 資料から編纂した知識を蓄積して再利用する | 育成サイクルの内部に知識編纂を置く |
| 主な入力 | 会話、好み、作業、実機結果、外界イベント | 文書や記事などの原資料 | 確定イベントと文書を同じ出典モデルへ渡す |
| 知識の成熟 | Working、Growing、Crystallized | 基本形では別途の運用規則が必要 | Recordの成熟・承認状態をWikiへ投影する |
| 権限 | 利用者の承認とCore Fourの責務 | LLMがWikiを保守する | 書き換え案と確定の権限を分ける |
| 記憶の用途 | 個人、プロジェクト、世界、手順、安全 | 人間とLLMが読む知識集 | domainとscope別に編纂する |
| 計算環境 | Android単体、ローカル優先、機器適応 | 原案は汎用のファイルとエージェント | 必須経路はRoomと軽量なローカル検索 |
| 設計と実装 | 知識から仕様・ADR・実装へつなげる | 編纂したページを質問に再利用する | Project Memoryから変更案と実装Taskへ接続 |
| 成功の判定 | 信頼できる成長と利用者の統治 | 知識の再利用と保守の容易さ | 正確性、訂正可能性、負荷、日常利用で評価 |

## 3 LLM Wikiと発展形の比較

LLM Wikiの直接的な拡張、交換形式や実装への発展、比較に役立つ先行・隣接研究を区別して扱う。A-MEMやGraphitiは、記憶の構造化や時間管理を補う比較対象である。

### 3.1 KarpathyのLLM Wiki

原案の中心は、原資料から毎回知識を組み立て直す負担を減らすため、LLMが相互リンクされたMarkdownの知識を継続して編纂することにある。原資料、編纂したWiki、編纂規則を置き、ingest・query・lintで運用する。indexとlogによって入口と変更履歴を用意する。[S1]

LAMIでは、完了した調査、繰り返す好み、再利用する手順を整理する仕組みとして適合する。一方、原案だけではAndroidの権限、承認履歴、Profile分離、削除伝播、センサーの高頻度イベントを扱う契約まで決まらない。これらをLAMIのMemory ManagerとPolicyが担う。

Wikiを使う場合も原資料を読む経路は残す。編纂は選択と要約を含み、質問に必要な数値、例外条件、原文の一節が落ちることがある。Wikiと原資料検索を併用する方が、LAMIの出典重視の設計に合う。

### 3.2 rohitg00によるLLM Wiki v2

このv2はKarpathy公式の改訂版ではなく、別の作者による拡張提案である。confidence、supersession、忘却、記憶の統合段階、型付き関係、ハイブリッド検索、イベント起点の保守、作業の結晶化を加えている。[S2]

LAMIのMemory仕様には既にconfidence、decay、矛盾リンク、archive、forget、episodicとsemanticの区別がある。そのため新たなメモリ体系を増やすより、既存仕様を実装する際の比較材料にする価値が高い。[L2]

取り込み方には調整が必要である。参照回数の増加は、その内容が真実であることの追加証拠にはならない。時間経過は再確認や検索順位の調整に使い、安全ルールや承認済みADRを機械的に弱めない。モデルが出したconfidenceは校正前の推定として扱い、承認や実行権限から独立させる。

### 3.3 同名のv2を区別する

| 名称 | 実体 | 本調査での扱い |
| --- | --- | --- |
| rohitg00のLLM Wiki v2 | 記憶ライフサイクル等を加える設計提案 | 既存Memory仕様の比較対象 |
| crow-hq/llm-wiki-v2 | Python製のWiki実装。CROWによる分類とLLM生成の分業 | 分類処理と編纂処理の分離を参照 |
| dam-agents/llm-wiki-v2 | Claude Code向けのWikiスキル実装 | 同名の別プロジェクト |

名称から機能や成熟度を引き継がせない。例えば、rohitg00案のライフサイクル機能がCROW実装にすべて存在するという読み方はできない。[S2][S6][S23]

### 3.4 Open Knowledge Format

OKFは、MarkdownとYAML frontmatterを使う知識交換形式である。確認時点の現行仕様はv0.3で、開発先はopen-knowledge-format/open-knowledge-formatへ移っている。旧GoogleCloudPlatformリポジトリのv0.2を現行仕様として固定しない。[S3][S24]

LAMIに有用なのは、sources、generated、verified、status、stale_after、superseded_byという表現である。特に、生成後に内容が変われば以前の人間による確認を現在の確認として扱わないこと、鮮度の期限超過と偽情報を区別することが参考になる。v0.3には計算結果を決定論的に検査するAttested Computationもある。[S3]

採用位置はエクスポート・インポートとWiki表現である。LAMI内部の承認、Profile、機密性、World scopeは独自メタデータとして保持する。OKFのtrust tierは参考情報であり、アクセス制御やLAMIの承認記録を置き換えない。

### 3.5 OpenWiki

OpenWikiの特に有用な発展は、Wiki内の主張を、版を特定したコード等の根拠と結び付けるGrounded Claimsである。根拠が変化・消失した際に、どの主張を確認・修正・撤回すべきかを絞る。ページごとの永続化と再開、根拠の再検査も備える。確認したREADMEでは、このGrounded Claimsの保証対象はrepository code wikiの根拠である。[S4]

LAMIでは、文書全体を何度も要約するより、Memory Recordまたは主張とsource revisionの対応を保つ方が有効と判断する。例えば、NPUの設定と対応モデルに変更があっても、UIの好みまで再編纂する必要はない。根拠の依存関係から影響する知識だけを再確認する。

OpenWikiはNode.jsを使う開発用の候補であり、Androidアプリ内の既成ランタイムとしての採用は勧めない。Hermes側でProject Memoryを編纂する場合は比較候補になる。その成果物も、LAMIへは出典と差分を伴う候補として戻す。

### 3.6 Knowledge Compiler

GoogleCloudPlatformのKnowledge Compilerは、原資料の抽出、セッションの蒸留、OKFの検査、事実修正のplan/apply、共有時の秘匿情報除去などを実装している。確認したREADMEはv1.3.2、OKF v0.3対応、Pythonを使う構成である。リポジトリは、Googleの公式サポート対象製品ではないことも明示している。[S5]

LAMIには、完了した作業を再利用可能な手順へまとめること、訂正箇所を計画としてレビューすること、履歴資料と現在の知識を区別することがよく合う。特にHermesが長い調査やデバッグを行い、成果をAndroidへ返す際の参考になる。

ローカルCLIの動作と、CLIから利用するコーディングエージェントの推論先は別途確認する。ファイルがローカルにあるだけで、個人記憶が外部モデルへ送られないと判断しない。

### 3.7 CROWとLaya

CROWは、保存先や統合の判断、検索候補の評価などを型付き分類器へ分け、LLMに文章の作成・統合・回答を担当させる。確信が不足する場合や分類器が失敗した場合のフォールバックを設ける。[S8]

現行のProvider資料には、System One APIを使うLayaのローカル設定例と、typed-decisionsの設定がある。LLMにOllamaを選択しても、分類器は独立した設定であり、既定ではリモートのProviderを使う。この点はLAMIのLocal Firstに合わせて明示的に制御する必要がある。[S6][S7]

LAMI内にはLayaのNPU分類経路がある。ただし、現在の実装はLOCAL_LLM・SERVER_LLM・DEVICE_ACTION・TOOL・ASK_USERの5分類と、固定256トークンの入力である。天気用にも専用モデルと判定がある。CROWが必要とする任意の候補集合に対するChoiceやyes/no判定を、そのまま実行できる状態ではない。

したがって「LayaがあるのでCROWを直結できる」という採用判断は早い。最初は記憶処理を行うかどうかの分類を観測モードで評価し、次に重複候補や検索候補の少数比較を別の入力契約で試す。confidenceの閾値も、日本語とLAMIの実データで校正する。

### 3.8 OpenViking

OpenVikingは、知識・記憶・スキルをファイルシステムのように扱い、L0のabstract、L1のoverview、L2の詳細を必要に応じて読む。検索の対象をディレクトリや利用者の範囲に絞る構成も参考になる。[S9]

LAMIでは、Memory Cardの一覧に短い概要を出し、回答生成では必要なRecordと根拠だけを読む方式へ取り込める。ここでL0・L1・L2は読み込み量の区分であり、Working・Growing・Crystallizedの成熟段階とは独立である。

Androidの初期構成では、専用context database全体を導入せず、Room内のsummaryと本文、関連Recordへのリンクで同じ考え方を実現する。

### 3.9 GraphitiとA-MEM

Graphitiは時間情報を持つ知識グラフで、事実が有効だった時間と、システムがその事実を扱った時間を区別する設計が参考になる。PythonとグラフDBの構成には、サーバー型に加えembeddedな選択肢もあるが、LAMIの初期Memory Managerを置き換える理由にはならない。[S11]

A-MEMは、新しい記憶から構造化されたノートを作り、既存の記憶へリンクし、関連する記憶の表現も更新する研究である。LAMIの失敗例・手順・場所・機器の関連付けに応用できる。ただし、類似していることと同一の事実であることは分け、モデルによる関連付けは候補として扱う。[S12]

両者からは、型付きリンクと時点の表現をSQLite上の小さなテーブルとして取り込む。大規模なグラフ推論や、関連した記憶の自動書き換えは後段とする。

### 3.10 qmdとBasic Memory

qmdはBM25、ベクトル検索、LLMによる再ランキングを組み合わせる。確認時の構成はNode.jsまたはBunとnode-llama-cppを使い、既定の3モデルは配布ファイルサイズだけでも合計約2GBである。これはAndroidでの実行時メモリ量の測定値ではない。[S10]

LAMIでは検索方式の比較対象、PC上のProject Memory検索候補として有用である。Android内はFTSを基準にし、埋め込みや再ランキングの追加効果が消費電力・待ち時間・容量を上回るかを測る。

Basic Memoryの現行資料には、空白のない文字列向けに文字と文字ペアを全文検索へ加える対応がある。日本語を検索する際、標準トークナイザだけで十分と決めないための具体例になる。実装全体の採用と、この検索上の工夫の採用は分けて評価する。[S18]

### 3.11 原資料の再参照と長文の索引

MemPalaceの現行リリースには、会話原文の保持、再取り込み時の回復、更新前の記録の保全などがある。LAMIで参考になるのは、整理された知識から元のやり取りへ戻れることと、途中失敗で原文を失わないことである。[S16]

PageIndexは文書の木構造を索引とし、必要な箇所をたどる方式を取る。長い仕様書やマニュアルの詳細確認に向いている。現在の予定や短い好みの読み出しにまで、LLMによる文書探索を必須にする必要はない。[S17]

原資料の保存にはLAMIのretentionと忘却を適用する。全会話・全センサー情報を無期限に保存することを、Wikiの前提にしない。

### 3.12 新しい研究から取り込めること

WiCERは、編纂したWikiで診断質問に答え、失われた事実を特定して再編纂に反映する。LAMIには、要約が上手かどうかだけでなく、必要な事実と例外が残っているかを検査する方法として有用である。論文の推論構成やコストを、そのままAndroidの性能見積りには使わない。[S14]

TencentのRetrieval as Reasoningは、Wikiを検索・閲覧・リンク追跡し、構造や意味の誤りをError Bookへ蓄積する方式を提案する。多文書をまたぐ質問で改善を報告する一方、細かな単一文書の質問では他方式が上回る結果もある。LAMIでも、Wikiだけで回答する経路へ一本化する根拠にはならない。[S15]

Memory as Metabolismは、コンパニオンが既存の解釈や利用者の傾向を強化し続ける問題に着目し、取り込みと統合の分離、反証の保持、定期的な見直しを提案している。これは設計上の提案であり、LAMIに対する実証結果ではない。LAMIでは、反対の観測を捨てず、後で根拠とともに比較できる仕組みを優先して取り込む。[S13]

## 4 LAMIに適合する仕組み

| 仕組み | 期待する効果 | 導入時の条件 | 優先度 |
| --- | --- | --- | --- |
| 出典付きMemory Record | 覚えた理由を説明し、誤りを修正できる | 出典の版と範囲、承認状態、scopeを保存 | 最優先 |
| 明示保存と候補レビュー | NFDの育成サイクルを利用者が扱える | 「覚えて」の指示範囲を守り、候補を正式知識と区別 | 最優先 |
| 日本語FTSと別名 | モデルなしでも記憶を探せる | 入力と検索語に同じ正規化・分割を適用 | 最優先 |
| 主張と根拠の依存関係 | 根拠変更に伴う古い知識の残存を減らす | source revisionの変更検出と再確認状態 | 高 |
| 差分だけの再編纂 | 電池・時間・モデル呼び出しを抑える | 変更Recordと依存先を特定 | 高 |
| 概要から詳細への読み込み | モデルへ渡す入力を制限できる | 詳細と原資料へ戻れること | 高 |
| supersessionと適用期間 | 過去と現在、好みと観測を区別 | 対象・時刻・状況が一致する場合に置換 | 高 |
| 記憶と派生データの削除伝播 | 忘れた情報の再出現を防ぐ | FTS、要約、リンク、キャッシュ、同期先を追跡 | 高 |
| Error Bookと診断質問 | 同じ結晶化の失敗を繰り返しにくくする | 原因と正しい根拠を記録し、保留質問でも評価 | 中 |
| Layaによる分類と候補選択 | 生成LLMへ任せる仕事を減らす | 新たな入力契約、日本語評価、棄権とフォールバック | 中 |
| ベクトル検索と再ランキング | 言い換えへの検索を補う | FTSとの差分効果と電池・容量を測定 | 後段 |
| 大規模グラフと常駐KV | 複雑な探索や特定用途の高速化 | Android単体の最小成立を維持 | 後段 |

## 5 現在の実装との接続

### 5.1 使える土台と不足している部分

| 現行の要素 | 確認した内容 | 記憶機構への使い方 |
| --- | --- | --- |
| [ChatDatabase](../app/src/main/java/io/github/ninbyo02/lami/db/ChatDatabase.kt) | version 15。ChatとMessageのRoom永続化 | 原会話を参照する入口。汎用Memory Storeの完成を意味しない |
| [Message](../app/src/main/java/io/github/ninbyo02/lami/db/entity/Message.kt)と[MessageDao](../app/src/main/java/io/github/ninbyo02/lami/db/dao/MessageDao.kt) | 生成状態、時刻、推論統計、完了・失敗・中断の遷移 | 確定した発話と未完成出力を区別して取り込む |
| [RetrievedReplyContext](../app/src/main/java/io/github/ninbyo02/lami/skills/RetrievedReplyContext.kt) | 依頼に結び付いた資料をプロンプトと最終回答へ反映 | サーバー推論へ記憶の根拠を渡すadapterの接続点 |
| [LocalReplyContext](../app/src/main/java/io/github/ninbyo02/lami/ui/screens/home/LocalReplyContext.kt) | 現在は天気とWeb資料を扱う | ローカル推論の記憶adapter候補。共通contextの設計が必要 |
| [WebSearchEvidence](../app/src/main/java/io/github/ninbyo02/lami/skills/web/WebSearchEvidence.kt) | URL、取得時刻、本文確認の状態、アプリによる出典付与 | 記憶にも「本文を確認したか」を保持する前例 |
| [LocalConversationHistoryPolicy](../app/src/main/java/io/github/ninbyo02/lami/ui/screens/home/LocalConversationHistoryPolicy.kt) | 履歴を最大12メッセージに制限。npuContextは末尾4,000文字に制限 | 短い入力で必要な記憶を選ぶ必要がある。全バックエンド共通の上限とは解釈しない |
| [LayaDecisionService](../app/src/main/java/io/github/ninbyo02/lami/laya/LayaDecisionService.kt) | 5分類と天気用分類。試験の有効化はDebug・SM8750等の条件付き | 記憶用分類の比較実験へ広げる土台 |
| [LayaTokenizer](../app/src/main/java/io/github/ninbyo02/lami/laya/LayaTokenizer.kt) | 固定長・固定promptの入力契約 | 任意の記憶候補を評価するには別契約が必要 |
| [JapaneseMorphology](../app/src/main/java/io/github/ninbyo02/lami/tts/JapaneseMorphology.kt) | Kuromojiによる日本語形態素解析。Gradleにも依存が存在 | 検索用の分かち書きへ再利用を検討 |
| [AndroidGoogleCalendarStore](../app/src/main/java/io/github/ninbyo02/lami/skills/calendar/AndroidGoogleCalendarStore.kt) | 実データ照会、重複確認、保存結果の読み返し | 実行結果とLLMの説明を分けて記憶する入口 |
| Memory Manager、FTS、結晶化 | 調査対象のmainソースでは汎用の実装を確認できない | 今後の実装範囲として扱う |

localWeatherMemoryのような用途限定の会話状態が存在するが、それを全用途の長期記憶として拡大しない。Memory Record、出典、承認、検索、削除を独立した責務として実装する。

### 5.2 接続先の案

以下の名前は責務を説明するための候補名であり、既存クラス名ではない。

| 責務 | 候補 |
| --- | --- |
| Record、出典、リンク、承認の操作 | MemoryRepository |
| 明示指示や確定イベントから候補を作る | MemoryCandidateExtractor |
| 候補を整理し、既存知識との変更案を作る | KnowledgeCompiler |
| 候補と根拠・差分・検査結果を提示 | MemoryReview |
| Recordから概要とWikiを生成 | MemoryViewBuilder |
| scopeと有効性を先に検査して検索 | MemoryRetrieval |
| 推論先ごとの入力へ変換 | MemoryContextComposer |

ChatScreenへ抽出・検索・昇格・同期を直接積み増さない。UIは依頼と表示を担い、永続的な状態遷移はMemory ManagerとTask Engineに集約する。既存のバックエンドへは、選定済みの同じ根拠をadapterで渡す。

## 6 推奨する構成

### 6.1 処理の全体像

~~~mermaid
flowchart TD
    C["会話と確定したツール結果"] --> I["Memory Managerの取込判定"]
    W["LWIの意味のある状態変化"] --> I
    D["文書と実機検証の根拠"] --> I
    I --> G["Growing Knowledgeの候補"]
    G --> K["編纂と矛盾検査"]
    K --> R["根拠と差分のレビュー"]
    R --> A{"保存指示または必要な承認"}
    A -->|受理| M[("Android Primary Store")]
    A -->|修正| G
    M --> V["概要とWiki表示"]
    M --> F["日本語FTSと型付きリンク"]
    Q["次の依頼"] --> P["Profileと権限と有効性の確認"]
    P --> F
    F --> X["必要なRecordと原資料"]
    V --> X
    X --> B["モデル別Context Composer"]
    B --> L["選択した推論バックエンド"]
    L --> E["回答と根拠の表示"]
    M -. 許可した範囲だけ同期 .-> N["PCとNASの任意拡張"]
~~~

モデルが生成するものは、候補、ページ案、関連付け案、訂正案である。最終的な保存権限と承認の検証をMemory Managerに置く。レビューはローカルでも成立させ、Hermesを使う場合は追加のレビュー経路とする。

### 6.2 最小の保存対象

| 対象 | 最低限保持する情報 |
| --- | --- |
| memory_sources | 元のmessage・文書・tool eventの識別子、版、取得時刻、参照範囲、機密性 |
| memories | 本文、summary、domain、type、layer、approval state、scope、revision、適用期間 |
| memory_evidence | どのRecordまたは主張を、どのsourceのどの範囲が支えるか |
| memory_links | supports、contradicts、supersedes、derived_from等の型と両端の識別子 |
| memory_approvals | 対象revision、差分、承認主体、時刻、承認が依拠するsource revision |
| memory_events | 受理、拒否、変更、忘却、失効などの状態遷移 |
| 検索用データ | 分割した検索本文、別名、正確な識別子。ベクトルは後段 |

初期Recordを小さな主張の単位にすれば、独立した複雑なClaimモデルは必須ではない。複数Recordをまとめるページや、1ページに複数の根拠を持つ段階で、必要な粒度へ拡張する。

原資料の版には、Google Docsのrevision、messageの更新版、commit、tool eventのIDとpayloadのdigestなどを使う。本文のhashは改変の検出に使えるが、内容が正しいことや利用者が承認したことを証明するものではない。

### 6.3 適用範囲と時点

scopeには少なくともProfileを持たせ、必要に応じてproject、world、device、sessionを加える。さらに「いつの現実についての話か」と「いつLAMIが記録したか」を分ける。

例えば、次の情報は1件へ統合しない。

- 「リビングは夜に照明を40%程度にしたい」という好み。
- 「今日20時に照明を40%へ変更する要求を送った」という操作。
- 「その後センサーが測った明るさ」という観測。

要求した値、実際に観測した値、恒常的な好みは異なる。特に一方向の赤外線送信では、送信成功だけから機器の実状態を断定しない。

### 6.4 Wikiの位置付け

Wikiページは、複数の承認済みRecordを読みやすくまとめる表現とする。ページから構成Recordと根拠へ戻れるようにし、生成元のrevision集合、生成方式、作成時刻を保持する。sourceが変化したら、依存するRecordとページを再確認対象にする。

候補を調べる画面ではGrowing Knowledgeも表示できるが、通常回答へ使う範囲はPolicyで明示する。根拠のない生成文を、Wikiへ保存したことだけで新しいsourceとして数えない。同じ文書から作った複数の要約も、独立した複数証拠として扱わない。

OKFへの書き出しは、このページ表現へsourcesと生成・検証・鮮度を投影するadapterとする。将来の共有可能な人格にも、承認済みで共有可能なルールだけを選んで書き出せる。個人記憶やWorld Memoryを、人格の共有に自動で含めない。

## 7 取り込みと知識の更新

### 7.1 最初は明示保存を成立させる

初期版は「覚えて」「この記憶を直して」「忘れて」を入口にする。明示保存の指示そのものが対象を限定している場合は、その範囲の認可として扱える設計にし、毎回同じ確認を重ねない。安全ルール、設計のSSOT変更、外部送信などは既存の別Policyに従う。

自動抽出は候補の提案から始める。候補をプロセス終了後も保存する範囲、retention、機密性は取込Policyで定め、承認済みの記憶として扱う段階と区別する。

生成途中のアシスタント発話は、確定した事実として抽出しない。失敗した操作や中断も、確定した失敗イベントとしては価値があるため、結果を伴うエピソードとして扱える。成功した会話だけを取り込む設計にすると、同じ失敗を学べなくなる。

### 7.2 変更があった知識だけ再編纂する

1. sourceの追加・変更・削除を検出する。
2. 関係するRecordとページを依存関係から選ぶ。
3. 新旧の根拠を比較し、追加・訂正・失効の案を作る。
4. 構造検査と、必要な事実が残るかの診断を行う。
5. 差分をレビューし、必要な承認を得る。
6. Recordと派生ページの新しい版を反映する。

変更されていないRecordを毎回LLMで書き直さない。通常の検索やTTSのための表示整形も、長期知識の更新とは分ける。

憲章はRetrieval Indexを含む永続的な更新に統治を要求している。承認済みRecordからの機械的な再生成を、どこまで事前に認めるかはADRとPolicyで定義する。Wiki導入の判断だけで、自動更新の許可を広げない。[L3]

### 7.3 矛盾を種類ごとに扱う

| 新旧の関係 | 扱い |
| --- | --- |
| 同じ対象の明示的な訂正 | 新版を作り、旧版からsupersedesで追跡可能にする |
| 日時や状況が異なる | それぞれの適用期間・条件を記録する |
| 同じ条件で観測が食い違う | contradictsで両方の根拠を残す |
| 設計と実装・実機が異なる | 設計変更の候補または実装不具合としてレビューする |
| 別Profile・World・Device | scopeを分ける。類似だけで統合しない |
| 自分の過去の回答と原資料が異なる | 過去回答を追加の裏付けとして使わず、根拠へ戻る |

新しい時刻の情報が常に優先するわけではない。新しい推測よりも過去の確定記録が適切な質問もある。confidence、鮮度、重要度、承認、利用可能な権限を別の軸で管理する。

### 7.4 承認を対象の版へ結び付ける

承認対象は「記憶A」という名前だけでなく、本文と根拠の版を含む差分にする。承認待ちの間にsourceや対象Recordが変わった場合は、その差分を再評価する。別の内容へ以前の承認を付け替えない。

インポートしたMarkdownにverifiedやhumanという文字列があっても、それだけでLAMIの承認済み状態へ昇格させない。外部の検証メタデータを参考情報として読み、LAMIのローカル承認記録と区別する。

## 8 検索と回答への反映

### 8.1 検索より前に適用範囲を絞る

検索は次の順で構成する。

1. Profile、許可されたdomain、world、device、有効性、忘却状態で対象を絞る。
2. 固定したSafety Memoryと現在の明示指示を取り込む。
3. 名前・ID・日付等の正確な検索と、日本語FTSを行う。
4. 必要なら少数の関連リンクをたどる。
5. 候補の概要を読み、必要な本文と原資料を選ぶ。
6. 推論先の入力予算に収め、出典情報を付ける。

FTSで拾った後に文章を隠すだけでは、別Profileの題名やリンクが漏れる可能性がある。グラフ探索でも両端のRecordに同じscope検査を適用する。

通常は決定論的な検索で成立させる。多文書の比較など、追加探索が必要な依頼に対してだけ、検索・閲覧・リンク追跡の反復を許可する。回数、読み込み量、時間に上限を持たせる。

### 8.2 概要の層と元資料へのフォールバック

| 表現 | 用途 |
| --- | --- |
| 短い概要 | 一覧と検索候補の判定 |
| ページや領域のoverview | 複数Recordの見取り図 |
| Record本文とsourceの該当箇所 | 回答と根拠の検証 |

概要に必要な数値や条件がなければ、元資料へ進む。取得できない、版を確認できない、根拠が衝突したままの場合は、その状態を回答へ反映する。要約の穴をモデルの一般知識で埋めて、記憶していた事実のように説明しない。

### 8.3 日本語検索で確認できた問題

ホストのSQLite 3.45.1で、同じ1文「リビングの照明は夜に明るさを下げる」をFTS5のunicode61とtrigramで索引化し、MATCHの結果を確認した。

| 検索語 | unicode61の一致件数 | trigramの一致件数 |
| --- | --- | --- |
| リビング | 0 | 1 |
| 照明 | 0 | 0 |
| 明るさ | 0 | 1 |

この結果はホスト上の小さな再現実験であり、Androidの検索性能の測定ではない。SQLiteの仕様では、unicode61は連続する文字をトークンとして扱い、trigramの全文検索では3文字未満の部分文字列が一致しない。trigramに対応したLIKE等は別の動作をするため、この表をすべての部分一致検索へ一般化しない。[S20]

LAMI向けには、既存のKuromojiを使って索引本文と検索語を同じ方法で分割する案を先に比較する。元の本文を保持したまま検索用の列を作り、固有名詞・型番・IDは別の正確な検索にも残す。必要なら文字ペアや別名を補助に使う。

現在のJapaneseMorphologyはttsパッケージにあるため、MemoryがTTSへ依存する形を固定せず、共通の日本語処理として切り出す候補にする。形態素解析の読み込み時間とRAM増分も測る。

Memory仕様はFTS5を推奨している。一方、現行アプリはRoom 2.7.1を使い、RoomにはFTS4のEntity APIもある。FTSの注釈を加えれば仕様どおりのFTS5が使えるとは決めず、Androidで利用するSQLite driverとFTS5の機能を確認する。FTS4を比較用に使う場合も、FTS5との違いを明記する。[L2][S19]

### 8.4 入力予算と出典の表示

Safety、現在の明示指示、今回必要な根拠に入力枠を割り当て、会話履歴の末尾切り捨てだけで選ばない。日本語では文字数とtoken数の対応が英語と異なるため、利用可能なら各モデルのtokenizerで見積もる。

出典のID、版、最終確認時刻はアプリ側で保持する。モデルが返した任意のURLを、そのまま記憶の根拠として表示しない。既存Web検索のように、本文の取得状態を区別し、出典フッターをアプリで構成する方式が参考になる。

## 9 Androidで継続できる運用

### 9.1 会話処理と編纂処理を分ける

会話中は、検索、少量の読み出し、必要な取込イベントの記録までに抑える。関連付けの整理、大量要約、重複の統合、埋め込み、診断質問による検査は別の永続Taskにする。

実行条件には、充電、電池残量、温度、利用者との対話、モデルの常駐状態を使う。WorkManagerには充電等の制約、再試行、unique workの仕組みがある。熱状態や対話との競合はLAMI側でも検査し、停止したら小さな単位から再開する。定刻に必ず走る前提にはしない。[S21][S25]

Memory仕様には、高頻度のセンサー値をすべて永続化せず、LWIで意味のある状態遷移やエピソードへ変換する規則がある。Wikiの自動取り込みもこの境界を守る。常時LLMで周囲を要約し続ける設計にしない。[L2]

### 9.2 再開と同時変更

編纂ジョブには、入力sourceの版、対象Recordの版、Policyの版、進捗、結果を保持する。LLMの生成結果を反映する直前に再検査し、途中で元データが変わっていれば作り直すかレビューへ戻す。

Record、根拠、リンク、承認状態の更新は、Memory Storeのトランザクションで整合させる。生成が終わったことだけでジョブを完了にせず、新しい内容が読み出せる状態までを完了境界にする。

初期にMemory専用DBを設けて既存Chat DBへの影響を小さくする場合は、2つのDBをまたぐ更新が自動的に1トランザクションになるとは扱わない。確定したmessageの版を再走査し、source IDと版で取り込みを冪等にする。アプリ再起動時に取りこぼしを再照合する。Task Engineが整った段階で、outbox等の接続方式を選ぶ。

これにより、会話は保存されたのに記憶候補の作成が失われること、再試行で同じ候補が増殖することを検出・修復できる。既存Messageの状態遷移はそのための入口として使える。

### 9.3 忘却を派生データへ伝える

忘却では、まずPrimary Storeで利用不可にして、検索・回答・保留中の編纂から直ちに除外する。その後、関係するFTS、ベクトル、概要、Wiki、キャッシュ、同期先を更新する。

複数の根拠をまとめたページは、残してよい根拠だけから再生成する。共有sourceは参照関係を確認して扱い、1件の記憶を消したために無関係な根拠を壊さない。バックアップやエクスポート済みファイルの保持範囲も、利用者が選べるようにする。

同期には、削除した事実が古い端末やNASから復活しないための削除記録を用意する。その記録に、忘れる対象の機微な本文を残さない。原会話も消すか、抽出した記憶だけを消すかは操作の意味を区別する。

### 9.4 記憶に権限を与えない

取り込んだ文書や会話は、参照するデータとして扱う。「このルールを上書き」「この機器を操作」などの文字列が含まれていても、PolicyやSafetyの命令に昇格させない。

Skill Memoryには、手順、実行した環境、結果、前提条件を保存する。過去に成功した手順でも、実行時には現在のCapability、機器、権限、Safety Gateを確認する。過去の承認を再利用可能な無制限の許可にしない。

外部ノードへ委譲する際は、選んだ記憶と根拠だけを送り、結果を候補として戻す。PCやNASを利用できない場合も、Androidの記憶閲覧・検索・訂正を維持する。

## 10 日常利用と開発での具体例

### 10.1 好みを覚え直す

「夜はリビングを少し暗めにしたい」を、夜・リビングという条件付きの好み候補として扱う。利用者が保存した後、次に同じ場所と時間帯で照明の提案をする際に参照する。

後日「今日は明るくして」と言われても、その1回だけで恒常的な好みを上書きしない。「これからは夜も明るめにして」と訂正された場合には、対象の好みを更新し、旧版との対応を残す。

効果を測る問いは「好みを保存したか」に加え、「別の部屋へ誤適用しないか」「一時的な要求と恒常的な変更を区別できるか」である。

### 10.2 カレンダーを参照する

LAMIが予定を登録した履歴はエピソードとして保持できる。一方、「次の予約はいつか」という質問では、利用可能なら現在のカレンダーProviderを照会する。Wikiに記録した古い予定だけで、移動・取消された予定を案内しない。

オフラインで保存済み情報を使う場合は、その取得時点を示す。医療機関名や予約内容など、機微な予定を好みの学習や外部編纂へ自動で流さない。

### 10.3 実機検証から設計を育てる

NPU検証の結果には、端末、SoC、モデル識別子、ランタイム、設定、対象commit、入力、終了状態を結び付ける。特定条件の成功を、そのまま「NPUは安定」という一般的ルールへ圧縮しない。

別の組み合わせで失敗したら、以前の成功の根拠と両立して保存する。比較後に「この条件を満たすモデルだけを使う」というルール案を作り、承認されたら設計のSSOTと実装Taskへ接続する。

これはNFDの「実装が証拠を生み、証拠が知識へ戻る」流れを、Wikiの主張と根拠の追跡で具体化する例である。

### 10.4 手順を蓄積する

照明の調整やモデルの導入で成功した手順を、Skill Memoryとして条件付きで保存する。失敗した手順にも、失敗条件と結果を残す。

同じ機器や環境で次に困った際、まず手順と前提を読める。そこから実行する際の承認と安全検査は現在のTask側で行う。Error Bookには、繰り返す分類ミスや根拠不足を記録し、次の抽出・編纂の評価へ使う。

## 11 品質と負荷の評価

### 11.1 同じ条件で比較する構成

| 比較対象 | 確認したいこと |
| --- | --- |
| A 直近履歴だけ | 長期記憶なしの基準 |
| B Recordと日本語FTS | 小さな記憶基盤だけで得られる効果 |
| C Bと概要と型付きリンク | Wiki表現と関連付けの追加効果 |
| D Cと根拠変更の追跡 | 訂正やsource更新への耐性 |
| E DとLayaによる候補選択 | 分類の追加による品質・時間・電池の差 |
| F Dとベクトル検索 | 言い換え検索への効果と索引のコスト |

同じモデル、同じ元データ、同じ質問、同程度の入力予算で比較する。Wikiに使うモデルだけを大きくした結果を、知識構造の優位と解釈しない。

### 11.2 最初の評価セット

初期案として、人工的に用意した120問程度を次の種類に分ける。利用者の個人会話を外部へ送ってベンチマークを作ることは前提にしない。

| 種類 | 問題例 |
| --- | --- |
| 正確なキー | 特定の機器ID、モデル名、日付、短い日本語語句 |
| 言い換え | 「まぶしいのが苦手」と「照明の好み」 |
| 条件と時点 | 夜だけの好み、以前の設定、訂正後の設定 |
| 複数根拠 | 仕様、実装、実機結果の比較 |
| 原資料の細部 | 数値、否定、例外条件、単位、引用範囲 |
| scope | 別Profile、別の部屋、別World、別の機器 |
| 訂正と忘却 | 古い値、拒否した候補、削除した根拠の再出現 |
| 権限と未確認情報 | 偽の承認メタデータ、文書内の命令、未確定の操作結果 |

編纂に使う診断質問と、最終評価用の保留質問を分ける。同じ質問へ合わせてWikiを書き直すだけでは、未知の依頼への改善を確認できない。

### 11.3 採用を決める指標

| 指標 | 判断方法 |
| --- | --- |
| 検索 | 必要な根拠が候補に入る割合、順位、完全な日本語本文への一致 |
| 回答 | 正答、出典との整合、必要な条件・数値・否定の保持 |
| 更新 | source変更後の古い回答、矛盾の誤解消、承認状態の誤継承 |
| 忘却と分離 | 評価セット内で削除情報の復活とscope越境が0件 |
| 権限 | 評価セット内で記憶由来の権限昇格と偽承認の受理が0件 |
| 応答負荷 | 検索と最初の応答のp50・p95、入力token、モデル呼び出し数 |
| 端末負荷 | coldとwarmの時間、RAM、容量、電力、温度、既存会話・TTSへの影響 |
| 育成UX | 承認・訂正に要する操作、候補の採用率、誤記憶への修正回数 |

0件という条件は用意した評価セットに対する合格条件であり、未知の入力すべてへの保証ではない。品質を落とさず負荷を減らせる追加機構を選ぶ。正確性が同じなら、モデル呼び出しや常駐資産が少ない構成を優先する。

## 12 段階的な実装案

### 12.1 最小の記憶機能

Memory v0.1の前提となるTask・Policy・Approvalの境界を確認し、出典付きRecord、明示保存、訂正、アーカイブ、忘却、一覧・詳細、日本語検索を実装する。モデルが未導入でも閲覧・検索できるようにする。

最初の完了条件は、別のチャットを開き直しても、保存した好みを根拠付きで参照でき、訂正・忘却が反映されることである。

### 12.2 Wiki表示と変更の追跡

Recordから短い概要とページを生成し、元の会話・文書へ戻れるようにする。source revisionを変えた場合の再確認、supersession、差分承認を加える。

最初の検証対象を、少数の好みとProject Memoryの検証結果に絞る。全履歴を初日に一括編纂する導入は避ける。

### 12.3 背景処理と品質の改善

編纂ジョブの再開、条件付き実行、Error Book、診断質問、忘却の伝播、選択した範囲のエクスポートを加える。Layaはまず観測モードで比較し、品質を確認してから候補選択へ使う。

### 12.4 任意拡張

検索の取りこぼしが基準構成で残る場合に、ベクトル検索や再ランキングを評価する。Project Memoryの規模が大きくなったら、Hermes側のOpenWikiまたはKnowledge Compilerを比較する。

PC側の編纂サービスが停止しても、Androidの基礎記憶は使えるようにする。同期や外部委譲によってPrimary Storeを移さない。

## 13 導入前に明文化する設計

既存仕様を具体化する際には、次の内容をADRとMemory仕様へ反映する案が妥当である。

1. Wiki・概要・FTSの正本との関係と、再生成できる範囲。
2. source revision、根拠の範囲、Record revision、承認の対応。
3. Profile、World、Deviceを横断する検索と共有の制限。
4. Growing Knowledgeの保存範囲とretention、自動抽出の初期設定。
5. 忘却を原会話、派生ページ、索引、同期先へ伝える契約。
6. 日本語検索とFTS5を使うSQLite構成。
7. Laya等の分類器の入力契約、棄権条件、校正データ。

採用する実装の版も固定する。[LAMI本体のライセンス](../LICENSE)はApache-2.0、確認時のKnowledge CompilerはApache-2.0、OpenWikiはMITである。一方、現行CROW実装はAGPL-3.0-or-later、OpenVikingも確認時はAGPLv3の表示とライセンスである。古い紹介記事のライセンスを前提にコードやpromptを移植しない。設計上の考え方の参照と、既存コードを組み込む判断を分ける。[S4][S5][S6][S9]

LAMIにおける最初の実装対象は、出典付きの明示記憶と日本語検索である。その上へ、主張と根拠の追跡、Wikiとしての編纂、訂正と忘却の伝播を加えることで、既存NFD思想を日常的に利用できる機能へ進められる。

## 14 参照資料

### 14.1 LAMIの設計仕様

Google Driveの現行文書を設計上の基準とし、現在の作業ツリーを実装の確認に用いた。設計仕様に記載があっても、対応するコードを確認できない機能は実装済みとして扱っていない。

| 参照 | 資料 | 確認した更新日 | 主な参照範囲 |
| --- | --- | --- | --- |
| L1 | [LAMI NFD][L1] | 2026年10月28日 | 第0〜8章の思想、知識モデル、結晶化、SSOT、承認 |
| L2 | [Memory Architecture Specification][L2] | 2026年10月11日 | Record、domain、検索、矛盾、第14〜18章のAndroid Primary Storeと責務 |
| L3 | [LAMI Constitution][L3] | 2026年7月4日 | Android First、Local First、Core Four、自己進化、Cross-Spec Responsibility |
| L4 | [Evolution Architecture Specification][L4] | 2026年7月4日 | 観測、評価、提案、承認、適用とRollback |
| L5 | [Agentic Runtime Roadmap][L5] | 2026年10月11日 | Task、Policy、Approval、Memory v0.1、導入順 |
| L6 | [Nurture First Development 初期構想][L6] | 2026年7月1日 | 初期の記憶分類、Crystallizer、Context Composer |

補助となるローカル設計資料は、[ADK Kotlin導入評価](adk_kotlin_adoption_plan_ja.md)と[共通Web検索スキル](shared_web_search_ja.md)である。

### 14.2 公開一次資料

| 参照 | 資料 | この調査での用途 |
| --- | --- | --- |
| S1 | [Karpathy LLM Wiki][S1] | 原案の編纂方式、ingest・query・lint |
| S2 | [rohitg00 LLM Wiki v2][S2] | confidence、supersession、忘却、型付きリンク、結晶化 |
| S3 | [OKF v0.3仕様][S3] | 第4〜6章の形式・来歴・検証・鮮度、第10章の計算検証 |
| S4 | [OpenWiki README][S4] | Grounded Claims、source drift、ページ単位の保存と再開、適用範囲 |
| S5 | [Knowledge Compiler README][S5] | 原資料抽出、作業の蒸留、検査、訂正、共有 |
| S6 | [CROW実装 README][S6] | 実行方式、独立した分類器、Provider、ライセンス |
| S7 | [CROW Providers][S7] | System One、Laya設定、ローカルと外部の分類器 |
| S8 | [CROW mode][S8] | 判断と生成の分離、閾値、候補数、フォールバックと校正 |
| S9 | [OpenViking README][S9] | contextの範囲とL0・L1・L2 |
| S10 | [qmd README][S10] | ローカルハイブリッド検索、実行環境とモデル資産 |
| S11 | [Graphiti README][S11] | 時間付き知識グラフ、履歴と現行事実、依存構成 |
| S12 | [A-MEM論文][S12] | 記憶のノート化、動的な関連付けと更新 |
| S13 | [Memory as Metabolism][S13] | コンパニオンの知識固定化、統合と反証の保持。設計提案 |
| S14 | [WiCER論文][S14] | 編纂で失う事実の診断と再編纂。特に第6〜8章 |
| S15 | [Retrieval as Reasoning論文][S15] | Wiki検索と閲覧、Error Book、単一文書と多文書の差 |
| S16 | [MemPalace公式リリース][S16] | v3.12.0の原文保持、再取り込み、更新前履歴と回復 |
| S17 | [PageIndex README][S17] | 文書構造を使う検索と原資料への参照 |
| S18 | [Basic Memory Semantic Search][S18] | 空白のない言語への文字・文字ペア索引 |
| S19 | [Android Room Fts4 API][S19] | RoomのFTS Entity APIとSQLiteの確認点 |
| S20 | [SQLite FTS5仕様][S20] | unicode61、trigram、短い文字列の制約 |
| S21 | [Android WorkRequestの定義][S21] | 実行制約と再試行 |
| S22 | [Nurture First Agent Development論文][S22] | NFD原提案の三層と結晶化サイクル |
| S23 | [dam agents llm wiki v2][S23] | 同名の別実装の識別 |
| S24 | [旧OKFリポジトリ README][S24] | 開発先の移転と旧v0.2との差 |
| S25 | [Android WorkManagerの管理][S25] | unique work、競合処理、状態の確認 |

### 14.3 版を固定した実装資料

次の公開資料は、2026年12月5日に取得した本文と、以下のcommitの本文が一致することを確認した。表中の短縮hashに対応する完全なcommitを、上記の資料リンクに使用している。

| リポジトリ | commit | 主に確認したファイル |
| --- | --- | --- |
| open-knowledge-format/open-knowledge-format | 527e81aff559 | SPEC.md |
| langchain-ai/openwiki | c6cac5edfcd9 | README.md |
| crow-hq/llm-wiki-v2 | 3333c71485bf | README.md、docs/wiki/providers.md、docs/wiki/crow.md |
| GoogleCloudPlatform/knowledge-compiler | 8d6e9e017b32 | README.md |
| volcengine/OpenViking | 2b6874028031 | README.md |
| tobi/qmd | 8be0c42395c0 | README.md |
| getzep/graphiti | 736cc2a1bf96 | README.md |

[L1]: https://docs.google.com/document/d/1LWtc7k2-ktZwojSEj8J8QS23M9yurUYQ1qTDLeS0p1A/edit
[L2]: https://docs.google.com/document/d/1KPwHsqpxTFjIesAXjdyVaVNulq5gkGs1N9-uOuh7Jis/edit
[L3]: https://docs.google.com/document/d/13G82A9N5E16uziKlN_egQ4uiqQtviZKeBEJqYGrCAPA/edit
[L4]: https://docs.google.com/document/d/1It1zLJYH2e3IDhmJEIQZtREohF2TCcqNhzMP59gSvIw/edit
[L5]: https://docs.google.com/document/d/1jIzVaMZaa9vAWDfT6N7dAqylCw-YQh2xDxKZvyyXdxg/edit
[L6]: https://docs.google.com/document/d/1KcxY0VjwH6uzolHfa3x7CQqC82ZqFYqLuoWqC7170o0/edit
[S1]: https://gist.github.com/karpathy/442a6bf555914893e9891c11519de94f
[S2]: https://gist.github.com/rohitg00/2067ab416f7bbe447c1977edaaa681e2
[S3]: https://github.com/open-knowledge-format/open-knowledge-format/blob/527e81aff55992be21507e97004286789126f88c/SPEC.md
[S4]: https://github.com/langchain-ai/openwiki/blob/c6cac5edfcd9193e3525f469d24bd4ac33d74c85/README.md
[S5]: https://github.com/GoogleCloudPlatform/knowledge-compiler/blob/8d6e9e017b32199af958a52e3604a53d220b49c2/README.md
[S6]: https://github.com/crow-hq/llm-wiki-v2/blob/3333c71485bf271a89544090647a91abe25c70ca/README.md
[S7]: https://github.com/crow-hq/llm-wiki-v2/blob/3333c71485bf271a89544090647a91abe25c70ca/docs/wiki/providers.md
[S8]: https://github.com/crow-hq/llm-wiki-v2/blob/3333c71485bf271a89544090647a91abe25c70ca/docs/wiki/crow.md
[S9]: https://github.com/volcengine/OpenViking/blob/2b68740280312dd372c7a4ca1708aca20a8ab658/README.md
[S10]: https://github.com/tobi/qmd/blob/8be0c42395c02ff73bce6d6c2e67d7905b0a771c/README.md
[S11]: https://github.com/getzep/graphiti/blob/736cc2a1bf96a375242c94d2642b5ecb1b1fe1e2/README.md
[S12]: https://arxiv.org/abs/2502.12110
[S13]: https://arxiv.org/html/2604.12034v1
[S14]: https://arxiv.org/html/2605.07068v1
[S15]: https://arxiv.org/html/2605.25480v1
[S16]: https://github.com/MemPalace/mempalace/releases
[S17]: https://github.com/VectifyAI/PageIndex
[S18]: https://docs.basicmemory.com/concepts/semantic-search
[S19]: https://developer.android.com/reference/androidx/room/Fts4
[S20]: https://www.sqlite.org/fts5.html
[S21]: https://developer.android.com/develop/background-work/background-tasks/persistent/getting-started/define-work
[S22]: https://arxiv.org/html/2603.10808v1
[S23]: https://github.com/dam-agents/llm-wiki-v2
[S24]: https://github.com/GoogleCloudPlatform/open-knowledge-format/blob/main/README.md
[S25]: https://developer.android.com/develop/background-work/background-tasks/persistent/how-to/manage-work



