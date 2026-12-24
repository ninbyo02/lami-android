const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");
const zlib = require("node:zlib");
const path = require("node:path");
const test = require("node:test");

const assets = path.resolve(__dirname, "../../app/src/main/assets/spaces");
const ts = zlib.gunzipSync(fs.readFileSync(path.join(assets, "typescript.js.gzip"))).toString();
const libraries = zlib.gunzipSync(fs.readFileSync(path.join(assets, "types.json.gzip"))).toString();
const checker = fs.readFileSync(path.join(assets, "checker.js"), "utf8");
let result;
const context = vm.createContext({ self: { postMessage: value => { result = JSON.parse(JSON.stringify(value)); } } });
vm.runInContext(ts + "\n" + checker, context);
async function compile(source, mode = "code-mode") {
  result = undefined;
  await context.self.onmessage({ data: { source, libraries: { text: async () => libraries }, mode } });
  assert.ok(result);
  return result;
}
test("Code Mode transforms allowed calls into IDs and never emits JavaScript", async () => {
  for (const count of [1, 2, 3]) {
    const source = "export default plan([" + Array(count).fill("lami.runtimeStatus()").join(", ") + "]);";
    assert.deepEqual(await compile(source), { capabilityIds: Array(count).fill("local.runtime.status") });
  }
});
test("Code Mode rejects arbitrary syntax, writes, expansive calls and invalid lengths", async () => {
  for (const source of [
    "export default plan([]);",
    "export default plan([lami.runtimeStatus(),lami.runtimeStatus(),lami.runtimeStatus(),lami.runtimeStatus()]);",
    "export default plan([lami.calendarWeek()]);",
    "export default plan([lami.confirmedNoop()]);",
    "export default plan([lami['runtimeStatus']()]);",
    "export default plan([lami.runtimeStatus?.()]);",
    "export default plan([lami.runtimeStatus(1)]);",
    "export default plan([...( [lami.runtimeStatus()] )]);",
    "export default plan([('local.runtime.status' as any)]);",
    "export default plan([lami.runtimeStatus()]); console.log('side effect');",
    "export default (() => plan([lami.runtimeStatus()]))();",
    "export default plan([document.body]);",
    " ".repeat(4097),
  ]) {
    const out = await compile(source);
    assert.ok(out.error, source);
    assert.equal(out.capabilityIds, undefined);
    assert.equal(out.javaScript, undefined);
  }
});
test("Spaces retains ordinary TypeScript and DOM compilation", async () => {
  const out = await compile("const x: number = 1; document.body.textContent = String(x);", "space");
  assert.ok(out.javaScript, JSON.stringify(out));
  assert.equal(out.capabilityIds, undefined);
  assert.ok((await compile("const x: number = 'wrong';", "space")).error);
});

test("CM-02 emits bounded inert instructions for arithmetic, constants and approval demo", async () => {
  const source = "const n: number = 1 + 1; export default plan([...repeat(n, lami.runtimeStatus()), lami.confirmedNoop()]);";
  assert.deepEqual(await compile(source, "code-mode-sandbox"), {
    instructions: ["N:1", "N:1", "ADD", "EMIT_STATUS", "N:1", "EMIT_NOOP"],
  });
  assert.deepEqual(await compile("export default plan([lami.runtimeStatus()]);", "code-mode-sandbox"), {
    instructions: ["N:1", "EMIT_STATUS"],
  });
  assert.deepEqual(await compile("const n = (3 - 1) * 1; export default plan([...repeat(n, lami.runtimeStatus())]);", "code-mode-sandbox"), {
    instructions: ["N:3", "N:1", "SUB", "N:1", "MUL", "EMIT_STATUS"],
  });
});
test("CM-02 rejects authority expansion, unsafe syntax, unchecked types and unbounded expressions", async () => {
  for (const source of [
    "export default plan([lami.calendarWeek()]);",
    "export default plan([lami.runtimeStatus(1)]);",
    "export default plan([lami['runtimeStatus']()]);",
    "export default plan([lami.runtimeStatus?.()]);",
    "export default plan([lami.runtimeStatus()]); while (true) {}",
    "export default plan([...repeat(2.5, lami.runtimeStatus())]);",
    "export default plan([...repeat(-1, lami.runtimeStatus())]);",
    "export default plan([...repeat(1025, lami.runtimeStatus())]);",
    "export default plan([...repeat(1 / 0, lami.runtimeStatus())]);",
    "export default plan([...repeat(1 as any, lami.runtimeStatus())]);",
    "let n = 2; export default plan([...repeat(n, lami.runtimeStatus())]);",
    "const n = Date.now(); export default plan([...repeat(n, lami.runtimeStatus())]);",
    "const n: string = '2'; export default plan([...repeat(n, lami.runtimeStatus())]);",
    "// @ts-nocheck\nconst n: string = 2; export default plan([...repeat(n, lami.runtimeStatus())]);",
    "const a = 1; const b = a+a+a+a; const c = b+b+b+b; const d = c+c+c+c; export default plan([...repeat(d, lami.runtimeStatus())]);",
    "export default plan([...repeat(" + "(".repeat(20) + "1" + ")".repeat(20) + ", lami.runtimeStatus())]);",
    " ".repeat(4097),
  ]) {
    const out = await compile(source, "code-mode-sandbox");
    assert.ok(out.error, source + "\n" + JSON.stringify(out));
    assert.equal(out.instructions, undefined);
    assert.equal(out.javaScript, undefined);
    assert.equal(out.capabilityIds, undefined);
  }
  // CM-01 must not gain the CM-02 demo capability.
  assert.ok((await compile("export default plan([lami.confirmedNoop()]);")).error);
});
