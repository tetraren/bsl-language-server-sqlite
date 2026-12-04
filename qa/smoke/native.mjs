import assert from "node:assert/strict";
import {spawn} from "node:child_process";
import {createHash} from "node:crypto";
import {closeSync, mkdirSync, mkdtempSync, openSync, readFileSync, readdirSync, statSync, writeFileSync} from "node:fs";
import {createServer} from "node:net";
import {request} from "node:http";
import path from "node:path";
import {pathToFileURL} from "node:url";

const [root, stock, candidate, mode, previousRun] = process.argv.slice(2);
const smokeBase = path.resolve(import.meta.dirname, "../../build/smoke");
mkdirSync(smokeBase, {recursive: true});
const run = previousRun ? path.resolve(previousRun) : mkdtempSync(path.join(smokeBase, "native-"));
const cache = path.join(run, "cache");
const probe = "src/AccountingRegisters/КорректировкиНалоговойБазы/ManagerModule.bsl";
const form = "src/Documents/АвансовыйОтчет/Forms/ФормаДокумента/Module.bsl";
const observed = previousRun ? JSON.parse(readFileSync(path.join(run, "report.json"), "utf8")) : [];
const absolute = (file) => path.join(root, ...file.split("/"));
const text = (file) => readFileSync(absolute(file), "utf8").split(/\r?\n/);
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const sorted = (value) => Array.isArray(value)
  ? value.map(sorted).sort((a, b) => JSON.stringify(a).localeCompare(JSON.stringify(b)))
  : value && typeof value === "object" ? Object.fromEntries(Object.keys(value).sort().map((k) => [k, sorted(value[k])]))
    : value;
const sha = (value) => createHash("sha256").update(JSON.stringify(sorted(value))).digest("hex");
const token1 = "ПриЗаполненииОграниченияДоступа";
const token2 = "СтрокаИсправлениеОбработкаНавигационныйСсылки";
const select = (file, value, pattern) => {
  const lines = text(file);
  const line = lines.findIndex((item) => pattern.test(item));
  assert(line >= 0);
  return {file: absolute(file), line, character: lines[line].indexOf(value) + 1};
};
const calls = [
  ["document_symbols", {file: absolute(probe)}],
  ["document_symbols", {file: absolute(form)}],
  ["symbol_text", {file: absolute(probe), name: token1}],
];
for (const at of [select(probe, token1, /^\s*Процедура\s+ПриЗаполненииОграниченияДоступа/iu),
                  select(form, token2, /ИсправлениеДокументовКлиент\.СтрокаИсправлениеОбработкаНавигационныйСсылки/iu),
                  select(form, "СписокДокументовЗакупки", /Документы\.АвансовыйОтчет\.СписокДокументовЗакупки/iu)]) {
  for (const name of ["definition", "find_references", "call_hierarchy", "hover", "type_at_position"]) {
    calls.push([name, at]);
  }
}

async function inspect(label, jar, sqlite) {
  const server = createServer();
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const port = server.address().port;
  await new Promise((resolve) => server.close(resolve));
  const log = path.join(run, label + ".log");
  const fd = openSync(log, "w");
  const java = path.join(process.env.JAVA_HOME, "bin", "java.exe");
  const child = spawn(java, ["-Xms128m", "-Xmx4200m", "-XX:+UseG1GC", "-XX:ActiveProcessorCount=5",
    "-XX:+UseCompactObjectHeaders", "-XX:+ExitOnOutOfMemoryError", "-Duser.home=" + run,
    "-Djava.io.tmpdir=" + run, "-Dserver.address=127.0.0.1", "-Dserver.port=" + port,
    "-Dapp.platform-context.enabled=false", "-jar", jar, "websocket", "--mcp", "--server.port=" + port,
    ...(sqlite ? ["--persistent-cache"] : [])],
  {cwd: run, env: {...process.env, BSL_REFERENCE_CACHE_DIR: cache}, stdio: ["ignore", fd, fd], windowsHide: true});
  closeSync(fd);
  const exited = new Promise((resolve) => child.on("exit", resolve));
  let id = 0;
  const headers = {"Content-Type":"application/json", "Accept":"application/json, text/event-stream"};
  async function rpc(method, params, notify = false) {
    const message = {jsonrpc:"2.0", method, params};
    if (!notify) message.id = ++id;
    const data = Buffer.from(JSON.stringify(message));
    const [response, body] = await new Promise((resolve, reject) => {
      const req = request({hostname:"127.0.0.1", port, path:"/mcp", method:"POST",
        headers:{...headers, "Content-Length":data.length}, signal:AbortSignal.timeout(90*60*1000)}, (res) => {
        const chunks = [];
        res.on("data", (chunk) => chunks.push(chunk));
        res.on("error", reject);
        res.on("end", () => resolve([res, Buffer.concat(chunks).toString()]));
      });
      req.on("error", reject);
      req.end(data);
    });
    const sid = response.headers["mcp-session-id"];
    if (sid) headers["Mcp-Session-Id"] = sid;
    assert(response.statusCode < 300, body.slice(0, 600));
    if (notify) return;
    const result = response.headers["content-type"].includes("event-stream")
      ? body.split(/\r?\n/).filter((s) => s.startsWith("data:")).map((s) => JSON.parse(s.slice(5)))
            .find((item) => item.id === message.id)
      : JSON.parse(body);
    assert(result && !result.error, JSON.stringify(result));
    return result.result;
  }
  async function tool(name, args) {
    const r = await rpc("tools/call", {name, arguments: args});
    return r.isError ? {error: r.content[0].text} : JSON.parse(r.content[0].text);
  }
  try {
    let init;
    for (let attempt = 0; attempt < 150; attempt++) {
      if (child.exitCode !== null) throw Error(label + " exited " + child.exitCode);
      try {
        init = await rpc("initialize", {protocolVersion:"2025-11-25", capabilities:{},
          clientInfo:{name:"native-erp-acceptance", version:"1"}});
        break;
      } catch (e) {
        if (e.code !== "ECONNREFUSED") throw e;
        await sleep(500);
      }
    }
    assert(init);
    headers["MCP-Protocol-Version"] = init.protocolVersion;
    await rpc("notifications/initialized", {}, true);
    const start = performance.now();
    const workspace = await tool("register_workspace_folder", {path: pathToFileURL(root).href, name: "erp-edt"});
    assert(!workspace.error, JSON.stringify(workspace));
    const seconds = (performance.now()-start) / 1000;
    console.log(label, "ready", seconds);
    const answers = [];
    for (const [name, args] of calls) {
      const result = await tool(name, args);
      answers.push({name, file:args.file, line:args.line, hash:sha(result),
        ...(result.error ? {error:result.error} : {}),
        ...(result.referencesCount !== undefined ? {references:result.referencesCount} : {}),
        ...(result.definitions !== undefined ? {definitions:result.definitions.length} : {}),
        ...(result.symbols !== undefined ? {symbols: result.symbols.length} : {})});
    }
    const diagnosis = label === "cold" ? null : await tool("analyze_file", {file:absolute(form)});
    const reused = Number(readFileSync(log, "utf8").match(/reused (\d+) documents/)?.[1] ?? 0);
    observed.push({label, seconds, reused, answers, diagnosis: diagnosis ? {hash:sha(diagnosis), error:diagnosis.error} : null});
    writeFileSync(path.join(run, "report.json"), JSON.stringify(observed, null, 2));
  } catch (e) {
    observed.push({label, error:String(e), tail:readFileSync(log, "utf8").slice(-5000)});
    writeFileSync(path.join(run, "report.json"), JSON.stringify(observed, null, 2));
    console.error(label, e);
  } finally {
    child.kill();
    await exited;
  }
}

console.log("native artifacts", run);
if (mode === "resume-warm") {
  await inspect("warm-after-complete-snapshot", candidate, true);
} else {
  if (mode !== "sqlite-only") await inspect("stock", stock, false);
  await inspect("cold", candidate, true);
  await inspect("warm", candidate, true);
}
for (const val of observed) console.log(val.label, val.seconds, val.reused,
    val.answers?.filter((item) => item.error).length, val.error ?? "");
