const sourcePath = "/space.ts";
const options = {
  target: ts.ScriptTarget.ES2022,
  module: ts.ModuleKind.ESNext,
  moduleDetection: ts.ModuleDetectionKind.Force,
  moduleResolution: ts.ModuleResolutionKind.Bundler,
  lib: ["lib.es2022.d.ts", "lib.dom.d.ts", "lib.dom.iterable.d.ts"],
  types: [],
  strict: true,
  skipLibCheck: true,
  noEmitOnError: true,
  noUncheckedSideEffectImports: true,
};

// CM-01 accepts a finite declarative subset, not arbitrary executable TypeScript.
const codeModeTypesPath = "/code-mode.d.ts";
const codeModeTypes = "declare const lami: { runtimeStatus(): 'local.runtime.status' }; declare function plan(steps: readonly 'local.runtime.status'[]): unknown;";
const isNamed = (node, name) => ts.isIdentifier(node) && node.text === name;
function codeModePlan(file) {
  const invalid = () => { throw new Error("許可された形式は export default plan([lami.runtimeStatus(), ...]); のみです（1〜3ステップ）。"); };
  if (file.statements.length !== 1) invalid();
  const statement = file.statements[0];
  if (!ts.isExportAssignment(statement) || statement.isExportEquals) invalid();
  const call = statement.expression;
  if (!ts.isCallExpression(call) || call.questionDotToken || call.typeArguments ||
      !isNamed(call.expression, "plan") || call.arguments.length !== 1) invalid();
  const array = call.arguments[0];
  if (!ts.isArrayLiteralExpression(array) || array.elements.length < 1 || array.elements.length > 3) invalid();
  return array.elements.map(step => {
    if (!ts.isCallExpression(step) || step.questionDotToken || step.typeArguments || step.arguments.length !== 0) invalid();
    const member = step.expression;
    if (!ts.isPropertyAccessExpression(member) || member.questionDotToken ||
        !isNamed(member.expression, "lami") || !isNamed(member.name, "runtimeStatus")) invalid();
    return "local.runtime.status";
  });
}

self.onmessage = async ({ data: { source, libraries, mode = "space" } }) => {
  try {
    if (mode !== "space" && mode !== "code-mode") throw new Error("不明なコンパイルモードです。");
    if (mode === "code-mode" && (typeof source !== "string" || source.length > 4096)) {
      throw new Error("Code Modeのソースは4096文字以内にしてください。");
    }
    const files = JSON.parse(await libraries.text());
    if (mode === "code-mode") files[codeModeTypesPath] = codeModeTypes;
    files[sourcePath] = source;
    let javaScript;
    const host = {
      getSourceFile(name, languageVersion) {
        if (typeof files[name] !== "string") return undefined;
        return ts.createSourceFile(name, files[name], languageVersion);
      },
      getDefaultLibFileName: () => "/lib.es2022.full.d.ts",
      getDefaultLibLocation: () => "/",
      getCurrentDirectory: () => "/",
      getCanonicalFileName: name => name,
      useCaseSensitiveFileNames: () => true,
      getNewLine: () => "\n",
      readFile: name => files[name],
      fileExists: name => typeof files[name] === "string",
      directoryExists: name => name === "/",
      getDirectories: () => [],
      writeFile(name, text) {
        if (name.endsWith(".js")) javaScript = text;
      },
    };
    const codeMode = mode === "code-mode";
    const program = ts.createProgram(
      codeMode ? [sourcePath, codeModeTypesPath] : [sourcePath],
      codeMode ? { ...options, lib: ["lib.es2022.d.ts"], noEmit: true } : options,
      host,
    );
    let diagnostics;
    if (codeMode) {
      diagnostics = ts.getPreEmitDiagnostics(program);
      if (!diagnostics.some(item => item.category === ts.DiagnosticCategory.Error)) {
        self.postMessage({ capabilityIds: codeModePlan(program.getSourceFile(sourcePath)) });
        return;
      }
    } else {
      const emitted = program.emit();
      if (!emitted.emitSkipped && javaScript) {
        self.postMessage({ javaScript });
        return;
      }
      diagnostics = emitted.diagnostics;
    }
    const errors = diagnostics
      .filter(item => item.category === ts.DiagnosticCategory.Error)
      .slice(0, 12)
      .map(item => {
        const position = item.file?.fileName === sourcePath && item.start !== undefined
          ? item.file.getLineAndCharacterOfPosition(item.start)
          : null;
        const location = position ? (position.line + 1) + ":" + (position.character + 1) + " " : "";
        return location + "TS" + item.code + " " + ts.flattenDiagnosticMessageText(item.messageText, "\n");
      });
    self.postMessage({ error: errors.join("\n").slice(0, 4000) || "JavaScriptに変換できませんでした。" });
  } catch (error) {
    self.postMessage({ error: error.message || "型検査が失敗しました。" });
  }
};
