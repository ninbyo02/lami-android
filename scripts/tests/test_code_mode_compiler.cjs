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
