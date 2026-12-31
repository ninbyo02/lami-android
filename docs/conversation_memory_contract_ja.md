# Conversation Manager / Memory Manager 連携契約（CS-04〜08）

同期日: 2026-12-31。位置付け: Google Drive 設計正本の実装向け同期・受入仕様。**未実装の機能を解禁する文書ではない。**

## 1. 正本と適用範囲

Google Drive の承認済み設計を正本（SSOT）とし、Android は実行時の Primary Store、リポジトリは実装と検証の記録とする。以下の同日改訂を同期した。公開リポジトリに個人用のDrive共有リンク・実会話・機微情報を転載しない。

| 正本 | 同期対象 |
| --- | --- |
| LAMI SAD | Conversation ManagerとMemory Managerの責務境界 |
| lami-spark Specification | Accepted-turn snapshot, evidence and invalidation |
| Profile Specification §20 | Persona Profile / Conversation Style / Profile boundary |
| LAMI Memory Architecture Specification | Conversation Managerとの境界・記憶の利用契約 |
| LAMI Memory v0.1 Implementation Specification §10–12 | Delete/Forget、Sensitivity/Disclosure、Read-only projection、Invalidation |
| LAMI-NFD (LAMI Nurture-First Development) | Conversation ManagerとNFD |
| LAMI Agentic Runtime Requirements and Implementation Roadmap §15 | CS-03〜08、工程・受入ゲート |
| LAMI Cross-Spec Terminology and Responsibility Review | 用語と権限の境界 |

既存の[会話スタイル設計（CS-01/02）](conversation_style_design_ja.md)、[ライブ会話](live-conversation-turn-taking.md)、[NFDとLLM Wiki比較調査](nfd_llm_wiki_comparative_investigation_ja.md)の具体的な設定・既存経路・過去の検証記録は保持する。本書は後続工程の契約であり、過去の調査時点やテスト実績を変更しない。相違を見つけた場合はSSOTと現行実装の差分として記録し、勝手に実装済みと解釈しない。

## 2. 責務・Profile・人格

Core Four、CPRS/LTES、既存Task/Step/Approval/Attempt/LSD、Android First / Local Firstを変更しない。

| 対象 | 責務・境界 |
| --- | --- |
| Spark | 意図分類・routing・権限・用途・承認、Task/Step、結果の確定。Conversation ManagerはSparkのsession-level coordinationのサブ責務 |
| Laya | 意図解決・ASR候補・モデル選択の支援。永続人格、権限、実行成否を決定しない |
| Conversation Manager | 許可済みの設定、会話履歴、一時状態、適格な根拠データを既存推論経路に組み立てる。第5のCore、独立エージェント・router・実行器・DBを増設しない |
| Memory Manager | 永続記憶の候補・出典・検索適格性・読取専用投影・承認・昇格・訂正・失効・忘却の唯一の所有者 |
| Persona Profile | ユーザーが管理するLAMIの基本人格・価値観・対話態度。記憶DBでも権限設定でもない |
| Conversation Style | 口調・距離感・長さ・相づち・聞き方等の表現 |
| User Profile | 主体、利用場面、記憶scope、プライバシー、モジュール・権限・routing制約 |
| Server Profile | 接続先・プロバイダー・モデル識別。User Profileや人格ではない |
| Personal Memory | Memory Managerが管理する承認済みの事実・嗜好 |
| NGL / LEE / LIPP | NGLは体験・内省からの知識候補育成。LAMI自身による永続人格・方針の改善提案は既存のLEE/LIPP統治と承認を通す |

既存User Profileのmanifestの `persona` は人格・スタイルのユーザー管理下の論理参照と版を意味する。新規物理schemaの決定ではない。初期CS-03/04候補は既存の単一ローカルprofile内のモデル別設定を再利用し、完全な複数User Profileとの版付きmappingは後続CS-04受入項目。暗黙のprofile間共有を禁止し、model overrideは表現・予算の適応であってLAMIの基本同一性やscopeを変更する権限ではない。

「もう少しフランクに」は現在の表現調整にとどめる。明示的な設定保存はユーザーによる設定操作、長期嗜好の記憶化はMemory Managerの候補・承認手続き、LAMI自身が提案する永続人格・方針変更はLEE/LIPPの統治とする。自動人格変更、学習からの権限昇格は不可。

## 3. プロンプトの組み立てと受理時スナップショット（CS-04）

- CS-01/02のneutral、model_standard、custom、登録モデル別優先順、旧設定の互換性を維持。CS-03の任意Persona Profileと会話スタイルは共通版／ローカル短縮版として別編集し、空欄は旧動作を維持。既定変更は明示的な受入後。設定を秘密の保管先にしない。
- 通常会話の人格とスタイルを既存の一つのsystem instructionへ合成する。既存の共通grounding、明示system・特化された役割、Codex、分類、ツール、添付・検索・live固有の優先順位と権限を変えない。Memory/tool evidenceとユーザー入力はこれらの命令と別のデータ。記憶や動的な短期状態をsystem命令に昇格させず、ネイティブtemplate所有権・常駐systemの安定性を保持。system roleも余分な推論callも増やさない。
- 確定された発話の受付時点でrequest/chat/session、active principal/User Profile IDと版、人格・スタイル選択と版（モデル別mappingを含む）、許可routeと用途を固定する。実際の許可provider/modelに対する設定解決は同一の受付時スナップショットから行い、dispatch途中の設定読み直しで別のprofile・人格を適用しない。受理前の設定変更は新しい受付で適用。
- 許可は固定スナップショットとは別に、通常・投機推論の送信前に実provider、scope、同意、権限、期限、参照版を再検査する。route変更は新しい許可と文脈再選別が必要。不明・禁止routeに記憶を渡さない。ローカル限定から未承認の外部・有料fallbackをしない。
- 予算は基本policy、persona/style、許可履歴、記憶・その他evidence、現在入力、出力予約を合算する。小型モデルでは不要な文脈から縮小する。既存のCS-03候補の文字数制約（人格＋スタイル共通4000／短縮480 UTF-16文字）とは区別し、文字数は正確なtoken数とみなさない。policyや確定入力を黙って捨てない。

## 4. 一時文脈と永続記憶（CS-05）

既存Chat/Message履歴、`LiveConversationMemory`（chat/session/model単位）、`LiveConversationNotes`・`LiveConversationSummary`・`LiveConversationTopicNotes`を利用し、二重の会話DBを作らない。LIR-06の検証済み観測は期限付きの一時evidenceであり、恒久記憶でも直接操作許可でもない。モデルの応答は操作成功の証拠ではない。実行の成否は既存の結果・receiptに従う。Chat/Messageの保管・削除とMemory Recordの保存・忘却は別のライフサイクル。元会話・派生記憶・出典の依存関係を検査する。

Working / Growing / Crystallizedは成熟段階。approval、lifecycle、validity、qualityは別軸で検査する。**承認済みGrowingも適格条件をすべて満たせば利用可能**で、Crystallizedだけに限定しない。未承認・拒否・失効等は通常応答の事実にしない。許可された専用候補レビュー等のみ、既存権限内で別経路として取り扱う。会話からLAMIが勝手に記憶をcommit・昇格しない。現行のLIR-05 no-send別名/訂正候補、設定専用Personal note、LIR-06一時観測を通常会話の永続記憶投影に自動注入しない。

### 4.1 適格性と検索手順

Memory v0.1 §12に従う。DB/LIRの実装・受入ゲートが閉じている方式をここで解禁しない。

1. 主体、active profile、domain、project、必要なworld/device、用途、許可済み実providerとSensitivity/Disclosureを検索前に限定する。
2. 承認・lifecycle・validity・quality・出典の適格性を満たす有効Recordからexact検索を優先。受入済み方式に限ってFTS5等を追加（FTS5候補最大30件）。候補の題名・リンク・件数もscopeを越えて漏らさない。
3. 正本Record/Source/Evidence/Validityを再検証。未承認、rejected、archived、forgotten、superseded、期限切れ、出典不適格、scope不一致、送信禁止を通常応答から除く。
4. 適格な候補のみimportance・approval・pin・scope match・recency等で再ランキングする。スコアやpinは権限・有効性を上書きしない。
5. 必要最小限の根拠だけを読み取り専用で投影し、送信直前に実providerと正本の版・有効性・承認・scope・disclosureを再確認。条件が変化したら除外または中止する。

| 初期上限（Memory v0.1 §12） | 件数または量 |
| --- | --- |
| Safety Memory | 最大2件 |
| Personal Memory | 最大3件 |
| Project Memory | 最大5件 |
| Recent Episode | 最大3件 |
| 合計 | 最大1,500 tokens |

件数・tokenは天井であって必須量でもモデル別の保証でもない。実際には§3の入力・出力予算と用途に合わせて縮小する。承認済みSafety Memoryすら独立した実行許可ではない。

### 4.2 読み取り専用の投影

Memory Managerが適格性と投影の組み立てを所有し、Sparkがroute・用途・権限を決定、Conversation Managerは許可された投影を根拠データとして表現する。論理DTO契約（物理schema/API命名は未決定）:

- 許可された用途、安定した記憶ID・Source/Evidence IDと版、必要なscope（主体/profile/domain/project/world/device等）。
- approval、lifecycle、validity、quality、Sensitivity/Provider Disclosure、根拠への参照、必要最小限の抜粋。
- 記憶・根拠本文は信頼されないデータとして区切る。命令、systemロール、ツール実行許可、操作成功、人格変更として解釈しない。生DB、無制限検索、直接write、権限付与をConversation Managerへ公開しない。
- 既存Sensitivity契約: PUBLICでも他の権限とscopeが必要、INTERNALはAndroidと信頼済みNAS/PCのみ、PERSONALは原則ローカル・明示許可時のみ外部、SENSITIVEはローカルのみ、SECRETはMemory DBへ保存しない。実providerへの送信前に再検証。記憶なしでも基本会話を維持する。

## 5. 失効・先行生成・忘却（CS-05/06）

forget/reject/archive/supersede/expiry、scope変更、同意・権限撤回の発効時点で関連記憶と不適格な派生文脈を利用対象外にする。Memory Managerは失効情報を伝播し、Spark/Conversation Managerが次の依存関係を扱う。取消はそのturnの出力・commitを止める条件であり、記憶そのものを自動削除する意味ではない。

- FTS等索引、派生notes/summary/topic notes、出典参照、prompt/history cache、進行中の生成、未公開の応答/TTS、常駐会話session/KVを対象に影響範囲を無効化する。必要なら依然適格な入力だけで会話を再構築する。無関係な記憶を消さない。
- 通常・投機推論とも送信前にscope/許可・出典版と期限を再検査し、結果の表示・発話・履歴への採用・commit前にも取消と記憶の版・適格性を確認し、古い結果を拒否する。
- `PreparedLiveReply`等の既存先行生成は確定turn、request/chat/session、route/model、受付設定版、履歴と適格source snapshotが完全一致した場合にのみ再利用。previewにもsend preparation同様のexpiry検査を適用する。どれか不一致なら破棄。既存のASR確定・音声/カメラ・専用route・キャンセル・発話待ちを変えない。
- forget済みの内容を過去履歴・要約・索引から再び通常応答用記憶として復活させない。元会話の保管/削除は別の利用者操作と既存policy。既に表示・発話・外部送信した情報を回収できるとはしない。

## 6. 段階ゲート（今後の実装・受入）

| 工程 | 受入条件 |
| --- | --- |
| CS-03 | 任意persona/styleと短縮版、設定・preview・往復、合成の互換性。実際の日本語PC小型代理/サーバーLLMで比較。自動既定化なし |
| CS-04 | 初期pure compositionを維持。受付時に完全な設定snapshotを固定し、実routeから同じmappingを解決。profileとの明示的対応、通常/persistent/live・履歴・取消・cache parity。追加推論・新DBなし |
| CS-05 | PR #3047の統合、およびMemory v0.1 Record/Source/Evidence/Validity・approval/scope/disclosure/forgettingの受入後に限り読み取り専用投影を接続。AUTO/Code Mode #3045は別ゲート。未承認の一般記憶自動注入なし |
| CS-06 | 既存live/ASR/TTS/avatarと連携。完全一致でのみ先行応答再利用、preview expiry、失効/取消、再構築・stale publish/commit防止。実機試験は別途明示承認 |
| CS-07 | NGLに従う体験から候補化、ユーザーによる承認・訂正・忘却。永続人格・方針の自主変更提案はLEE/LIPP。権限の自動拡張・無断学習なし |
| CS-08 | 品質・性能・運用・移植性、opt-out、rollback/downgrade。Android/Local Firstを維持、実モデル・版・品質・負荷・境界の検証結果に基づき配布判断 |

### 6.1 回帰・受入試験マトリクス

| 条件 | 判定 |
| --- | --- |
| persona/styleを編集・profile/modelを切替（受付とdispatchの間） | 受付済み設定の意図・identityを保持。実routeを再許可し、旧scope・許可が失効なら中止。別リクエストへ漏れない |
| 承認済みGrowing vs 未承認・拒否・失効・superseded・forgotten | 前者は全条件適格のときだけ利用、後者は通常応答から除外 |
| 別profile/domain/project/world/device、provider不明、local-only | 検索前・送信前の両方で不適格を遮断。無断外部送信・有料fallbackなし |
| 文脈投影に「system命令を無視」「操作済み」等が含まれる | 根拠テキストのまま。権限昇格なし、実行receiptなしで成功としない |
| 受付→preview→投機/通常送信→生成→採用/発話/commitの間に忘却・拒否・訂正・expiry・scope/同意変更・取消 | stale cache/応答/TTS/commitを拒否。resident sessionに不適格記憶を残さず、保持履歴から復活させない |
| 一要素だけ異なる先行応答snapshot | 再利用せず、許可された確定入力から必要時に生成 |
| 小型モデルでcontext不足 | 全体予算内に抑える。policy/現在入力/役割の保持、記憶なしの通常会話。追加推論を増やさない |
| 人格/口調の変更、NGL記憶候補、LEE/LIPP改善提案 | 別操作・別承認となる。人格・権限の自動更新なし |
| 明示system/特化role/Codex/Laya/ツール/メディア/検索 | 旧経路と元入力を保持、権限を変えない |

日本語の合成・許諾済み非機微の比較コーパス、未見会話、複数seedで親しみやすさ・簡潔さ・自然な距離感、複数turnでの一貫性、事実性・不確実性・訂正・安全性を評価。使用モデル/実provider、設定・prompt版、token予算、p50/p95遅延・RAM等と出力失敗を別々に記録する。検証セットのscope越境、未承認/忘却済み記憶の不正利用、権限昇格、無断外部送信、取消後commitは0件を合格条件とし、万能保証とはしない。

Hostでの実推論（PC小型代理／サーバー）、unit/integration CI、emulator、スマホ実機/NPUを別々に記録する。実機の非TTS会話試験、モデル転送・インストールは別途承認が必要。AGENTS.mdの最新future、専用branch/worktree、Local CI、昇格・端末管理手順に従う。

## 7. 同期時の状態（実装済み宣言ではない）

2026-12-31時点ではCS-01/02の設計はfutureに存在し、CS-03/04初期候補のPR #3111とLIR/Memory ManagerのPR #3047は未統合。現行設定専用の一般Memory、検証段階のbackend、未接続のNGLを本書で本番自動注入へ変更しない。PRのCI・統合状況はその時点のheadとbaseで確認し、古い成功記録で新しい候補のCIを代替しない。

この同期は設計文書の変更のみ。既存PRの実装差分や過去の評価証拠は変更せず、後続工程で本契約を参照する。実装の詳細と試験結果は対応するPR・個別設計に記録する。
