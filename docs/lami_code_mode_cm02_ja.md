# LAMI Code Mode — CM-02 / CM-03接続契約 / CM-04先行能力

CM-01の制約付きプランを維持し、Debug版限定のCM-02を追加する。設計正本はSAD §17。**汎用TypeScript/JavaScriptランタイムはまだ提供しない。** 最初の隔離実行は、既存コンパイラで型検査した有限の純粋計算を命令列に落とす方式とする。依存ライブラリを追加しない。

## 実装経路

1. Task Centerで明示的にCode Modeを開く。CM-01とCM-02を選択できる。
2. 手入力またはローカル定型提案でTypeScriptを用意。提案時は実行せず、ソースを編集できる。
3. 専用オリジンのローカルコンパイラが型検査と構文許可リストを適用し、JavaScriptを生成せず命令列に変換する。
4. Kotlin独立ガードが命令・スタック・整数範囲・出力数を検証。期待結果の純粋計算と隔離Serviceの結果が一致した場合だけレビュー生成。
5. Debug Manifestの非公開・isolatedProcess Serviceを毎回新規インスタンスとしてbindする。隔離UIDを双方で検証し、INTERNETを明示拒否。IPCはnonce・有限命令列・能力IDだけ。外部API、ファイル、端末情報、LLM、コールバック、ネットワーク、任意のJSはない。
6. 5秒以内に結果がなければ失敗、キャンセル/失敗/成功時にunbind。1並列。最大4096文字、96命令、16スタック、整数0〜1024、出力1〜3 Step、命令16文字以下。専用命令しか解釈しないため無限ループや任意メモリ確保がない。独立OSプロセス全体のRSS上限・完全な汎用JS隔離保証はまだない。
7. ユーザーに全Stepを表示し、明示Task作成後、既存TaskRuntime/TaskPolicy/TaskRunnerへ移譲。既存の承認・永続化・監査を維持。ソース指紋を既存TaskPlan digestへバインドする（ソース自体はDBに保存しない）。

```typescript
const count: number = 1 + 1;
export default plan([
  ...repeat(count, lami.runtimeStatus()),
  lami.confirmedNoop()
]);
```

整数リテラル、const（最大4つ、immutable）、括弧、+ - *、repeat、planと2つの許可操作だけ受理。負の数・上限超過・型検査無効化・import・動的呼出し・関数・ループ・任意のプロパティ・外部MCPは禁止。計算値が上限を超える場合、実行を拒否する。CM-01では従来どおり読み取り専用端末診断だけ。

## CM-03以降の境界
- `CodeModeSourceGenerator` は将来のMaster Coderからのソース提案を受け取る契約であり、TaskPlanや権限を受け取らない。現段階はローカル定型入力のみで、Laya・Primary Spark・Master Coder・Architecture Guardianの本番AI呼出しは未接続。独立したKotlinガードを先行実装した。
- `local.demo.confirmed-noop` は既存の承認必須・副作用なしの模擬操作をCM-02の許可リストに追加（CM-04先行検証）。カレンダー、MCP、Game API、スマートホーム、任意ファイル/通信は未開放。
- 実機で隔離UID・IPC結果・取消し/タイムアウト・サービス消滅・承認の検証後に次能力を個別審査する。Store向けReleaseには入口とService登録を設けない。汎用JSが必要ならAndroidX JavaScriptSandbox等を別の脅威モデル・依存性監査・実機検証の対象とし、制約を緩めるfallbackは作らない。

## テスト
同梱TypeScriptコンパイラのNodeテスト、Kotlin命令/権限/ソース指紋検証、実APKのManifest検証をLocal CIに含める。Android instrumentation `CodeModeIsolationInstrumentedTest` は実際のコンパイラと隔離サービス接続を検証するため追加したが、実機/エミュレータ実行は別途必要。
