# Gradle依存関係の棚卸し（#2975）

調査開始時点の `future` は `a53b2d3be`（2026-12-23）。
ルートGradleプロジェクトの全6モジュールについて、実際に解決した依存グラフをレビューした。

## 調査範囲

| 対象 | 調査した構成 |
| --- | ---: |
| app（11 Debug flavorとStandard Release、compile/runtime、JVM・Androidテスト、KSP、GenieX取得） | 106 |
| geniex-engine（Debug/Release、テスト、GenieX取得） | 11 |
| geniex-bridge、infrared、remo-test、denken-keyboard（各10） | 40 |
| 合計 | 157 |

各構成のGradle `dependencies` と、直接要求された版または異なる版の要求があるモジュールの
`dependencyInsight` により、版の選択理由と要求元を確認した。前後とも未解決0件。
同一構成の同一モジュールに複数の選択版はなく、各compile/runtimeの共通モジュールはすべて同じ版だった。
アプリ12 variantのcompile/runtimeで解決されたLiteRT-LM・MediaPipe GenAI・Qualcommの版と構成は既存のネイティブ契約と一致した。

通常CIの非NPU設定を対象とした棚卸しで、追加のQAIRT SDKや独自AARは従来のnative variant/実パッケージ検証で扱う。
独立したGradleプロジェクト（例: `diagnostics/voice-learning-smoke`）はルートGradleのCI対象外。

## 修正内容

| 項目 | 調査結果と対応 |
| --- | --- |
| OkHttp | appとinfraredは4.9.3を宣言していたが、appはCoilの4.12.0を採用（Retrofitから3.14.9も要求）。全47対象classpathsの直接要求を解決版4.12.0に揃え、infraredおよびremo-testでも同じ版を使用する。appとinfraredが直接利用するOkioはappで解決済みの3.8.0に統一した。 |
| コルーチン | appの試験は1.9.0を宣言していたが、geniex-bridgeの1.10.2および同BOMにより24構成で1.10.2を解決。カタログの1.10.2に統一。 |
| Robolectric/Conscrypt | OkHttp 4.12.0はJVMのTLS platformを初回にキャッシュする。Robolectric 4.12.2のConscrypt有効・無効が同じテストワーカーで混在するとSunJSSEのtrust managerをConscryptへ渡して失敗することを、同じ実解決JARで再現した。全アプリJVMテストの既定をSunJSSEに統一し、既存のローカルTLS接続試験を同じプロバイダで実行する。設定の適用範囲はJVM試験。 |
| Room | 2.7.1のroom-ktx AARのclasses.jarは実クラス0件。2.7.0からAPIを含むroom-runtimeを直接宣言し、空のroom-ktxを削除。Roomプラグイン、ランタイム、コンパイラを同じ版の参照にする。 |
| Lifecycle、Activity | lifecycle-runtime-ktx 2.8.7とactivity-ktx 1.10.1のAARも実クラス0件。明示したbaseモジュールへ置換。GenieXのActivity本体の版1.10.1を保持し、未使用となる旧Lifecycle/SavedStateのKTXも依存グラフから除去した。 |
| remo-test | JVMテストのソースが存在しないため、同スコープのJUnitとorg.jsonを削除。infraredのJVMテスト用org.jsonおよびAndroidの計装テスト依存は保持。LAMI対象のmaintenance instrumentationではLifecycleとコルーチンのクラスが先にロードされるため、コルーチンをLAMI本体と同じ1.10.2に揃えた。 |
| GenieX | appの加工用AARとgeniex-engineのSDK・取得用AARは同じ座標の0.10.0。版をカタログで共有し、取得専用構成の非推移・AAR指定と既存加工処理を保持。 |
| LiteRT-LM/QNN | Standard Releaseにdebug用とrelease用の同じLiteRT-LM座標が重複していたため、Standard Debug/Releaseを別の依存スコープにした。QNN Mavenのランタイム・delegateは実際に必要な実験flavorだけで宣言し、推移依存による混入防止のexcludeは保持。 |
| バージョン管理 | 共通の固定Maven座標・版を `gradle/libs.versions.toml` に置き、バージョンを各モジュールのKotlin DSLで重ねて指定する箇所を解消。variantのBuildConfig・JNI契約と対応するLiteRT-LMの実験別ピン、ローカル/生成AAR、project依存は、それぞれ構成と一緒に宣言する。 |

KTXの移行は [Android KTXの移行表](https://developer.android.com/kotlin/ktx) と
[Room 2.7.0 リリースノート](https://developer.android.com/jetpack/androidx/releases/room#2.7.0) に基づく。

appの修正前後の157構成のモジュール比較では、アプリ本体の12 variantで空のroom-ktxが
消えた以外は選択されたMavenモジュールおよび版が一致した。別APKのinfrared/remo-testの
OkHttp/Okioとremo-testの計装コルーチンの変更は上記のとおり。

## 維持する依存と選択理由

| 依存 | 主な使用箇所・維持理由 |
| --- | --- |
| Shizuku api/provider | `SvaShellConnection` のアクセス許可処理と `app/src/main/AndroidManifest.xml` のShizukuProvider。providerはマニフェストからロードされる。 |
| CameraX core/camera2/lifecycle/view | `ChatLiveCameraDialog`、`GroupPhotoCamera`。camera2のAARにはCameraXのDEFAULT_CONFIG_PROVIDERメタデータがあり、カメラ本体の実装を提供する。 |
| ML Kit 顔検出・日本語OCR、MediaPipe vision/audio/genai | `GroupPhotoVision`、`JapaneseImageTextReader`、`LamiKokoroMediaPipeSession`、`AcceleratorProbeReflectionHelpers`。GenAIには反射による呼び出しもある。 |
| LiteRT-LM、Qualcomm、加工済みGenieX、Sherpa、ExecuTorch | 端末推論、音声認識、TTS、GPU/NPU実験のJava/Kotlin・JNI・AAR経路。既存variant別ネイティブ検証を併用する。 |
| Kuromoji | `JapaneseMorphology`、`LamiKokoroJapaneseFrontend`、日本語の形態素解析。 |
| Compose Markdown、CommonMarkと両GFM拡張 | `ChatBubble` と `LatexMarkdown` の異なる描画・パーサー経路。 |
| Room、DataStore、Retrofit/converter-gson、OkHttp、Okio、Gson | DB・設定・API・JSON、`Server`、`ChatRepository`、infrared等で利用。 |
| Google Auth/Tasks、MSAL、Jsoup、SnakeYAML、ZXing、JSch | `GoogleSpaceAuthorization`、`MicrosoftMailAuthorization`、`WebSearchPageClient`、`AgentSkillParser`、`ServerSetupDialogs`、`SshTunnels`。 |
| Compose、Navigation、Lifecycle、Activity、Core KTX | UI、遷移、ライフサイクル・ViewModel。Gson、Camera Core、Composeのruntime/foundation/animation、Activity、Lifecycle、コルーチン、Google Tasksなどアプリが直接利用するAPIは既に解決されていた版で直接宣言を追加。 |
| AndroidX Test、Espresso、Compose UI Test、Robolectric、JUnit、coroutines-test | 対象のJVM/計装テスト、計装runner、テスト用マニフェスト・ツール。instrumentationのCompose BOMはテストAPK自身の解決にも必要。 |

Compose BOM 2024.04.01の下で、Navigation Compose 2.8.6が要求するUI・Runtime・Foundation・Animationは
1.7.2、Material3は1.2.1、Material Iconsは1.6.6を選択する。既に検証されたUIの組合せを維持し、
BOM制約からの版選択を棚卸しの記録に含めた。別APKのGenieXはActivity 1.10.1、LAMIは1.10.0を保持する。
KSPのコンパイラ処理系はアプリのランタイムと別の解決構成を使用する。

## 継続検証

- `gradle/dependency-audit.json` は全classpathsのレビュー済みの直接宣言、選択モジュール、異なる版の要求と選択結果を記録する。通常の推移依存やBOMによる版選択も対象に含める。
- `:reportDependencyAudit` は要求元、選択理由と実際の構成別グラフをJSONで保存する。
  `:verifyDependencyAudit` は未解決、直接指定からの版の変更、compile/runtimeの版不一致、削除・追加・版選択の差分を検出する。共通HTTPクライアントとLAMIを対象とする計装テストのLifecycle・コルーチンの版一致も確認する。
- `:verifyDependencyClasses` は6モジュールに存在する全34個のAGP重複クラス検証（アプリと計装APK）を実行する。
- Local CIのintegration/promotionと手動Android CIで上記およびinfraredのHTTPクライアントのJVM試験を実行する。
  既存の12 variantのネイティブ解決・JNI/パッケージ、Debug/Releaseテスト・Lint・APK/AAB検証も継続する。
- 通常の版更新時のレビュー手順は [ローカル開発・昇格手順](../update_sh_local_workflow.md#依存グラフの棚卸し) を参照する。
