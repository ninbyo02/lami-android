# Laya 意図理解・音声認識誤変換補正（LIR）

2026-12-25。SAD §18 の Laya AUTO、Spark Specification、Agentic Runtime Roadmap、LTES、Memory Architecture と整合する拡張。Core Four は変更しない。Laya は Spark 配下の意図解決・分類を支援する技術であり、独立した Core や実行権限の所有者ではない。

## 責務と契約

確定したユーザー入力（テキスト、ASR final）→ Laya Intent Resolver → Primary Spark / 既存ルーティング → 型付き Capability/Provider 解決（CPRS）→ Policy / Approval → LTES / LWI / 既存 executor → 結果・Task/LSD。推論先の選択（AUTO）とは別の判断。未確定 ASR、TTS、画面内文字、Tool Result、過去会話・モデル出力を新しい操作指示として扱わない。否定、引用、疑問、仮定、複数操作、日時、数量、対象不明を削除・推測して命令に修復しない。

LIR-01 の提案は original、canonical、registered target id/name/category/revision、rule ID を持つ。確信度は数値化・校正していないため、既知規則への完全一致という根拠だけを利用する。提案は許可ではなく、Unknown / NeedsTarget は送信しない。既存の直接操作・予定照会・過去会話に対する回帰を避け、修復した家電依頼は現在の登録済みの型付き操作だけに接続する。未知ボタンや未登録機器へは生成LLM・別Providerで自動フォールバックしない。既存の通常会話として扱う入力は変更しない。

## LIR-01 実装範囲

- Android 純 Kotlin の LayaIntentResolver：全文一致の限定辞書、明示された対象名/カテゴリ、語の表記正規化、単一対象・revision・IDの検査。既存の照明「全頭→全灯」、エアコン「風量台→大」の限定補正は維持。新規例「照明を転倒して」→点灯、「書斎照明のスイッチを切って」→消灯、「テレビの電源を入れといて」→ON。単なる「ライト」はスマホLEDと混同するため新規補正の汎用別名にしない。
- RemoteControlConversationPolicy（チャットとライブで共有）で修復候補を取得し、検証済みの照明ボタンまたはテレビ電源方向と対象が一致する場合だけ Operation にする。原文は会話履歴および再検証に保持。Laya の家電分類が有効な場合は canonical を使った既存 DEVICE_ACTION ゲートを維持（OFF/OBSERVE の意味を変更しない）。未対応・複数候補・添付・未検証信号では修復ルートから送信しない。
- InlineRemoteControlConversation の現行カタログ、権限、前景、取消、送信前再検証を維持。テレビは原文から補正を再計算して型付き引数と照合し、電源トグルの状態確認・明示承認は維持する。照明も既存の原文からの再計算と信号意味検証を通る。送信受付を物理的な状態確認と同一視しない。
- 今週の読み取り専用予定の全文一致（「今週の予程を確認して」「今週の予定を各人して」「今週のスケジュールをチェックして」）を既存 CalendarReadIntent → CalendarReadTask / TaskRuntime へ接続。原文はTaskの作成元・履歴に保持し、確定した日付範囲/タイムゾーン、権限待ち、再開、結果永続化、既存ライブ経路を変えない。DB migration や新しい Task executor は不要。
- 既存の NPU 五分類の学習・量子化・ABI、ASRモデル/認識エンジン、音声の送信先、AUTO 許可、Code Mode サンドボックスを変更しない。#3044 のスマホLED、#3045 の AUTO / Code Mode、SESAME 認証、PC/家電その他の Capability への展開は別段階であり、本PRでの統合済みとは扱わない。

## 次段階

LIR-02: ASR adapter の final/N-best と信頼度（利用可能な場合のみ）、対象/操作ごとの対立候補を比較する。辞書・ユーザー提供の読み方/別名は Memory Manager による明示確認、Profile分離、出典、削除/忘却、版付きで管理。未知や衝突は質問する。文脈の代名詞は対象の確定・有効期限・会話所有者を検証し、無条件で前ターンの操作を継承しない。
LIR-03: 小型ローカルLLM/NPUによる候補抽出、校正済み確信度、意図・対象・操作・値・否定の独立検証。低リスクと高リスクの別閾値、解錠・削除・外部送信等は補正のみで実行せず再確認/認証。モデル出力は未信頼提案。サーバー推論は既存AUTOの個別許可/送信確認を維持し、失敗時の無断クラウド送信/課金を禁止する。
LIR-04: Capability registry と Intent Proposal の共通型、Task/Step/Approval/Attempt/LSDの相関、必要な場合のみTask化。Code Modeは承認済み Capability を扱う実行adapter、Master Coderは開発専用。スマホLED、SESAME、PC起動等は個別の対象・リスク・前景・認証・結果確認を含むadapter評価後に接続。iOS と Android の共通 domain 型に分離し、推論/ASR/OS adapter差し替えを可能にする。

## 受入条件と評価

誤変換・言い換えごとに原文/期待対象ID/操作/結果を固定した日本語評価セットを作る。否定、同音異義、引用、質問、複数対象、未登録、期限/取消、権限OFF、古いrevision、不正提案を含む。評価指標は intent exact match、slot exact match、実操作成功率、誤実行率（危険操作は0件をリリース条件）、確認率、ASR誤り種別、p50/p95遅延・電力・オフライン率。疑義は「未解決」として計上し、成功に含めない。ルールのみ、現行Laya、ローカルLLM支援を同一fixtureで比較する。実際の誤変換は利用者同意・匿名化の上で収集し、認証情報・生音声の恒久保存を前提にしない。
LIR-01 ホストテストは完全一致と拒否、通常/ライブ経路、未検証/曖昧登録、模擬送信権限・catalog変更・テレビ確認、予定Taskの型/期間/原文を検証する。CI結果は対象PRに記録する。音声認識実測、NPU分類精度、実家電・スマホLED動作、電力・応答速度および全Capabilityへの展開は別の受入ゲート。

## LIR-02〜06 詳細設計と段階ゲート（2026-12-25）

| 段階 | 実装・受入 | 残りのゲート |
|---|---|---|
| LIR-02 ASR evidence | Android端末内 SpeechRecognizer に最大3候補を要求。確定した1発話、または単一commit済みsegmentの候補のみを比較。原順位・提供されたconfidenceは発話内メモリに限定し、数値で許可しない。照明/TV等の完全な単一操作候補で対象・方向・否定等の不一致を検出したら言い直し。第2候補を自動採用しない。短い異表記「電気を転倒して」「テレビをつけといて」は登録済み単一対象と検証済み操作のみに接続。 | sherpa/HAASのN-best有無・複数segmentの完全発話候補、実音声コーパスでの認識/確認率、端末の認識器互換性。 |
| LIR-03 local review/model | 既存NPU分類器（OFF/OBSERVE/LIGHTINGのモードを維持）にcanonicalを渡す前と実行直前にrawから型付き操作を再生成し、対象ID、revision、操作引数、catalog、canonicalを照合。不一致はモデルにも実行にも渡さない。モデルのDEVICE_ACTIONは実行承認でない。小型LLMの限定候補レビューを既存NPU推論アービタ下に追加（下記）。モデル出力は固定候補IDまたはNONE。候補提示だけで操作しない。 | 追加対象・slot抽出・confidence校正・実NPU精度/速度測定は未実施。 |
| LIR-04 Capability integration | typed appliance再照合、read-only calendar/runtime-statusを既存TaskCapabilityのみにmap。TaskPolicy/Approval、foreground、cancel、Attempt、revision、idempotency、ローカル履歴除外を維持。 | LIR-04aで#3044 LED差分を統合し、PC Wake-on-LAN と SESAME の型付きadapterを接続（下記）。AUTO/Code Mode #3045、ロボット/MCP、複数PC・汎用Capability catalog、Task/Stepの物理操作対応、実機検証は別ゲート。外部/有償フォールバックなし。 |
| LIR-05 personalization | LIR-05a/b/c/eの初期slice: Memory Manager Lite所有の暗号化Personal Memory、明示承認されたPC別名・確定音声の完全一致訂正（PC/LED）、一覧・再確認/編集・忘却、チャット/ライブの無送信レビュー。DB-02/03のStore portを維持した会話候補/忘却dialog、通常chatの観測済みLED文脈の無送信レビューを追加。 | 下記参照。現行は単一local Profile。自発的候補抽出、複数Profile、SESAME/家電、ライブ/汎用文脈、長期経験、実行に用いるalias、実音声・実機精度評価は別ゲート。 |
| LIR-06 compound/context | 「今週の予定とLAMIの推論状態を確認して」及び逆順、それから/次にで連結した二つの明示read節に対応。既存の2個のread-only TaskCapabilityで順序を保持し、日付/zone・rawを固定。既存TaskRuntimeがない経路（deferred liveを含む）は未実行の旨を返し、片方だけ実行しない。混合結果もカレンダーのlocal-only履歴型でモデル履歴から除外。 | LED省略のno-send候補以外の文脈・物理複合操作は、同一chat/session/profile、独立した実状態観測、対象revision、有効期限、取消、候補衝突の検証を導入してから。条件分岐・並列・高リスク・不可逆操作は全Stepの検証と既存Approvalを経由。 |

境界: ASR候補は認識器固有の出力で、Layaの認識結果を承認・状態確認に転用しない。partial/複数segmentの候補は束ねない。既存認識器が候補を提供しない場合は従来の単一文字列経路を維持。候補の比較は現在範囲の完全な発話形に限定し、一般的なASR誤りや全Capabilityの意味判定を保証しない。Android/将来iOSのASR adapterは同じ evidence 契約で、OS権限とは独立。LIR-06のTaskPlanはカレンダー1件＋runtime-status1件のみ、順序と原文の一致を独立検証、書込み混在を拒否する。calendar結果は単独/混合ともCT/モデル履歴に渡さない。新規DB migration、別Taskランナー、独立Coreは作らない。

目標値（未測定）: 登録済み操作のintent/target exact match 99%以上、誤変換fixture 95%以上、ルール判定 p95 50ms以下、ローカル候補推論 p95 1s以下（負荷/機種別に測定）、危険な無承認実行0件。確認率・誤拒否・ASR候補なし率も分母を明示し、低確信度を強制実行して成功率を上げない。評価fixtureには同音・異表現・同名/類似対象、否定、引用、数値、日付、複合、異profile、権限解除、古いrevision、操作途中取消、再開、二重送信を含める。ホストCIと実機/エミュレータの受入は別。前段の実機停止/承認条件を遵守する。


## LIR-03a ローカルLLMによる曖昧表現の候補レビュー（試験実装）

- 既存の決定的なルート・LIR-01・LIR-02を優先。照明またはテレビの明示された単一登録対象について、未知の操作表現として従来は送信なしの Reply になる短い発話だけをレビュー対象にする。否定、引用、質問、予約、数値、複合、未登録、曖昧な対象、添付、既存の許可/信号エラーは対象外。ON/OFF双方の検証済み型付き候補が揃わなければ推論しない。
- RemoteControlConversationPolicy が current raw / catalog id→revision / 候補 C1・C2 の機器ID、revision、actionId、canonical を凍結。LayaBoundedIntentReview は原文をデータとしてローカルモデルに渡し、C1/C2/NONE のみ受理（任意のテキスト・JSON・tool call を拒否）。これはモデルによる方向推定であり、対象名補正、自由slot抽出や状態判定ではない。モデル出力を会話命令・Task/Step・ツール引数へ昇格させない。
- InlineRemoteControlConversation（通常チャットとライブの共通処理）が、送信不能な読み取り専用catalog・既存RemoteControlChatModelLease・前景/chat所有者・取消・既存メッセージ永続化を利用。推論前・lease取得後・推論後に元の指示と現在catalogから候補を再構築し完全一致比較。モデル異常、8秒の協調的timeout、登録変更、候補なしでは従来のno-send replyに戻す。ネイティブ処理の実際の終了時間を8秒と保証せず、finishSession/lease解放まで次の処理を待たせる。通常会話・クラウドモデル・操作agent/承認・Taskランナーへのフォールバックを設けない。
- 無送信の確認質問はアプリが固定文言で生成。単なる「はい」はこのレビューの承認にならない。機器名と操作の両方を含む新しい明示指示を再入力させ、既存policy、型付きexecutor、認証/許可、revision、TVトグル確認に改めて通す。確率や「確信度」は未校正なので表示しない。
- 実行環境は既存のSM8750デバッグ試験専用。独立した明示opt-inファイル（アプリ内部 files/laya/intent-review-mode の内容 on）と、既存のローカル Gemma 4 E2B SM8750 litertlm を必要とする。既定OFF、通常推論先やLaya LIGHTING/OBSERVE設定の変更・無断モデルDL・外部通信なし。一般設定UI、iOS/他SoC/CPU・GPU対応、実機遅延と実音声での精度評価は次段階。
- ホスト検証は登録済み候補、未知/危険入力、ライブの同一ルート、出力検証、未設定・推論失敗・catalog変更・途中取消、有効回答でも送信0件、明示再入力から従来経路のみ送信、通常モデル未使用とcleanupを確認する。実機・ASR・NPUの実測をCI合格と同一視しない。


## LIR-04a 共通デバイス連携の初期実装（2026-12-25）

- Primary Spark配下の LayaDeviceCapability / LayaDeviceTarget / LayaDeviceProposal / LayaDeviceGate は、有限のCapability ID、Provider、DeviceKind、Risk、元の確定入力、登録ID・revisionを結び付ける。候補は許可でもTool Requestでもない。実行adapterは独立して引数、現在の登録、前景・会話所有権、認証、確認、結果を検証する。型はAndroid非依存、OS/通信adapterはAndroid側。全CPRSや永続Task実行基盤の置き換えではない。Task化は複数Step、再開等の必要性と既存TaskPolicy/Approval/Attemptへの安全な接続が実装された場合に限る。日常の単発操作は既存の会話結果記録を使う。
- ID: device.phone.led.on/off (android.camera.torch, LOCAL_REVERSIBLE)、device.pc.wake (local.wol, NETWORK_WAKE)、device.sesame.status (sesame.existing, READ_ONLY)、device.sesame.lock/unlock (sesame.existing, PHYSICAL_SECURITY)。汎用direct gateからSESAMEは除外する。状態変更・通信の自動再送・別Providerへのfallbackはしない。
- スマホLED: PR #3044の実装を#3047へ統合。Android背面フラッシュの明示的な単一操作だけを既存Laya LIGHTING試験分類 + 現在の原文・方向・foreground検証後にCameraManagerへ渡す。未登録家電とスマホの曖昧な「ライト」は別扱い。実行許可・権限・カメラの状態は従来どおり。既定OFFのモデル実験条件を維持する。
- PC: サーバー設定内「PC起動（Wake-on-LAN）」で表示名、有線LAN MACを1台だけ明示登録し許可、変更・解除可能。推論用サーバー登録とは別。原文に現在のPC起動指示（PC/パソコン＋起動、起こす、立ち上げる、電源を入れる等）が完全一致する場合のみ、固定Capabilityが対象revisionに結びつく。MACは登録から取得し、モデル/任意のURL/入力されたIPを使わない。設定revision・全登録値・取消・前景を再照合し、現在の非VPN Wi-FiネットワークにbindしたUDPで固定ブロードキャスト宛てport 9に1個のmagic packetのみ送る。登録なし・変更・モバイル回線・VPN・失敗はno-send/不確定として通知、再送なし。PCが起動したかは未確認。WAN・電源OFF/再起動・複数台・リモート状態確認は未実装。PC側のBIOS/NIC設定等が必要。自動起動のためにOSやWi-Fi設定を変更しない。
- SESAME: 既存の安全な文法、登録名、会話内期限付き確認・検証済み候補からのみstatus/lock/unlockの共通型を作る。未登録・対象違いは操作画面へ渡さない。既存dialog/Controllerへregistration・raw/capability/target/revisionを渡し、実際の読み取り・prepare直前のconfig照合、pendingの操作方向、既存認証（unlock）・施錠の既存明示許可・実結果確認を保持する。設定画面OPENは物理操作ではない。曖昧な鍵の言語解析モデルはLIR-03aと共通の明示opt-inローカルモデルに限定し、利用不可なら既存確認質問。通常のサーバーLLMに暗黙に送らない。既存SESAME API通信はユーザー登録された連携として維持、資格情報はモデルへ渡さない。
- 確定音声の候補検査はLEDの英語/日本語及びPC起動の同義形を比較、対象/方向の衝突で再発話を要求。チャット/ライブでLEDとPCのbusy・foreground・履歴結果の経路を共有し、鍵は既存のdialogと受領・取消・再開管理を維持。実行確認済み結果と未確認送信を混同しない。生音声・登録MAC・SESAME資格情報はモデルへ送らない。
- 受入: ホストCIで明示完全一致と否定・引用・複合・時刻・対象違いの拒否、登録変更/解除/古いrevision/別操作/取消、ASR候補衝突、WOLパケットのバイト列/単一送信・未確認結果、SESAME認証迂回禁止と既存回帰を検証。実ネットワーク送信・スマホLED・解錠・実NPU/ASR評価は別途承認済みの実機ゲートで行う。#3044は差分統合済みだがPRのmerge/closeは別操作、#3045は未統合。

- 別機器の単発指示が受理されたら、先行するSESAMEの会話確認待ちを破棄する。後続の「はい」が古い鍵の操作に結び付くことを防ぐ。

## LIR-05 個人適応・NFD・Memory Manager Lite（2026-12-25）

### 責務とNurture-First Development（NFD）整合
正式名称は LAMI-NFD (LAMI Nurture-First Development)。Constitution の Grow Together / Adaptive Intelligence / Human-Centered Control / Local First / User-Governed Self Evolution を維持する。会話原文/ASR候補はWorking Memoryであり、事実・許可ではない。ユーザーが明示的に設定画面で作成した短い記憶候補を、別画面の確認・承認によりPersonal/Growing/APPROVED/ACTIVE/OBSERVED、USER_DIRECT + USER_CONFIRMATION として保存する。状態軸は独立、Crystallized Project Knowledge、Safety Memory、権限、モデル重みを変更しない。個人の呼称をGoogle Drive SSOTへ転記しない。明示承認された記憶と機器登録・操作承認は別。モデル・ASR・過去履歴・Tool Resultから自動保存/自動昇格しない。将来の候補抽出はWorking候補→レビュー→本人承認→採用/拒否とし、外部レビュー必須にせず、Project Memoryへの反映のみNFDの設計レビュー/SSOTを通す。

### 実装段階
- LIR-05a: PCの登録revisionに束縛した短い別名（例：メイン機）を登録・完全一致の現在の単一起動指示として検出。一般語・既存カテゴリ・否定/引用/複合・曖昧指示は記憶に結び付けない。既存の直接コマンドが優先。呼称から直接Wake-on-LANを送信しない。固定確認応答は「PCを起動して」の明示再入力を求め、bare yesでは何も実行しない。
- LIR-05b: 明示的に登録・承認した確定音声の誤変換全文のみ、PC起動/スマホLED点灯・消灯の固定候補としてレビュー。文字入力には補正を適用しない。明示操作の方向、対象登録、保留操作、ASR既存競合確認は維持。学習が実行指示・raw原文を書き換えない。候補提案のみ、実際の認識器学習、ASR N-best再順位付け、音声録音・自動採集は未実装。
- LIR-05c: 現行コードにはRoom Chat/Message、LiveConversationMemory、Task/Step/Approvalはあるが汎用Memory ManagerのRecord/Approval/FTS/Replica実装はない。Memory Manager Liteの最初の専用サブタイプとして Android Primary Store にSQLite v1（lami-memory-v1.db、最大64件、AES-GCM Android Keystoreの独立鍵）を作る。Layaは読み取り候補を要求するだけ。Chat DB migration、Task/Stepの変更、SharedPreferencesへの並行記憶、FTS/embedding/Replica、エクスポートなし。OSバックアップ既存全除外。ID、local profile、種類、正規化表現、固定targetId（enum）、registration revision、created/expiry、version、source/evidence/stateを暗号化し、平文はランダムrecord IDのみ。起動時・変更時に読込、暗号化失敗/復号不能は無効化。90日で失効、時計逆行を拒否。現在のTaskPolicy同様、単一ローカルprofileのみ。通信サーバープロファイルは本人profileではない。汎用Profile切替、汎用Store/FTS/同期・削除伝播の完成を主張しない。Android KeyStore実機検証は別ゲート。
- LIR-05d: 代名詞・省略は現段階では実行/記憶化しない。後続実装では実際の成功を独立に確認した結果・同一chat/session/profile、対象revision、短いTTL、否定/訂正、取消、曖昧性を有効条件とする。Wake-on-LANは起動未確認のため対象状態として使えない。SESAMEの既存確認を他機器の記憶から再利用しない。
- LIR-05e: サーバー設定内の「Laya 個人記憶」で作成→確認→承認、一覧/出典（本人確認）/期限、編集（旧レコードを正確に照合して置換）、忘却（削除、検索から即時除外）。同じ種類/表現の衝突は明示編集まで拒否、異なる候補の衝突はno-send。失効や登録解除・revision変更では候補を実行せず再確認を案内。履歴の記憶レビューは原表現を保存せず両側local-only marker、既存モデル履歴投影から除外。ライブも会話記憶に追加しない。個人記憶の削除は既存機器登録を消さない。復号不能時も、この単一local Profileの専用サブタイプ全件を明示確認のうえ忘却できる（会話・機器登録・他の記憶は対象外）。SQLite secure_deleteを利用するがフラッシュ上の完全消去までは保証しない。同期/バックアップにコピーしない。
- LIR-05f: ホストfixtureで完全一致、否定/引用/複合、voice/typed境界、別scope、期限・時計逆行・revision変更、衝突、承認・置換・忘却・再読込、暗号化/不正鍵拒否、モデル履歴排除を検証。実音声のintent exact match、誤実行率、確認率、p50/p95、電力は同意済み評価で測定する将来の受入であり、host CIで証明しない。誤実行0件を安全ゲートとし、確認候補を実操作成功に算入しない。

### 次のゲート
現段階はユーザー承認された個人記憶をLocal-firstで再利用する初期slice。自然な会話中の候補抽出・確認UI、正式な複数Profile/一般Memory Record及びNFD昇格契約、登録済み機器の安全なalias実行、SESAME/家電の権限を維持した拡張、実結果による文脈参照を順次検証。生音声、認証情報、MACアドレス、秘密、任意のTool Request、モデル出力をMemory Recordへ格納しない。実機インストール・操作は別承認。

### LIR-05 / DB-01〜08: Primary Store・検索・Embedding の交換可能化（2026-12-25）

設計判断は Memory Architecture §12, §15–16、Constitution の Cross-Spec Responsibility、NFD（正式名称 LAMI Nurture-First Development）、Agentic Runtime Roadmap Phase 2 / LIR-05 / ADK-07 に従う。Android Local Store が唯一の runtime Primary Store、Memory Manager が候補生成・承認・Commit・昇格・忘却・検索を所有する。Google Drive は設計のSSOTであり個人記憶の保存先ではない。Spark/Laya は必要な記憶候補を要求するだけ、Drive は埋め込み等の Compute Result を返すだけ、LWI は観測・Capability を担当する。Task/Step/Approval/Attempt、CPRS、LSD、認証、原文・登録revisionの再照合は不変。DB/Embedding/検索スコアは許可・根拠・成功観測ではない。

**現状の監査 (DB-01):** Room Chat/Message/FTS・Task DB はそれぞれの所有者のまま。LiveConversationMemory は会話内のWorking Memory。LIR-05専用の暗号化SQLite v1は既に Memory Manager Lite の単一local Profile専用Primary Storeであり、Roomへ移設・コピーしない。64件・90日・明示承認・AES-GCM/Keystore・バックアップ除外・secure_delete・ローカル履歴排除・完全一致no-sendを維持。このサブタイプの内容は検索用ベクトル・FTS・外部転送・Replica・モデル入力に展開しない。汎用Memory v0.1/FTS5、複数Profileは未実装。

**分離する契約:**
- MemoryStore<Record> は上限付き専用サブタイプの正本port。完全snapshotの読み取りと原子的置換のみ。単一所有者、型/件数/ID/同種表現/Scope/期限の構造検証は保存方式と独立。期限切れRecordは忘却用に読み出せても利用不可。DBロックやKeystore、JSON、Android APIをadapter内に閉じ込める。大規模Record CRUD/transaction/revision/CASはMemory v0.1に合わせて別契約とし、全件置換を流用しない。
- AndroidMemoryManager は既存Android SQLite adapterを選ぶcomposition root（単一manager）。MemoryManagerLite本体からAndroid依存を分離。DB名、schema、暗号鍵alias、AAD、payload version、旧データ復号、復号不能時の明示全件忘却は変更しない。古い/不正scope・重複snapshotはfail-closed、勝手な修復や新規保存先へのfallbackを禁止する。
- VectorIndex/FullTextIndex/Graph は正本から再生成可能な派生index。Record ID + 内容revision + Profile/domain・embedding spaceで分離。結果は候補参照のみで、Primary Storeを再読込し最新revision、approval、lifecycle、source、sensitivity、scope、expiryを再検証してからContext Assemblyへ渡す。削除・訂正・拒否・失効・Profile切替は古いindex/キャッシュに残っても返さない。なお Safety/承認や明示的なexact keyを類似度で落とさない。
- LocalMemoryEmbeddingProvider はモデルID/重みrevision/tokenize・pooling・preprocess revision/次元を識別し、別space混在を拒否。正規化cosineを初期比較契約に固定し、backendの距離・近似scoreは共通尺度への変換または正本候補の再採点で比較。異model更新時は別generation再構築、外部推論への暗黙fallbackなし。embeddingは機微情報を含む派生データとして扱い、承認・用途・削除・アクセス制御を原本同等にする。
- 既存完全一致検索は必須で不変。汎用Memory v0.1のFTS5を先行し、量/品質/遅延によりAppSearch・sqlite-vec・HNSW（USearch/ObjectBox/kromus等）を比較。第三者SDK導入は依存/ライセンス/ABI/容量/電力/削除・再構築・offline・Android/iOSの検証後のみ。ObjectBox等は検索adapter候補で、Android Primary Storeを外部サービスへ移さない。SIMD/部分選択は測定後に内部最適化。
- 設定からのDB変更は将来の明示的な管理操作。原本adapter交換にはスキーマ/キー/版/承認・出典・削除済み情報の移行、件数と内容照合、移行時write排他またはrevision付き差分、原子的なactive generation切替と旧DBの隔離が必要。失敗時は旧正本を維持。移行後の旧DBへのrollbackで新規更新や忘却が復活しない設計、削除済みデータをバックアップから復元しない扱い、暗号鍵・削除伝播・中断復旧をテストする。派生indexは移行せず再構築できる。復号不能の個人記憶を無断でエクスポートしない。実際のデータ移行/バックアップ/削除・設定UIは未実装。

| 段階 | 初期実装・受入ゲート |
|---|---|
| DB-01 | 既存所有者・SSOT・NFD監査、上記非変更境界と段階を記録。 |
| DB-02 | 上限付き型付きStore portとadapter非依存のsnapshot検証。異Profile、壊れた/重複snapshotで無効化、明示忘却を維持。 |
| DB-03 | 既存SQLite/Keystore adapterとAndroid composition rootを分離。旧schema/鍵/暗号payload互換、置換失敗時の原本維持、host再open/forget検証。Room Chat/Taskは変更なし。 |
| DB-04 | Kotlinのmodel spaceとLocalMemoryEmbeddingProvider/MemoryVectorIndex契約、メモリ内exact cosine reference（合成fixture限定）。次元・NaN/Infinity・zero norm・異model/pipeline/scope・重複・tie・置換・clearを検証。実モデル・個人記憶/既存実行への接続なし。 |
| DB-05 | 未実装: Memory v0.1の承認済み一般Record/FTS5と安全な候補再照合を先に完成させ、AppSearch・sqlite-vecを同一分割fixtureで比較（recall@k、順位同点、Profile/削除・訂正・source、p50/p95、RAM/ディスク/電池、オフライン）。 |
| DB-06 | 未実装: HNSW/部分選択/SIMDをDB-05の基準に比較して、効果が確認されたbackendのみ採用。 |
| DB-07 | 未実装: 実DB交換・暗号化移行・復旧・バックアップ/削除伝播の障害注入、同時書込み/プロセス死・古いindex候補の拒否、明示承認UI。 |
| DB-08 | 未実装: Kotlin Multiplatform/iOSのadapter互換性（Android依存typeをportに持ち込まない。現状はAndroid/JVMの同一module内分離でありKMP target化ではない）。 |

CIと実測は別: DB-02/03/04のhostテストは合成データのみ、新規ライブラリ/モデルをDLせず、現行のTask・チャット・認証/受入経路を維持する。実機・性能および本番index統合は別ゲート。CI結果は該当head/PR test mergeで記録する。設計上の候補を実装済みと表示しない。

## LIR-05b/c/d/e/f 拡張・LIR-06 次期slice（DB-01〜04との整合、2026-12-25）

### 記憶の所有・承認・忘却
- DB-01〜04のMemoryStore/IntentMemoryStore、AndroidMemoryManagerの単一所有者と旧schema/暗号/バックアップ除外を継承。追加DB、永続会話context、FTS・VectorIndexへの個人記憶の投影は行わない。DB-05以降の一般Record/検索・移行は別ゲート。NFDのHuman-Centered Control / Grow Together / User-Governed Self Evolutionに従い、モデル出力・観測を本人の記憶承認として扱わない。Layaは提案、Memory Managerは候補の型検査・承認・永続化・削除。Task/Step/Approval、機器登録・権限と分離する。
- LIR-05b/c/e追加slice: 「メイン機」をPCの別名として覚えて、音声の「誤認識全文」を「固定canonical指示」として覚えて、「メイン機」の個人記憶を忘れて、の有限の明示管理文を完全一致で候補抽出。無関係な会話、推論結果、純粋なASR誤認識から自動候補を作らない。候補の式・対象・revision、profile、上限/重複をMemory Managerで確認、既存承認済みレコードを暗黙上書きしない。同一表現が複数種にあれば忘却も拒否し設定で特定する。訂正/再確認/期限更新は既存設定の編集を維持。
- チャット入力欄で専用確認dialogに正規化表現・固定対象・保存/忘却の意味を表示し、明示ボタンを要求。「はい」や音声だけでCommitしない。前景、現在chat・単一local profile、同じ依頼token、60秒、有効な登録revisionをCommit前に再検査。忘却は現在のRecordと完全一致を再検査。取消・バックグラウンド・切替・期限切れ・重複・復号失敗では保存/削除しない。ライブは専用dialogへ自動遷移せず設定/チャット入力を案内する。確認候補・管理依頼・文脈レビューの履歴は両側local-only markerと固定文、原表現を永続履歴/モデル/ライブ記憶に入れない。保存/忘却の表示は実際のManager結果に従う。

### LIR-05d / LIR-06 文脈の最小安全ゲート
- 直前の操作を「成功した」とする根拠はツール返答文やモデル推測ではない。既存LEDの明示入力・Laya分類・Capability/foreground gateを変更せず、通常チャットのLED dispatch成功後にAndroid CameraManager TorchCallbackで現在のOS報告状態（同じcamera ID）を別途観測。750ms以内の最初の一致だけを採用。不一致・unavailable・timeout・取消では記憶なし。callbackは必ず解除、再操作なし。OS状態観測は物理発光や操作の因果を保証しない。PC WOLの送信は起動観測ではなく対象文脈に使わない。SESAME・他の家電、ライブ会話からの結果はこのsliceの対象外。
- Memory Manager側のbounded Working Contextは単一local profile・同一通常chat・直後の1ターン・観測時刻から30秒（履歴保存遅延で延長しない）・同じrevision・所有tokenに限定し、画面/ライブ切替、前景離脱、他の送信/中断、clock逆行で消える。一時観測は独立したPersonal MemoryとしてCommitしない。既存LiveConversationMemoryへ混入させない。通常チャットの「それ/さっきのを消して/つけて/点灯して/消灯して」の短い肯定指示は、最新結果がある場合も固定no-send確認のみ。対象不明でも再指示を要求し、明示機器名・操作の新規入力を既存gateに通す。省略指示は保存済みの音声訂正より優先し、古い個人記憶から文脈を推定しない。モデルへの曖昧操作fallback、暗黙再送、bearer approval、学習済みaliasからの直接操作は禁止。
- LIR-06 read-only slice拡張: 従来の「AとBを確認して」に加え、「今週の予定を確認して、それからLAMIの推論状態を確認して」および逆順（それから/次に、確認して/チェックして）の全体一致のみ。TaskPlanが既存TaskCapabilityを同順で再検証し、日付/zone固定、既存TaskPolicy/Approval/Attemptを保持。LIR-02の確定ASR候補は二readの順序付きsignatureを比較し、順序/片側のみ/追加操作等の不一致は再発話を要求する。両read対象を含む不支持形（否定、引用、追加操作、日付等）は片方だけ実行せずno-send。一般の複文分割・任意のwrite/条件/並列・複数デバイスの物理操作への拡張は行わない。
- LIR-05f/06ホスト受入: 合成fixtureで候補抽出と未承認0 write、誤方向/登録なし/異profile、明示忘却・古いsnapshot拒否、OS観測の不一致/未確認/取消、直後の1turn/TTL/異chat/古いtoken、誤変換・否定・引用・複合拒否、両方向TaskPlanと片側のみの誤起動防止。実機ASR/Keystore/TorchCallbackの精度・遅延・電力、複数Profile、汎用Memory Manager/DB-05〜08、会話からの自発候補抽出、実結果の長期学習・自律操作は未完。NFDの昇格は別途本人確認と根拠・訂正/忘却契約を設計し、実測と安全評価の合格後に進める。

## DB-05a〜e 一般記憶の縦断・派生検索（2026-12-25）
Memory Architecture / Memory v0.1 / Constitution / LAMI-NFD を上位仕様とし、Phase 1→2→3 の順序を維持する。DB-01〜04の型付きportを継承。LIR-05の個人意図記憶（別名、確定音声訂正、短命Working観測）は検索対象外。LIR-06のTaskPlan、Capability/CPRS、Policy/Approval/Attempt、原文/revision・認証・OS観測・no-sendの各gateには一般記憶を入力しない。記憶は許可・操作・実行結果でもない。

### DB-05a 初期Record / Primary Store / lifecycle
- 単一Android local Profile の本人入力の一般メモだけを扱う。最大128件、title 1〜80文字、content 1〜900文字、UUID、schema v1、単調増加する内容revision、created、confirmed、90日validity、Personal/Growing/APPROVED/OBSERVED、USER_DIRECT/USER_CONFIRMATION、PERSONAL（外部送信禁止）、ACTIVE/ARCHIVED。期限切れ・clock逆行・ARCHIVEDは管理画面で閲覧/忘却可能だが検索不可。編集・再確認には同じID/正本revisionと明示承認、確認時刻を更新してACTIVEへ戻す。保管はrevisionを増やし、検索から除外、忘却は物理レコード削除（フラッシュ完全消去の保証なし）。未承認の候補は画面内にのみ保持し保存しない。自動抽出/保存/昇格、拒否内容の保存、Project/Safety、複数Profile、正式な汎用Memory v0.1の全フィールドや任意のsource/evidenceは未実装。一般記憶の入力は本人判断で秘密・認証・機微情報を登録しない旨を明示するが、明示的な資格情報代入・代表的トークン形状は拒否するが、自由文を完全に秘密検知できるとは主張しない。モデル・外部Provider・履歴・バックアップへ送らない。
- AndroidMemoryManagerの同じ単一MemoryManagerLiteが所有。追加されるGeneralMemoryStoreはCRUD/atomic compareAndSet/read/forgetAll（単一local Profile専用）、旧IntentMemoryStoreの全件snapshot置換とは別。Android SQLite adapter lami-general-memory-v1.db、ID以外はAES-GCM暗号化（別鍵alias・AAD）、secure_delete、既存OSバックアップ/端末移行全除外を継承。row IDと暗号payload IDを照合、構造検証、復号不正/容量超過は無効化。CASはトランザクションで現Record全体を比較。復号不能でも明示的な当該subtype全件忘却を提供。既存intentのDB名/schema/key/AAD/payloadは変更しない。Chat/Task変更なし。原本adapter選択はcomposition rootのみ。DB-07が満たされるまで実データの移行/切替なし。

### DB-05b 日本語文字検索
- GeneralMemorySearchIndexはRecord snapshot→ID/revisionの派生候補port、NFKC + Locale.ROOT小文字化したtitle/contentのliteral substringを基準とする（形態素/意味検索、BM25順位、同義語辞書ではない）。SQLite FTS5 trigramをRAM-only DBに都度作成/破棄する実験adapter、3コードポイント未満・FTS/tokenizer 非対応/エラーは純Kotlin exactへ戻す。永続平文索引や検索語ログなし。候補は現在の正本を再読込し、scope/approved fixed axes/ACTIVE/validity/ID/revision/実際の部分一致を検証する。不一致/誤った候補は返さない。メモリindexのfalse-negativeもexact基準との照合で補う。検索結果は設定画面のみでContext Assemblyなし。現在の小規模・都度構築では速度向上を保証しない。CI内で候補境界・已削除/更新・scope・日本語/短語/引用の照合を行う。FTS5実機availabilityと性能は別ゲート。

### DB-05c 管理UI
- サーバー設定の「一般記憶（Memory Manager・試験版）」から明示登録→内容確認→承認、一覧・手動文字検索・出典（本人確認）/有効状態・編集/再確認・保管・一件/全件忘却。検索時は現在の正本のみ、更新時は検索結果をクリアして再読込。LIR-05個人記憶の設定/履歴local-onlyは別のまま。自由文を操作命令として解釈しない。実機画面・Keystore・ストレージ検証は別gate。

### DB-05d/e 以後の受入と順序（未実装）
- DB-05d: 本番の正本を動かさず、同一合成/利用者承認済み非機微Corpusで exact と FTS5、AppSearch、sqlite-vec（候補adapter）の条件別比較。FTS5の実機有効可否、1/2文字/表記差/日本語のrecall、削除・改版・再起動・検索中の忘却、p50/p95初回/連続、RAM/ディスク/消費電力、ライセンス/ABI/依存、offline・暗号化/バックアップ除外を測る。AppSearchは端末内でも平文やOS転送を許容できない場合不採用。索引は候補のみ、削除/失効/訂正/異scopeの漏出0。依存追加は比較と設計レビュー後。
- DB-05e: Gemma等の明示配布済みembedding modelをLocalMemoryEmbeddingProviderに接続する前に、実モデル/重み・tokenizer/pooling/preprocess/version/次元/量子化/端末制約・モデルライセンスを確定。DB-04 exact cosineと日本語のrecall@k/precision@k・latency/電池、テキスト転送なし、用途同意、索引の再構築/削除・失効の再照合を評価。LIR-05固有意図記憶・Safety/SECRET は対象外、外部APIへの暗黙fallback禁止。モデルの取得・実行・embedding保存・Context Assemblyは未実装。
- DB-06: DB-05d/eで正確性の基準確立後、HNSWのef/M等とexact/部分選択/SIMDを同じCorpusで比較。上限、品質、削除反映、RAM・電力・起動再構築を測り、速度/recallの改善が確認できたbackendだけ採用。vectorized quicksortは順位選択がボトルネックなら検討、全件sortを初期解としない。
- DB-07: adapter間データ移行/rollback/原子切替、鍵ローテーション、断電・同時更新/忘却・バックアップ復元・削除伝播に対する障害注入。正本の複製は最小、移行前の明示承認・試行検証・旧世代の隔離と削除を設計。DB-08: KMP/iOS Keychain/Core Data/SQLite等をadapter候補として比較、独立のプラットフォーム検証。汎用Memory全仕様とユーザー承認の昇格契約は段階的に拡張。

DB-05d予備比較: Python標準sqlite3 3.55.0、合成128/1024/4096件・各30検索、事前正規化済み短文をクラウドhostで比較（Android・暗号化/正本再読込・電力・モデル処理なし）。128件のp50はexact 0.009ms、FTS5構築込み0.786ms、FTS5再利用0.017ms、全条件でliteral結果一致。1024/4096件もこの合成条件ではexactが最小p50だった。測定は限定的で別端末・Corpusへ一般化しない。従って128件の現行Personal sliceはExactGeneralMemoryIndexを既定の設定検索に選択し、AndroidGeneralMemoryFtsは比較検証専用adapterとする。FTS5 tokenizer availabilityは独立して検査可能なrawFtsSearchを用意（null=非対応、空結果とは区別）。再現用のhost-only harness: scripts/benchmark_general_memory_search.py（外部依存・ユーザー記憶なし）。AppSearch/sqlite-vecとの実機比較やindexキャッシュ・ベクトル化は引き続き未実装。

## DB-05d〜DB-08 交換可能な検索・モデル・正本・プラットフォームの検証縦断（2026-12-25）
本節は先行DB-05a〜cの128件Personal初期sliceを対象とする。Memory v0.1 §11のPERSONAL、外部送信不可、USER_DIRECT/USER_CONFIRMATION、APPROVED/ACTIVE/validity、暗号化正本、明示承認・訂正・忘却、NFD Local First / Human-Centered Control / User-Governed Self Evolutionは不変。LIR-05の意図記憶と短命観測は索引・embedding対象外、LIR-06のTask/Step/Approval/Attempt・Laya/CPRS/LWIの操作・実結果判定は変更しない。記憶候補は許可・操作・観測の根拠ではない。本番構成は従来の暗号化SQLite + ExactGeneralMemoryIndex（文字検索）のまま。

### DB-05d 実backend試験
- Android標準AppSearchManagerの端末内システム索引は、アプリ独自暗号化正本と同じ秘匿・削除境界を未証明。AndroidTestのAppSearchSyntheticComparisonTestのみで、テストAPKの独立context・ランダムDB・synthetic namespace・明示system UI非表示・TTL・finally schema削除、128件日本語部分一致とのoverlap/latency・削除検証。本文が平文索引になり得るので、実記憶・本番依存・アプリ設定へ未接続。端末実行未実施、合成fixtureのみ。
- sqlite-vec 0.1.9を隔離host wheelで実測（MIT/Apache-2.0、pre-v1、ABI/Android SQLite extension loader/同梱ライセンス/電力/永続索引暗号化未評価）。scripts/benchmark_memory_vector_backends.pyは任意のインストール済みsqlite-vecをRAM-only SQLiteへload、すぐextension loadingを無効化。1024件/128次元/20query/k=10、Python exact cosineとのID・距離照合、忘却相当delete。v0.1.9 p50 0.1573ms vs Python exact 4.8386ms、recall@10=1.0、最大cosine距離誤差1.38e-7、削除後候補なし。Python vs Cは実装言語差を含みAndroid/Kotlinとの速度比較ではない。実機ベンチは未実施、プラットフォーム採用をまだ判定しない。
- 参考: https://developer.android.com/reference/android/app/appsearch/AppSearchManager ; https://github.com/asg017/sqlite-vec ; https://github.com/asg017/sqlite-vec/issues/71

### DB-05e 実EmbeddingGemma予備評価とLocalMemoryEmbeddingProvider接続
- モデルID/weights digest/pipeline revision/次元を独立させる。DB-04のLocalMemoryEmbeddingProviderにdocument/query roleを追加し、GemmaRetrievalEmbeddingProviderはVerifiedDeviceEmbeddingRuntime（in-process、ネットワークなし、SHA256照合）に明示的なtitle/text・retrieval query roleを渡す。768次元を厳密検証、有限norm、同spaceのみ、役割不明のembedを拒否する。必要な装着前ゲート: モデル配布・ライセンス・SHA256検証、tokenizer/ pooling/quantization/制限・runtime revision、実機SDK試験。現行LiteRT-LM 0.10/0.11のAARにはEmbedding engineがないため、既存NPU/CPU/GPU pinを維持し、Android実装のruntimeを未登録とする。
- MemoryManagerLite.searchGeneralSemanticは明示scope/有効条件、本人承認済み現snapshot、最大30候補、承認・scope・revision・期限・同一snapshotを推論前後に再検証。推論中に編集/忘却/期限/承認が変わればfail closed。長時間推論でCRUD lockを保持せず、派生indexはメモリ内に都度生成・finally clearし、新たな永続索引、外部送信、Context Assembly・自動実行は行わない。本番composition rootではsemanticLookup=null、UIから起動しない。
- 開発PC、独立loopback Ollama 0.34.0 CPUのみ、EmbeddingGemma 300m QAT Q8_0 338MB（manifest digest e84a7acc23943b7a589852cf6da122f0b925631b7884f297a001303dff54ffe6）、role prompt v1、768次元。12件の合成日本語文書/意味質問、Top-1=12/12、Recall@3=12/12、document batch 982.69ms（初回含む）、p50 query 24.53ms/p95 32.17ms。合成小規模で一般性能・Android性能を保証しない。既存Ollama model libraryには入れず一時ディレクトリのdaemonを停止。モデルをアプリに同梱/DLしない、個人メモをPCへ送らない。参考 https://huggingface.co/google/embeddinggemma-300m ; https://ollama.com/library/embeddinggemma/tags ; https://github.com/google-ai-edge/LiteRT-LM/issues/2419

### DB-06 探索・順位選択
- commonMainのexactTopKは最大kのheapに限定しO(n log k)、cosine・ID tie-breakを従来full sortと一致させる。TopKMemoryVectorIndexはreplace/clear/scope/space/revision検証を継承。ExperimentalHnswMemoryVectorIndexは複数層の近傍graph試作、決定seed/M/efSearch、上層greedy・下層best-firstの近似検索、構築は既存候補のexact nearest/pruning（最適化済みHNSWライブラリとは異なる）。256件/32次元の合成recall@10とexact一致検査、replace/clear/異scopeをhost test。品質・構築時間/peak RAM/p95/電力と出典/忘却の再照合を実機で確認してから採用。SIMD/ベクトル化quicksort・native依存の導入は現時点で行わず、ボトルネック計測に基づく別gate。production searchは変更しない。

### DB-07 正本世代切替・移行
- GeneralMemoryMigrationTarget(stage)、GeneralMemoryGenerationRegistry(typed state/atomic CAS)、GeneralMemoryGenerationFactory(open既存のみ/create新規/destroy)、GeneralMemoryGenerationRouterの別契約。単一Memory Manager所有・同一local Profile・fresh previewと明示approval/取消、revision/lifecycleを含む全record一致、ロック中stage→照合→原本再照合→catalog CASの不可逆active pointer切替。単調next、pending/retired journal、再起動時pendingのみ破棄/retiredのみ破棄、current activeからのfallback/巻戻し禁止。旧DBの破棄失敗時cleanup-required/fail closed。覚え直しや忘却後の旧snapshotによるcutoverを拒否。壊れたcatalog/欠落active DBは失敗、空DBへ無断fallbackしない。SQLite catalog別ファイル、candidate encrypted SQLite DB別世代、Android Keystore別alias/AADと鍵破棄候補。tests: stage failure/altered copy/stale preview/retired cleanup failure/CAS直後例外/reopen/忘却・欠落catalog/activeを合成fixtureで検証。これらは同一単一process・専有ownerの契約。multi-process/OS kill/断電/backup rollback・実機Keystore/physical erase・実際の別primary backend・承認UIは未受入、本番AndroidMemoryManagerはrouterを登録しない。実ユーザー記憶の移行・鍵削除・DB切替を実行しない。

### DB-08 Kotlin Multiplatform
- memory-core/src/commonMainへGeneralMemoryRecord/Draft/Lifecycle、EmbeddingSpace/Embedding/Scope/Ref/Entry/Hit/ProviderとexactTopKを移し、Android既存buildのsourceSetから同一ファイルをコンパイル（別定義禁止）。独立KMP build (Kotlin 2.3.20) のJVM test、macOSでiOS arm64/simulator arm64 target、commonTest。Android NFKC/UUID/Keystore/SQLite/同期処理はadapter側。iOSはKeychain/SQLite等の端末内Primary Store、同等の保護・バックアップ除外・明示承認/forget・同じcanonical schema/space/revision契約を独立検証し、iOSアプリ/real target build・UI・DB migration・Keystore同等性はMac環境で未実施。KMP化はAndroidアプリ全体の移植を意味しない。
