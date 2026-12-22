import { test } from "node:test";
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import vm from "node:vm";
import { build } from "esbuild";

const service = new URL("../../android/app/src/main/kotlin/com/lladlam/melox/core/plugin/PluginIsolatedService.kt", import.meta.url);
const bootstrap = (await readFile(service, "utf8")).split('private val BOOTSTRAP = """')[1].split('""".trimIndent()')[0];
async function exportsOf(script) {
  const calls = [];
  let finish;
  const done = new Promise(resolve => { finish = resolve; });
  const realm = vm.createContext({__http: (...args) => calls.push(args), __log: () => {}, __finish: (failed, result) => finish({failed, result})});
  vm.runInContext(bootstrap, realm);
  vm.runInContext(script, realm);
  realm.__invoke("__validate", [], null);
  const {failed, result} = await done;
  assert.equal(failed, false);
  assert.deepEqual(calls, []);
  return JSON.parse(result);
}
for (const fixture of ["catalog", "resolver", "ui", "api-token", "oauth-fixture", "test-tone"]) {
  test("export probe needs no account or host operation: " + fixture, async () => {
    const source = new URL("../examples/" + fixture + "/index.ts", import.meta.url);
    const bundle = await build({entryPoints: [source.pathname], write: false, bundle: true, format: "iife", globalName: "__meloxModule",
      footer: {js: "globalThis.meloxPlugin = __meloxModule.default;"}});
    assert.ok((await exportsOf(bundle.outputFiles[0].text)).length > 0);
  });
}
test("discovery enumerates callable own values without executing accessors", async () => {
  assert.deepEqual(await exportsOf("globalThis.meloxPlugin = {search() {}, get hidden() { throw Error('must not be evaluated') }};"), ["search"]);
});
