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

self.onmessage = async ({ data: { source, libraries } }) => {
  try {
    const files = JSON.parse(await libraries.text());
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
    const program = ts.createProgram([sourcePath], options, host);
    const emitted = program.emit();
    if (!emitted.emitSkipped && javaScript) {
      self.postMessage({ javaScript });
      return;
    }
    const errors = emitted.diagnostics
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
