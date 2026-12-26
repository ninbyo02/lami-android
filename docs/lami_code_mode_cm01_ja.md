# LAMI Code Mode — CM-01（試験実装）

設計の正本は SAD §17 と関連設計文書。既存の Task/Step、ポリシー、承認・永続化機構を唯一の実行経路とし、独立したエージェントコアを追加しない。

## 現段階
- DebugビルドのTask Centerに試験用入口を設置。Release/Store Modeでは入口を公開しない。
- 既存の端末内TypeScriptコンパイラを再利用するが、Code Mode専用のオリジンでコンパイルし、JavaScriptは生成・実行しない。
- 入力は最大4096文字。型検査とASTの許可リストによって次の宣言形式だけを受理する。

```typescript
export default plan([lami.runtimeStatus()]);
```

- 許可される操作は端末診断のみ（1〜3ステップ）。Kotlin側が操作IDを再検証し、既存の不変TaskPlanを生成する。入力・効果・承認条件は既存能力定義とポリシーから決定し、コンパイラ出力は権限を指定できない。
- プレビュー後にユーザーがTask作成を明示する。コードや任意のJavaScriptを永続化・実行しない。
- ネットワーク、ファイル、外部MCP、カレンダー、ロボット、家電、書き込み等への拡張は行わない。

## 後続段階
CM-02でDeveloper Mode専用の隔離実行基盤、能力別ゲート、リソース上限および中断・監査モデルを別途実証する。Master Coderの生成・静的解析、LayaからPrimary Sparkへの提案、Architecture Guardianによる独立検証、CPRS/LTESとの統合はそれらの安全契約の成立後に段階的に実装する。TypeScriptの型安全性だけで実行権限を保証しない。

## 検証
`node --test scripts/tests/test_code_mode_compiler.cjs` は同梱コンパイラで許可形状・拒否形状・Spaces回帰を検証する。Android JVMテストは既存Taskへの変換とポリシー維持を検証する。実機WebViewの統合検証は別途必要。
