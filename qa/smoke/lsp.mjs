import assert from "node:assert/strict";
import {spawn} from "node:child_process";
import {cpSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, renameSync, writeFileSync} from "node:fs";
import path from "node:path";
import {pathToFileURL} from "node:url";

const [jar, fixture, stockJar] = process.argv.slice(2);
const here = path.resolve(import.meta.dirname, "../../build/smoke");
mkdirSync(here, {recursive: true});
const run = mkdtempSync(path.join(here, "lsp-"));
const cache = path.join(run, "cache");
const report = {};
const declaration = ["src", "CommonModules", "АвансовыйОтчетЛокализация", "Module.bsl"];
const form = ["src", "Documents", "Поступление", "Forms", "ФормаДокумента", "Module.bsl"];
const token = "КонтрольРевизии";
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const uri = (...parts) => pathToFileURL(path.join(...parts)).href;
const locate = (text, textLine, value) => {
  const character = text.split(/\r?\n/)[textLine].indexOf(value);
  assert(character >= 0);
  return {line: textLine, character: character + 1};
};
const ends = (value, suffix) => decodeURIComponent(value).endsWith(suffix.join("/"));

async function withLsp(label, workspaces, enabled, body, artifact = jar) {
  const java = path.join(process.env.JAVA_HOME, "bin", "java.exe");
  const child = spawn(java, ["-Xmx800m", "-Duser.home=" + run, "-Djava.io.tmpdir=" + run,
    "-Dapp.platform-context.enabled=false", "-jar", artifact, "lsp", ...(enabled ? ["--persistent-cache"] : [])],
  {cwd: run, env: {...process.env, BSL_REFERENCE_CACHE_DIR: cache}, windowsHide: true});
  let stderr = "";
  let wire = Buffer.alloc(0);
  let id = 0;
  const responses = new Map();
  const events = [];
  const exited = new Promise((resolve) => child.on("exit", (...info) => resolve(info)));
  function send(message) {
    const blob = Buffer.from(JSON.stringify({jsonrpc: "2.0", ...message}));
    child.stdin.write("Content-Length: " + blob.length + "\r\n\r\n");
    child.stdin.write(blob);
  }
  child.stderr.on("data", (chunk) => { stderr += chunk.toString(); });
  child.stdout.on("data", (chunk) => {
    wire = Buffer.concat([wire, chunk]);
    while (true) {
      const frame = wire.indexOf("\r\n\r\n");
      if (frame < 0) return;
      const length = Number(/Content-Length:\s*(\d+)/i.exec(wire.subarray(0, frame).toString())?.[1]);
      if (!Number.isSafeInteger(length)) throw new Error("invalid LSP frame");
      const end = frame + 4 + length;
      if (wire.length < end) return;
      const message = JSON.parse(wire.subarray(frame + 4, end).toString());
      wire = wire.subarray(end);
      if (message.method && message.id !== undefined) {
        send({id: message.id, result: message.method === "workspace/configuration" ? [null] : null});
      } else if (message.method) {
        events.push(message);
      } else {
        responses.get(message.id)?.(message);
      }
    }
  });
  async function ask(method, params) {
    const request = ++id;
    const result = new Promise((resolve) => responses.set(request, resolve));
    send({id: request, method, params});
    let timer;
    try {
      const message = await Promise.race([result, exited.then((info) => { throw new Error("JVM exit " + info); }),
        new Promise((_, reject) => { timer = setTimeout(() => reject(new Error("timeout " + method)), 45000); })]);
      assert.equal(message.error, undefined, JSON.stringify(message.error));
      return message.result;
    } finally {
      clearTimeout(timer);
      responses.delete(request);
    }
  }
  const notify = (method, params) => send({method, params});
  try {
    await ask("initialize", {processId: process.pid, capabilities: {workspace: {workspaceFolders: true}},
      rootUri: uri(workspaces[0]), workspaceFolders: workspaces.map((folder) => ({uri: uri(folder), name: path.basename(folder)}))});
    notify("initialized", {});
    const answer = await body({ask, notify, events});
    await ask("shutdown", null);
    notify("exit", null);
    return answer;
  } finally {
    child.stdin.end();
    const timer = setTimeout(() => child.kill(), 3500);
    await exited;
    clearTimeout(timer);
    writeFileSync(path.join(run, label + ".log"), stderr + "\n" + JSON.stringify(events));
  }
}

function locations(client, root, method = "references", args = declaration) {
  const file = path.join(root, ...args);
  const position = locate(readFileSync(file, "utf8"), args === declaration ? 0 : 2, token);
  return client.ask("textDocument/" + method, {textDocument: {uri: uri(file)}, position,
    ...(method === "references" ? {context: {includeDeclaration: false}} : {})});
}

async function waitFor(action, test, label) {
  let result;
  for (let attempt = 0; attempt < 55; attempt++) {
    result = await action();
    if (test(result)) return result;
    await sleep(250);
  }
  throw new Error("state not reached: " + label + " " + JSON.stringify(result));
}

function paths(results, root) {
  return (results ?? []).map((r) => ({uri: decodeURIComponent(r.uri ?? r.targetUri).split(decodeURIComponent(uri(root))).pop(),
    range: r.range ?? r.targetRange})).sort((a, b) => a.uri.localeCompare(b.uri));
}

async function lifecycle(label, flag, artifact) {
  const root = path.join(run, label);
  const peer = path.join(run, label + "-peer");
  for (const folder of [root, peer]) cpSync(fixture, folder, {recursive: true});
  const f = path.join(root, ...form);
  const moved = path.join(path.dirname(f), "Moved.bsl");
  const old = readFileSync(f, "utf8");
  const modified = old.replace(token, "УдалённыйВызов");
  const stages = {};
  const result = await withLsp(label, [root, peer], flag, async (client) => {
    const refs = () => locations(client, root);
    const peerRefs = () => locations(client, peer);
    const exactly = (...args) => (r) => r?.length === 1 && ends(r[0].uri, args);
    const none = (r) => (r ?? []).length === 0;
    const remember = async (stage, expected) => {
      stages[stage] = paths(await waitFor(refs, expected, stage), root);
      assert.equal((await waitFor(peerRefs, exactly(...form), "peer isolated")).length, 1);
    };
    await remember("initial", exactly(...form));
    const definitions = await locations(client, root, "definition", form);
    assert(definitions.length && ends(definitions[0].uri ?? definitions[0].targetUri, declaration));
    stages.definition = paths(definitions, root);
    client.notify("textDocument/didOpen", {textDocument: {uri: uri(f), languageId: "bsl", version: 1, text: old}});
    await sleep(400);
    client.notify("textDocument/didChange", {textDocument: {uri: uri(f), version: 2}, contentChanges: [{text: modified}]});
    await remember("unsaved-edit", none);
    client.notify("textDocument/didChange", {textDocument: {uri: uri(f), version: 3}, contentChanges: [{text: old}]});
    await remember("undo", exactly(...form));
    client.notify("textDocument/didClose", {textDocument: {uri: uri(f)}});
    await sleep(400);
    writeFileSync(f, modified);
    client.notify("workspace/didChangeWatchedFiles", {changes: [{uri: uri(f), type: 2}]});
    await remember("external-edit", none);
    writeFileSync(f, old);
    client.notify("workspace/didChangeWatchedFiles", {changes: [{uri: uri(f), type: 2}]});
    await remember("external-undo", exactly(...form));
    renameSync(f, moved);
    client.notify("workspace/didRenameFiles", {files: [{oldUri: uri(f), newUri: uri(moved)}]});
    await remember("rename", (r) => (r ?? []).some((item) => ends(item.uri, [...form.slice(0, -1), "Moved.bsl"])));
    renameSync(moved, f);
    client.notify("workspace/didRenameFiles", {files: [{oldUri: uri(moved), newUri: uri(f)}]});
    await sleep(900);
    await remember("rename-back", (r) => (r ?? []).some((item) => ends(item.uri, form)));
    renameSync(f, path.join(run, label + ".excluded"));
    client.notify("workspace/didDeleteFiles", {files: [{uri: uri(f)}]});
    await sleep(1200);
    await remember("delete", () => true);
    return stages;
  }, artifact);
  if (flag) {
    const check = async (stage) => withLsp(label + "-" + stage, [root, peer], true, async (client) => {
      await waitFor(() => locations(client, peer), (r) => r?.length === 1, "peer after restart");
      await sleep(800);
      assert.equal((await locations(client, root) ?? []).length, 0);
    });
    await check("after-update");
    await check("warm");
    assert(readdirSync(cache).length === 2);
  }
  return result;
}

if (stockJar) report.stock = await lifecycle("stock", false, stockJar);
report.ram = await lifecycle("ram", false);
assert(!existsSync(cache));
report.sqlite = await lifecycle("sql", true);
report.parity = {
  stock: report.stock && JSON.stringify(report.stock) === JSON.stringify(report.ram),
  sqlite: JSON.stringify(report.sqlite) === JSON.stringify(report.ram),
};
writeFileSync(path.join(run, "result.json"), JSON.stringify(report, null, 2));
console.log(run, Object.keys(report.sqlite));
