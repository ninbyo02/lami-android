# LAMI ADK Kotlin 導入評価と実装計画

評価日: 2026-10-11。対象: `ninbyo02/lami-android` のローカル作業ツリー、HEAD `254f0e3887a37fbb564bc81cdabbd355aa87cebd`。未コミットの開発変更を含む状態で評価したため、公開ブランチと一致するとは限らない。

状態: 導入候補の評価・計画。ADK依存追加、実験フレーバー作成、実機互換性確認はこれから行う。

## 1. 採用方針

ADK Kotlinは、Lami-Spark Liteのモデル呼び出し・ツール呼び出し・エージェント対話を支える実装候補として評価する。LAMIのCapability Registry / CPRS、Policy、Approval、Persistent Task Engine、Memory Managerの責務は維持する。

最初の対象は、ローカルのモデル状態・推論統計を読む診断エージェントとする。既存のLiteRT-LM、独自NPU経路、Compose、TTS、会話DBを全面置換する段階には進めない。CPUで成立する最小実験から始め、NPUは別の互換性ゲートを通す。

既存のエージェント基盤ロードマップにある「Task Engine → Spark Skeleton → Approval Gate → Local Tool Execution → Task Card → Memory v0.1 → Hermes Delegation」の順序を維持する。ADK評価はLocal Tool Executionと、後段のLLM Plannerを実装するための候補比較として組み込む。

## 2. 記事と公式ソースから取り込む要素

2026-09-09の記事はADK Kotlin 1.0を紹介している。公式READMEの確認時点の依存例は1.3.0である。記事の1.0.0、READMEの1.3.0、GitHub mainのAPIを同一の仕様として混ぜない。実装時は公開済みartifact、対応タグ、POM/Gradle metadataを確認し、採用版を固定する。[S1][S2]

| 要素 | LAMIでの用途 | 優先度と条件 |
| --- | --- | --- |
| `LlmAgent` / Runner | Spark配下の対話・ツール提案ループ | 最小診断エージェントで評価。最終実行権限はLAMI側 |
| `@Tool` / `@Param` / KSP | 型付き入力・出力とツール定義の生成 | 高。既存のKSP/Roomと共存を確認 |
| HITL / confirmation | Approval UIで停止し、承認後に再開 | 高。LAMIの承認記録と結びつける |
| `SkillToolset` / progressive disclosure | モデル準備・推論診断の手順を必要時に読み込む | 高。ただしtool-capableモデルが必要 |
| Session persistence / resumability | 対話状態・ツール確認待ちの復元 | 中。Taskの永続化・ジョブ再開とは別管理 |
| Context compaction | 長い会話の入力コンテキストを縮約 | 中。元履歴・承認記録・記憶の出典を保持 |
| LiteRT-LM integration | オフラインのツール呼び出し付き推論 | 高。LAMIのnative stackとの互換性を先に確認 |
| AppSearch memory | Memory Manager配下の検索インデックス候補 | 後段。Room/SQLite + FTSの初期計画と比較 |
| Firebase AI Logic | 明示選択したクラウド推論Provider | 後段。外部送信・費用・オフライン時の動作を定義 |
| ML Kit Gemini Nano | 対応端末での軽量会話Provider | 後段。現行READMEではtool calling未対応 |
| Multi-agent / A2A / VertexAI | 専門エージェントや任意の外部ノード | 最小Task経路完成後。Android単体動作の必須条件にしない |

LiteRT-LMのtool calling対応はSDKだけで決まらない。公式Androidサンプルと統合テストは、ツール使用向けに学習されたモデルを要求する。既存モデルが普通の会話を生成できても、構造化ツール呼び出しが成立するとは限らない。[S3][S4]

## 3. 現在の実装との対応

ADK固有の依存・APIは評価対象のソースで検出されていない。以下の「実装済み」はLAMI独自の機能を意味し、ADK導入済みという意味ではない。

| 対象 | 評価 | 根拠と不足 |
| --- | --- | --- |
| ADK依存 / `LlmAgent` / Runner | 未導入 | `app/build.gradle.kts`、version catalog、`app/src/main`に該当定義なし |
| LiteRT-LM推論 | 独自実装あり | `NpuKotlinConversationProductRoute.kt`でEngine/Conversationを直接使用。ADK Model adapterは未導入 |
| 複数ターン・system instruction | 独自実装あり | `LocalConversationPolicy.kt`と保持Conversation。ADK compactionは未導入 |
| 会話永続化 | 独自実装あり | `ChatDatabase.kt`はChat/MessageのRoom DB、schema v14。ADK `RoomSessionService`の保存形式ではない |
| 生成の完了・取消・再起動後中断 | 独自実装あり | `db/repository/ChatRepository.kt`。永続Task/Step/approval/checkpointの完成を示さない |
| Engineの保持・解放 | 独自実装あり | `LocalInferenceEngineHolder.kt`と`HeldEngineLifecycleBridge.kt`。ADKと所有権を調整する必要あり |
| KSP | 基盤あり | Room compiler用に導入。ADK processor・生成ツールは未導入 |
| `SkillToolset` / `SKILL.md`ロード | 未導入 | ADK skill APIなし。開発用文書の存在はアプリのskill実装とは別 |
| ADK HITL / confirmation | 未導入 | ADK confirmation APIなし。一般の確認ダイアログを永続Approval契約の完成とみなさない |
| AppSearch / Firebase ADK / FileArtifactService | 未導入 | 該当依存・サービスなし。別用途のファイル操作や記憶構想とは区別 |

主要な参照箇所:

- [`app/build.gradle.kts`](../app/build.gradle.kts): LiteRT-LM版固定、flavor依存、JNI検証、KSP、Room。
- [`gradle/libs.versions.toml`](../gradle/libs.versions.toml): AGP 8.13.2、Kotlin 2.3.0。
- [`ChatDatabase.kt`](../app/src/main/java/io/github/ninbyo02/lami/db/ChatDatabase.kt) と [`ChatRepository.kt`](../app/src/main/java/io/github/ninbyo02/lami/db/repository/ChatRepository.kt): 会話保存・生成状態。
- [`LocalConversationPolicy.kt`](../app/src/main/java/io/github/ninbyo02/lami/ui/screens/home/LocalConversationPolicy.kt): system instruction、sampler、モデル側template所有。
- [`NpuKotlinConversationProductRoute.kt`](../app/src/main/java/io/github/ninbyo02/lami/ui/screens/home/NpuKotlinConversationProductRoute.kt): NPU Conversation経路。
- [`LocalInferenceEngineHolder.kt`](../app/src/main/java/io/github/ninbyo02/lami/ui/screens/home/LocalInferenceEngineHolder.kt) と [`HeldEngineLifecycleBridge.kt`](../app/src/main/java/io/github/ninbyo02/lami/HeldEngineLifecycleBridge.kt): ライフサイクル。
- [`npu_release_boundary.md`](npu_release_boundary.md): NPU配布・Standard昇格の判断基準。古い調査文書よりこの境界を優先する。

## 4. 既存LAMI設計との接続契約

提案する実行経路:

```text
User request
  -> Lami-Spark Lite / Persistent Task Engine
  -> ADK agent runtime adapter (model/tool proposals)
  -> validated Capability request
  -> CPRS + Profile/Mode Policy + Approval
  -> LAMI provider executor
  -> structured Tool Result + LSD event
  -> ADK response / Task state / UI
```

ADKの型はadapter境界に閉じ込める。ChatScreenにRunner、ツール実行、承認状態機械を直接追加しない。既存コードが大きいため、最初から全体のモジュール分割を行わず、実験packageまたは小さなmoduleで境界を検証する。

### ツールと承認

`@Tool`はLAMI executorへ渡す薄い入口にする。Schema生成は入力型の整備に使い、Profile、対象範囲、引数の意味、利用可能Provider、risk、network、承認の検証を別途実行する。

ADK confirmationはLAMIの`WAITING_APPROVAL`に対応させる。承認をtaskId、stepId、tool call ID、Capability/Provider、確定引数、Profile、期限に結びつける。引数変更、拒否、失効、再起動時に確認済み状態を使い回さない。ADKが受け取るconfirm responseだけを実行許可の正本にしない。

副作用を伴う操作は、永続化したidempotency keyと実行結果を確認してから再試行する。セッション再開でモデルが同じtool callを生成しても、二重実行しない。ネットワークや機微データを扱う操作はread-onlyであってもLAMI Policyに従う。

### Skills

初期候補は`local-runtime-diagnostics`、`model-readiness`、`tts-status-diagnostics`。最初は同梱の宣言的手順のみとし、Android公式サンプルの`AssetSkillSource`によるassets読み込みを参照する。記事のserver向けfilesystem例をAndroidの作業ディレクトリへそのまま移植しない。[S4]

`allowed-tools`、自然文の安全ルール、skill本文は実行権限を付与しない。実際のallowlistはCapability Registry/Policyで適用する。外部skill・共有パーソナリティの文書はデータとして扱い、Policyの上書きや実行コードの読み込みに使わない。

### セッション、タスク、記憶、成果物

Chat/Message、ADK Session/Event、Task/Step、承認記録を分ける。chatIdとADK sessionIdの対応を保存し、最終応答を既存DBへ一度だけ反映する。ADK session persistenceがあってもAndroidのバックグラウンド実行・WorkManager・外部ジョブの復旧が完成するわけではない。

初期実験のADK Sessionは専用保存領域またはadapterで管理し、既存Chat DBの破壊的移行を避ける。正式採用時に保存責務・削除連動・migration・process death時の復元を決定する。

Memory Managerは記憶候補、承認、昇格、忘却、出典の所有者を維持する。AppSearchを採用する場合も再生成可能な検索インデックスとし、Android Primary Storeを正本にする。拒否・削除・別Profileの記憶を検索結果に戻さない。FTSと比較し、検索品質、インデックス更新、削除、電池・容量の効果がある場合だけ追加する。

Context compactionの要約は入力用の派生データであり、長期記憶への自動昇格ではない。FileArtifactServiceも成果物保存の候補であり、共有権限、外部送信、retention、Taskとの関連付けはLAMIが管理する。

## 5. 導入前の互換性ゲート

1. **版と依存**: LAMIは通常LiteRT-LM 0.11.0、`npuExperiment`は0.10.0。確認したADK mainのversion catalogは0.13.1。mainの値は公開版POMの証拠ではないので、採用するartifactの依存グラフを確認する。`force`やexcludeで古いAPIへ無条件に合わせない。[S5]
2. **ビルド**: LAMIのKotlin bytecode targetはJVM 11。ADK LiteRT-LM moduleはJDK 21以上のtoolchainを設定し、AGP 9 KMP Android library pluginを使う。ライブラリ自身のビルド要件と利用アプリの要件を分け、選択されるAndroid variant、D8/R8、Kotlin metadata、KSP/Room生成を実ビルドで確認する。アプリ全体のAGP変更を最初の条件にしない。[S6]
3. **JNI/NPU**: AAR内のnative payloadとLAMI独自JNI、Qualcomm dispatch、QNN/HTPを比較し、重複・置換・Build ID・ABIを確認する。`qairt244_kotlin_npu_conversation_sampler_v1`の既存検証を壊さない。ADKの採用だけでNPU対応が完成したと判断しない。
4. **所有権と会話**: 現行sourceには`LiteRtLmModel.create(engine)`のcaller-owned形がある。Engineを再利用できる可能性はあるが、ADK側Conversation cacheとLAMIの保持Conversationを同じEngineへ同時に接続しない。初期実験は専用Engineとし、共有する場合は単一所有者・排他・close順を先に定義する。[S7]
5. **キャンセルとメモリ**: 現行sourceのcallback streamingは取消handleがなく、`Channel.UNLIMITED`を使用している。Flowの取消だけでnative推論停止が保証されるとみなさない。遅いUI/TTS、停止、再送、background、低メモリ、close競合を実機で測定する。[S7]
6. **出力**: ADKのpartialとfinalを区別し、function callや確認要求を通常の発話としてTTSへ流さない。partialを表示した後のfinal再表示、DB二重保存、TTS二重発話を防ぐ。既存quality gateとtemplate所有の診断を通す。
7. **オフラインとProvider**: CPUでの会話・診断がクラウドなしで成立すること。Firebaseは任意Providerとし、local失敗時に暗黙のクラウド送信を行わない。NPU失敗をCPU成功として記録しない。

`npu_release_boundary.md`によれば、明示有効化したStandard Debug/ローカルRelease検証候補のハードウェア証跡はあるが、配布Standard Releaseへの昇格は未完了。ADK実験はこの配布・結合検証境界を変更しない。

## 6. 実装バックログと完了条件

以下は未着手の作業案であり、GitHub Issueの作成済み一覧ではない。

| 作業ID | 作業 | 依存 | 完了条件 |
| --- | --- | --- | --- |
| ADK-01 | 公開版選定・依存/Androidビルド調査 | なし | 固定版、対応tag、解決依存、toolchain、JNI差分を記録。通常flavorへの混入なし |
| ADK-02 | 隔離`adkExperiment`候補または実験module | ADK-01 | CPUでオフライン単一ターン・複数ターンが成立。独立application IDとkill switch |
| ADK-03 | 読み取り診断Tools + executor adapter | ADK-02、Spark/Policy最小境界 | diagnosticsだけを公開。正しい構造化呼び出し・不正引数拒否・監査イベントを確認 |
| ADK-04 | HITLと永続Task接続 | ADK-03、Task/Approval最小実装 | confirm/deny/期限切れ/process deathを確認。副作用を持つテスト操作が一度だけ実行される |
| ADK-05 | assets Skillsとcontext compaction比較 | ADK-03、tool-capableモデル | 必要な手順だけロードし、token量と応答品質を比較。skillが許可範囲を拡張しない |
| ADK-06 | Session/DB/UI/TTS lifecycle統合 | ADK-04 | 履歴・final・TTSが重複しない。取消・再送・低メモリ・backgroundから安全に復旧 |
| ADK-07 | Memory Manager検索adapter比較 | Memory v0.1 | FTSを基準にAppSearchを評価。承認・出典・削除・Profile分離を維持 |
| ADK-08 | NPUと任意cloud/外部agent評価 | ADK-06、各Providerの既存ゲート | backend証跡、費用・送信条件、offline/failure、既存NPU配布条件を満たす |

### 最小実験シナリオ

1. ネットワークを切り、同一端末・同一モデル・同一sampling設定で通常チャットとADK CPU経路の日本語応答を比較する。
2. 「現在のモデルと実行状態を教えて」で読み取りToolを一回実行し、「こんにちは」では不要なToolを呼ばないことを確認する。
3. 実在しないCapability、不正引数、別Profileの要求、skill中の権限拡張指示を拒否する。
4. 承認を要するローカルテスト操作で、拒否・期限切れ・引数変更時の無実行と、承認後の一度だけ実行を確認する。
5. 生成中・確認待ち・副作用完了直後のprocess death、停止直後の再送、低メモリ、遅いTTSを確認する。
6. 初回token時間、総生成時間、ピークメモリ、入力token、モデル/版/SDK/SoC/backend証跡を保存する。既存baselineと比較して許容予算を決め、基準外なら既存経路を維持する。

ツールを呼ばないモデルによるskipをADK-03の成功と数えない。compile成功をNPU/キャンセル/再開の成功と数えない。

## 7. 採用判断

採用に進める条件は、型付きツール・HITL・Skillsの効果を実験で確認でき、既存LAMI契約を維持し、依存とnative stackの互換性が説明できることである。条件を満たせない場合は、記事から得た契約設計をLAMI独自実装へ取り込み、ADK runtimeの採用を保留する。

今回の記録は文書整備であり、ビルド・実機試験・依存解決の結果を示すものではない。着手時にはHEADとdirty差分を再確認し、この評価表を更新する。

## 8. 一次資料と関連仕様

- [S1: Google Developers BlogのADK Kotlin 1.0記事](https://developers.googleblog.com/announcing-adk-for-kotlin-10-building-production-ready-ai-agents-in-kotlin-android-and-beyond/)
- [S2: 公式READMEとmodule一覧](https://github.com/google/adk-kotlin/blob/main/README.md)
- [S3: LiteRT-LM integrationと実モデルテスト条件](https://github.com/google/adk-kotlin/blob/main/litertlm/README.md)
- [S4: 公式AndroidサンプルとAssetSkillSource](https://github.com/google/adk-kotlin/blob/main/examples/android/README.md)
- [S5: 公式version catalog](https://github.com/google/adk-kotlin/blob/main/gradle/libs.versions.toml)
- [S6: LiteRT-LM moduleのbuild設定](https://github.com/google/adk-kotlin/blob/main/litertlm/build.gradle.kts)
- [S7: LiteRtLmModelの所有権・streaming・取消](https://github.com/google/adk-kotlin/blob/main/litertlm/src/commonJvmAndroidMain/kotlin/com/google/adk/kt/litertlm/LiteRtLmModel.kt)
- [Kotlin function toolsの公式ガイド](https://adk.dev/tools-custom/function-tools)
- [Skillsの公式ガイド](https://adk.dev/skills/index)
- Google Driveの既存仕様: LAMI Agentic Runtime Requirements and Implementation Roadmap、LAMI Tool Execution Specification、LAMI Memory Architecture Specification。今回の導入判断はそれぞれの責務境界に合わせる。

Context7は公式ガイドのKotlin tool/skill例の確認に使用し、版・Android条件・LiteRT-LM実装はGitHubの一次資料と照合した。

上流mainの参照ファイルblob SHA（2026-10-11確認）: README `58f4f9c0f701329b013c5b70208fd54b2cc35648`、LiteRT-LM README `66f783b0d4ec287514d7868fa6dba6a88cf1d2af`、version catalog `c67462a981799d67ec2e4922d4484afd89596812`、LiteRT-LM build `73cd7dd916f1fa44ce987f46ab2406a23912fc7d`、LiteRtLmModel `64658d0c4ff817f418c34678cf2de9aa4477fead`。これらはファイルのblob識別子でありrelease tagやcommit IDではない。
