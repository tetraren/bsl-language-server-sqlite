import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { closeSync, createReadStream, existsSync, mkdirSync, mkdtempSync, openSync, readFileSync,
  readdirSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { createInterface } from 'node:readline';
import { DatabaseSync } from 'node:sqlite';
import { isDeepStrictEqual, parseArgs } from 'node:util';
import { prepare } from './scenarios.mjs';

const repo = path.resolve(import.meta.dirname, '../..');
const projects = path.resolve(repo, '..');
const { values: options } = parseArgs({ options: {
  ...Object.fromEntries(['java', 'workspace', 'stock', 'candidate', 'version', 'sha256', 'output', 'warm-first']
    .map(key => [key, { type: 'string' }])),
  'metadata-catalog': { type: 'boolean' },
} });
const workspace = path.resolve(options.workspace ?? path.join(projects, 'examples/Enterprise20_2_6_2_76_cf-edt'));
const java = path.resolve(options.java ?? path.join(projects, 'tmp/bslls-toolchain/jdk-25.0.5.1+2/bin/java.exe'));
const stock = { jar: path.resolve(options.stock ?? path.join(projects, 'tmp/bslls-acceptance/stock.jar')),
  version: '1.1.0-rc.9', sha256: '9d93da9964cc2e17eb1c790512666e1684ba12a396f1aac6b7fc3ec7ec25f227' };
const candidate = { jar: path.resolve(options.candidate ?? path.join(repo, 'dist/bslls-sqlite.jar')),
  version: options.version ?? '0.2.30',
  sha256: (options.sha256 ?? 'b3dd379b79adfeeb133f4458589f9a13d53be3bc504a40601717806a375df234').toLowerCase() };
const revision = 'ERP-Enterprise20_2_6_2_76_cf-edt';
const steps = prepare(workspace, options['metadata-catalog']);
const warmSteps = [...steps.entries()];
const first = options['warm-first'];
if (first) {
  const index = /^\d+$/.test(first) ? Number(first) - 1 : steps.findIndex(step => step.tool === first);
  assert(index >= 0 && index < steps.length, 'Unknown ERP step: ' + first);
  warmSteps.unshift(...warmSteps.splice(index, 1));
}
const save = (file, obj) => writeFileSync(file, JSON.stringify(obj, null, 2) + '\n');
async function sha256(file) {
  const hash = createHash('sha256');
  for await (const chunk of createReadStream(file)) hash.update(chunk);
  return hash.digest('hex');
}
for (const build of [stock, candidate]) assert.equal(await sha256(build.jar), build.sha256, build.jar);
assert.notEqual(stock.sha256, candidate.sha256);
assert(existsSync(java), java);
let output;
if (options.output) {
  output = path.resolve(options.output);
  mkdirSync(output); // Exclusive creation. Never attach to a previous run or its SQLite cache.
} else {
  mkdirSync(path.join(repo, 'build'), { recursive: true });
  output = mkdtempSync(path.join(repo, 'build/erp-mcp-'));
}
console.log(output);
const summary = { workspace, revision, java, stock, candidate, runs: {}, issues: [] };
const writeSummary = () => save(path.join(output, 'summary.json'), summary);
const sqliteCache = path.join(output, 'sqlite-cache');
async function snapshot() {
  const dir = path.join(sqliteCache, 'references');
  const dbFiles = readdirSync(dir).filter(name => name.endsWith('.sqlite'));
  assert.equal(dbFiles.length, 1, dir);
  const file = path.join(dir, dbFiles[0]);
  const db = new DatabaseSync(file, { readOnly: true });
  try {
    const marker = db.prepare('SELECT identity, source_count FROM snapshot WHERE id=1').get();
    assert(marker?.identity && marker.source_count === 25789, 'Incomplete ERP snapshot');
    return { file, marker, sha256: await sha256(file) };
  } finally { db.close(); }
}

class ToolError extends Error {}
async function runMode(mode, build) {
  const dir = path.join(output, mode);
  const temp = path.join(dir, 'temp');
  mkdirSync(temp, { recursive: true });
  const persistent = mode === 'cold' || mode === 'warm';
  const cache = persistent ? sqliteCache : path.join(dir, 'cache');
  const args = ['-Xmx6g', '-XX:ActiveProcessorCount=8', '--enable-native-access=ALL-UNNAMED',
    '-Dfile.encoding=UTF-8', '-Duser.home=' + dir, '-Djava.io.tmpdir=' + temp,
    '-Dapp.platform-context.enabled=false', '-Dapp.telemetry.enabled=false', '-Dapp.cache.fullPath=' + cache,
    '-jar', build.jar, 'mcp', ...(persistent ? ['--persistent-cache', '--cache-revision', revision] : [])];

  const info = summary.runs[mode] = { args, steps: [] };
  writeSummary();
  const start = performance.now();
  const stderr = openSync(path.join(dir, 'stderr.log'), 'wx');
  const child = spawn(java, args, { cwd: dir, windowsHide: true, stdio: ['pipe', 'pipe', stderr],
    env: { ...process.env, TEMP: temp, TMP: temp, XDG_CONFIG_HOME: dir } });
  closeSync(stderr);
  const end = new Promise(resolve => {
    child.once('error', error => resolve({ error: error.message }));
    child.once('close', (code, signal) => resolve({ code, signal }));
  });
  let active;
  let nextId = 0;
  const reader = createInterface({ input: child.stdout });
  reader.on('line', line => {
    if (!line.startsWith('{')) return; // JVM launch banners may share stdout.
    try {
      const msg = JSON.parse(line);
      if (active && msg.id === active.id) active.resolve(msg);
    } catch (error) { active?.reject(error); }
  });
  child.stdin.on('error', error => active?.reject(error));
  function send(msg) { child.stdin.write(JSON.stringify({ jsonrpc: '2.0', ...msg }) + '\n'); }
  async function rpc(method, params, timeout = 150000) {
    const id = ++nextId;
    let timer;
    try {
      const result = new Promise((resolve, reject) => {
        active = { id, resolve, reject };
        timer = setTimeout(() => reject(Error(method + ' timeout ' + timeout + 'ms')), timeout);
        send({ id, method, params });
      });
      const msg = await Promise.race([result, end.then(exit => { throw Error('JVM exit ' + JSON.stringify(exit)); })]);
      if (msg.error) throw new ToolError(JSON.stringify(msg.error));
      return msg.result;
    } finally { clearTimeout(timer); active = undefined; }
  }
  async function tool(name, args, timeout) {
    const result = await rpc('tools/call', { name, arguments: args }, timeout);
    if (result.isError) throw new ToolError(JSON.stringify(result.content));
    return result.structuredContent ?? JSON.parse(result.content[0].text);
  }
  try {
    const init = await rpc('initialize', { protocolVersion: '2025-11-25', capabilities: {},
      clientInfo: { name: 'erp-mcp-parity', version: '1' } });
    assert.equal(init.serverInfo.version, build.version, build.jar);
    info.serverInfo = init.serverInfo;
    send({ method: 'notifications/initialized', params: {} });
    const list = await rpc('tools/list', {});
    for (const name of new Set(steps.map(step => step.tool))) assert(list.tools.some(t => t.name === name), name);
    const root = await tool('register_workspace_folder', { path: workspace }, 600000);
    assert.equal(root.alreadyRegistered, false);
    const uri = root.workspaceFolder.uri;
    assert(uri);
    info.readyMs = Math.round(performance.now() - start);
    for (const [index, spec] of mode === 'warm' ? warmSteps : steps.entries()) {
      const args = spec.tool === 'type_info' ? { ...spec.args, workspaceFolder: uri } : spec.args;
      const step = { question: spec.question, tool: spec.tool, args };
      const filename = String(index + 1).padStart(2, '0') + '-' + spec.tool + '.json';
      step.file = filename;
      const begin = performance.now();
      let answer;
      try {
        answer = { result: await tool(spec.tool, args) };
      } catch (error) {
        if (!(error instanceof ToolError)) throw error;
        answer = { error: error.message };
      }
      step.ms = Math.round(performance.now() - begin);
      save(path.join(dir, filename), answer);
      try {
        assert(!answer.error, answer.error);
        spec.check(answer.result);
      } catch (error) {
        step.evidenceError = error.message;
        summary.issues.push({ mode, file: filename, kind: 'ERP evidence', error: error.message });
      }
      if (mode !== 'rc9') {
        const expected = JSON.parse(readFileSync(path.join(output, 'rc9', filename), 'utf8'));
        step.matchesRc9 = isDeepStrictEqual(expected, answer);
        if (!step.matchesRc9) summary.issues.push({ mode, file: filename, kind: 'rc.9 difference' });
      }
      info.steps.push(step);
      writeSummary();
    }
    const removed = await tool('unregister_workspace_folder', { workspaceFolder: uri });
    assert.equal(removed.workspaceFolder.uri, uri);
    assert.deepEqual((await tool('list_workspace_folders', {})).workspaceFolders, []);
    info.unregistered = true;
  } finally {
    child.stdin.end();
    const timer = setTimeout(() => child.kill(), 15000);
    try { info.exit = await end; } finally { clearTimeout(timer); reader.close(); writeSummary(); }
  }
  assert.equal(info.exit.code, 0, JSON.stringify(info.exit));
}

try {
  await runMode('rc9', stock);
  await runMode('memory', candidate);
  await runMode('cold', candidate);
  summary.coldSnapshot = await snapshot();
  await runMode('warm', candidate);
  summary.warmSnapshot = await snapshot();
  assert.deepEqual(summary.warmSnapshot, summary.coldSnapshot, 'Snapshot changed during warm run');
} catch (error) {
  summary.issues.push({ kind: 'incomplete run', error: error.stack });
} finally {
  writeSummary();
}
console.log('Issues:', summary.issues.length);
if (summary.issues.length) process.exitCode = 1;
