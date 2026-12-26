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
const sandboxTypes = "type CodeModeCapability = 'local.runtime.status' | 'local.demo.confirmed-noop'; declare const lami: { runtimeStatus(): 'local.runtime.status'; confirmedNoop(): 'local.demo.confirmed-noop' }; declare function repeat(count: number, capability: CodeModeCapability): readonly CodeModeCapability[]; declare function plan(steps: readonly CodeModeCapability[]): unknown;";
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

// CM-02: compile only a bounded, typed arithmetic/plan subset into inert stack instructions.
// No emitted JavaScript, dynamic calls, loops, object access, imports, or user-defined functions.
function sandboxProgram(file) {
  const invalid = () => { throw new Error("Code Mode隔離実行では const、整数の + - *、plan、repeat、許可されたlami操作のみ使用できます。"); };
  const vars = new Map();
  const output = [];
  const emit = (tokens, target) => {
    if (target.length + tokens.length > 96) invalid();
    target.push(...tokens);
  };
  function arithmetic(node, depth = 0) {
    if (depth > 12) invalid();
    if (ts.isParenthesizedExpression(node)) return arithmetic(node.expression, depth + 1);
    if (ts.isNumericLiteral(node) && /^(0|[1-9][0-9]{0,3})$/.test(node.getText(file)) && Number(node.text) <= 1024) {
      return ["N:" + node.text];
    }
    if (ts.isIdentifier(node) && vars.has(node.text)) return vars.get(node.text).slice();
    if (!ts.isBinaryExpression(node)) invalid();
    const op = new Map([[ts.SyntaxKind.PlusToken, "ADD"], [ts.SyntaxKind.MinusToken, "SUB"], [ts.SyntaxKind.AsteriskToken, "MUL"]]).get(node.operatorToken.kind);
    if (!op) invalid();
    const left = arithmetic(node.left, depth + 1), right = arithmetic(node.right, depth + 1);
    if (left.length + right.length + 1 > 96) invalid();
    return [...left, ...right, op];
  }
  function capability(node) {
    if (!ts.isCallExpression(node) || node.questionDotToken || node.typeArguments || node.arguments.length !== 0) invalid();
    const member = node.expression;
    if (!ts.isPropertyAccessExpression(member) || member.questionDotToken || !isNamed(member.expression, "lami")) invalid();
    if (isNamed(member.name, "runtimeStatus")) return "EMIT_STATUS";
    if (isNamed(member.name, "confirmedNoop")) return "EMIT_NOOP";
    invalid();
  }
  if (file.statements.length < 1 || file.statements.length > 5 || file.referencedFiles.length ||
      file.typeReferenceDirectives.length || file.libReferenceDirectives.length) invalid();
  for (const statement of file.statements.slice(0, -1)) {
    if (!ts.isVariableStatement(statement) || statement.modifiers?.length ||
        !(statement.declarationList.flags & ts.NodeFlags.Const) ||
        statement.declarationList.declarations.length !== 1) invalid();
    const decl = statement.declarationList.declarations[0];
    if (!ts.isIdentifier(decl.name) || !decl.initializer || vars.has(decl.name.text) ||
        ["lami", "plan", "repeat"].includes(decl.name.text) ||
        (decl.type && decl.type.kind !== ts.SyntaxKind.NumberKeyword)) invalid();
    vars.set(decl.name.text, arithmetic(decl.initializer));
  }
  const statement = file.statements[file.statements.length - 1];
  if (!ts.isExportAssignment(statement) || statement.isExportEquals) invalid();
  const call = statement.expression;
  if (!ts.isCallExpression(call) || call.questionDotToken || call.typeArguments ||
      !isNamed(call.expression, "plan") || call.arguments.length !== 1) invalid();
  const array = call.arguments[0];
  if (!ts.isArrayLiteralExpression(array) || array.elements.length < 1 || array.elements.length > 3) invalid();
  for (const item of array.elements) {
    if (ts.isSpreadElement(item)) {
      const expr = item.expression;
      if (!ts.isCallExpression(expr) || expr.questionDotToken || expr.typeArguments ||
          !isNamed(expr.expression, "repeat") || expr.arguments.length !== 2) invalid();
      emit([...arithmetic(expr.arguments[0]), capability(expr.arguments[1])], output);
    } else {
      emit(["N:1", capability(item)], output);
    }
  }
  return output;
}

self.onmessage = async ({ data: { source, libraries, mode = "space" } }) => {
  try {
    if (mode !== "space" && mode !== "code-mode" && mode !== "code-mode-sandbox") throw new Error("不明なコンパイルモードです。");
    if (mode !== "space" && (typeof source !== "string" || source.length > 4096)) {
      throw new Error("Code Modeのソースは4096文字以内にしてください。");
    }
    const files = JSON.parse(await libraries.text());
    if (mode !== "space") {
      if (/@ts-(?:ignore|nocheck|expect-error)/i.test(source)) throw new Error("型検査の無効化は許可されていません。");
      files[codeModeTypesPath] = mode === "code-mode-sandbox" ? sandboxTypes : codeModeTypes;
    }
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
    const codeMode = mode !== "space";
    const program = ts.createProgram(
      codeMode ? [sourcePath, codeModeTypesPath] : [sourcePath],
      codeMode ? { ...options, lib: ["lib.es2022.d.ts"], noEmit: true } : options,
      host,
    );
    let diagnostics;
    if (codeMode) {
      diagnostics = ts.getPreEmitDiagnostics(program);
      if (!diagnostics.some(item => item.category === ts.DiagnosticCategory.Error)) {
        const file = program.getSourceFile(sourcePath);
        self.postMessage(mode === "code-mode-sandbox" ? { instructions: sandboxProgram(file) } : { capabilityIds: codeModePlan(file) });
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
