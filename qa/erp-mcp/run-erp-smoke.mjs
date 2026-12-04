import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { createReadStream, createWriteStream, existsSync, mkdirSync, readdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import { finished } from 'node:stream/promises';
import path from 'node:path';
import { createInterface } from 'node:readline';
import { DatabaseSync } from 'node:sqlite';
import { pathToFileURL } from 'node:url';
import { isDeepStrictEqual as equal } from 'node:util';

const runName = process.argv[2] || 'run-' + Date.now();
const withGcLog = process.argv.includes('--gc-log');
const withHisto = process.argv.includes('--histo');
const repo = path.resolve(import.meta.dirname, '../..');
const projects = path.resolve(repo, '..');
const output = path.join(repo, 'build', 'erp-smoke-' + runName);
mkdirSync(output, { recursive: true });
const workspace = path.resolve(process.env.ERP_WORKSPACE ?? path.join(projects, 'examples', 'Enterprise20_2_6_2_76_cf-edt'));
const javaHome = path.resolve(process.env.JAVA_HOME ?? path.join(projects, 'tmp', 'bslls-toolchain', 'jdk-25.0.5.1+2'));
const java = path.join(javaHome, 'bin', 'java.exe');
const jcmd = path.join(javaHome, 'bin', 'jcmd.exe');
const jar = process.argv[3] && !process.argv[3].startsWith('--')
  ? path.resolve(process.argv[3])
  : path.join(repo, 'dist', 'bslls-sqlite.jar');
const revision = 'ERP-Enterprise20_2_6_2_76_cf-edt';
const cache = path.join(output, 'sqlite-cache');
const expectedDocs = 25789;
const save = (file, data) => writeFileSync(file, JSON.stringify(data, null, 2) + '\n');
const { prepare } = await import(pathToFileURL(path.join(repo, 'qa', 'erp-mcp', 'scenarios.mjs')));
const steps = prepare(workspace);
assert.equal(steps.length, 24);
assert(!existsSync(cache), 'This test requires a fresh cache directory: ' + cache);
assert(existsSync(java), java);
assert(existsSync(jar), jar);

async function sha256(file) {
  const hash = createHash('sha256');
  for await (const chunk of createReadStream(file)) hash.update(chunk);
  return hash.digest('hex');
}
const jarSha256 = await sha256(jar);
const summary = { jar, jarSha256, workspace, java, revision, cache, runs: {}, issues: [] };
const saveSummary = () => save(path.join(output, 'summary.json'), summary);
const stopInfo = child => new Promise(resolve => {
  child.once('error', error => resolve({ error: error.message }));
  child.once('close', (code, signal) => resolve({ code, signal }));
});
const usageBetween = (samples, from, to) => {
  const span = samples.filter(s => s.wallMs >= from && s.wallMs <= to);
  const max = key => span.reduce((n, s) => Math.max(n, s[key]), 0);
  return {
    count: span.length, maxWorkingSet: max('workingSet'), windowsPeakWorkingSet: max('peak'),
    maxPrivateBytes: max('privateBytes'), last: span.at(-1),
  };
};
async function snapshot(check) {
  const dir = path.join(cache, 'references');
  const files = readdirSync(dir).filter(name => name.endsWith('.sqlite'));
  assert.equal(files.length, 1, dir);
  const file = path.join(dir, files[0]);
  const db = new DatabaseSync(file, { readOnly: true, timeout: 5000 });
  try {
    const marker = db.prepare('SELECT identity, source_count FROM snapshot WHERE id=1').get();
    const docs = db.prepare('SELECT count(*) AS n FROM documents').get().n;
    const complete = !!marker?.identity && marker.source_count === expectedDocs && docs === expectedDocs;
    const integrity = check ? db.prepare('PRAGMA quick_check').get().quick_check : undefined;
    const payload = db.prepare('SELECT count(*) AS count, sum(length(data)) AS dataBytes FROM document_types').get();
    const { user_version: format } = db.prepare('PRAGMA user_version').get();
    const walBytes = statSync(file + '-wal', { throwIfNoEntry: false })?.size ?? 0;
    assert.equal(format, 8);
    const dependencyRows = db.prepare('SELECT count(*) AS count FROM dependencies').get().count;
    const verifiedExists = existsSync(file + '.verified');
    return {
      file, marker: { ...marker }, docs, complete, format, dependencyRows, documentTypes: { ...payload },
      walBytes, verifiedExists, bytes: statSync(file).size, sha256: await sha256(file), ...(check ? { integrity } : {}),
    };
  } finally {
    db.close();
  }
}
class ToolError extends Error {}

async function runMode(mode) {
  const dir = path.join(output, mode);
  const temp = path.join(dir, 'temp');
  mkdirSync(temp, { recursive: true });
  const env = { ...process.env, TEMP: temp, TMP: temp, XDG_CONFIG_HOME: dir };
  const gcArgs = withGcLog ? [`-Xlog:gc=info,gc+heap=info:file=${path.join(dir, 'gc.log')}:uptime,level,tags`] : [];
  const args = ['-Xmx6g', '-XX:ActiveProcessorCount=8', '--enable-native-access=ALL-UNNAMED',
    '-Dfile.encoding=UTF-8', '-Duser.home=' + dir, '-Djava.io.tmpdir=' + temp,
    '-Dapp.platform-context.enabled=false', '-Dapp.telemetry.enabled=false', '-Dapp.cache.fullPath=' + cache,
    ...gcArgs,
    '-jar', jar, 'mcp', '--persistent-cache', '--cache-revision', revision];
  const zero = performance.now();
  const wallStart = Date.now();
  const info = summary.runs[mode] = { args, startedUtc: new Date(wallStart).toISOString(), steps: [] };
  const csv = createWriteStream(path.join(dir, 'process-memory.csv'));
  csv.write('utc,workingSetBytes,peakWorkingSetBytes,privateBytes,cpuMs\n');
  const stderr = createWriteStream(path.join(dir, 'stderr.log'));
  const javaProcess = spawn(java, args, { cwd: dir, windowsHide: true, env, stdio: ['pipe', 'pipe', 'pipe'] });
  const end = stopInfo(javaProcess);
  const events = createWriteStream(path.join(dir, 'progress.jsonl'));
  function progress(kind, data = {}) {
    const msg = { kind, elapsedMs: Math.round(performance.now() - zero), utc: new Date().toISOString(), ...data };
    events.write(JSON.stringify(msg) + '\n');
    if (kind !== 'response') console.log(mode, JSON.stringify(msg));
  }
  progress('start', { pid: javaProcess.pid });
  saveSummary();
  const meter = spawn('powershell.exe', ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass',
    '-File', path.join(import.meta.dirname, 'process-memory.ps1'), '-TargetProcessId', String(javaProcess.pid)],
    { cwd: dir, windowsHide: true, env, stdio: ['ignore', 'pipe', 'pipe'] });
  const meterEnd = stopInfo(meter);
  const meterInput = createInterface({ input: meter.stdout });
  const samples = [];
  let lastActive = performance.now();
  let meterError = '';
  meter.stderr.on('data', chunk => { meterError += chunk.toString(); });
  meterInput.on('line', line => {
    const [utc, ws, peak, privateBytes, cpu] = line.split(',');
    const sample = { utc, wallMs: Date.parse(utc), workingSet: +ws, peak: +peak, privateBytes: +privateBytes, cpuMs: +cpu };
    if (!Number.isFinite(sample.wallMs) || !Number.isFinite(sample.cpuMs)) return;
    if (sample.cpuMs > (samples.at(-1)?.cpuMs ?? 0)) lastActive = performance.now();
    samples.push(sample);
    csv.write(line + '\n');
  });
  const logs = createInterface({ input: javaProcess.stderr });
  let lastPhase = 'startup';
  logs.on('line', line => {
    stderr.write(line + '\n');
    lastActive = performance.now();
    if (/Discovered \d+|metadata .* read in|types .* registered in|populated with \d+ files|snapshot|trusted revision/i.test(line)) {
      lastPhase = line;
      progress('phase', { line });
    }
  });
  let active;
  let aborting = false;
  let id = 0;
  const reader = createInterface({ input: javaProcess.stdout });
  reader.on('line', line => {
    if (!line.startsWith('{')) return;
    try {
      const msg = JSON.parse(line);
      if (msg.id === active?.id) active.resolve(msg);
    } catch (error) {
      active?.reject(error);
    }
  });
  javaProcess.stdin.on('error', error => active?.reject(error));
  const send = msg => javaProcess.stdin.write(JSON.stringify({ jsonrpc: '2.0', ...msg }) + '\n');
  async function abortStall(error) {
    if (!active || aborting) return;
    aborting = true;
    const request = active;
    progress('stall', { step: request.label, message: error.message, memory: samples.at(-1), lastPhase });
    if (active === request) {
      request.reject(error);
      javaProcess.kill();
    }
  }
  const watchdog = setInterval(() => {
    if (!active) return;
    const quietMs = Math.round(performance.now() - Math.max(active.began, lastActive));
    progress('status', { step: active.label, quietMs, memory: samples.at(-1), lastPhase });
    if (quietMs >= 55000) void abortStall(Error(active.label + ' quiet for ' + quietMs + ' ms'));
  }, 15000);

  async function rpc(method, params, label = method, timeout = 150000) {
    const current = ++id;
    const began = performance.now();
    let timer;
    try {
      const response = new Promise((resolve, reject) => {
        active = { id: current, label, began, resolve, reject };
        timer = setTimeout(() => void abortStall(Error(label + ' exceeded ' + timeout + ' ms')), timeout);
        send({ id: current, method, params });
      });
      const message = await Promise.race([response, end.then(exit => { throw Error('JVM exit in ' + label + ': ' + JSON.stringify(exit)); })]);
      const stamp = { elapsedMs: Math.round(performance.now() - zero), wallMs: Date.now(), durationMs: Math.round(performance.now() - began) };
      progress('response', { label, ...stamp });
      if (message.error) throw new ToolError(JSON.stringify(message.error));
      return { result: message.result, stamp };
    } finally {
      clearTimeout(timer);
      active = undefined;
    }
  }
  async function call(name, args = {}, timeout) {
    const { result, stamp } = await rpc('tools/call', { name, arguments: args }, name, timeout);
    if (result.isError) throw new ToolError(JSON.stringify(result.content));
    return { value: result.structuredContent ?? JSON.parse(result.content[0].text), stamp };
  }

  try {
    const init = await rpc('initialize', { protocolVersion: '2025-11-25', capabilities: {},
      clientInfo: { name: 'erp-perf-smoke', version: '1' } }, 'initialize', 45000);
    info.serverInfo = init.result.serverInfo;
    summary.version = init.result.serverInfo.version;
    send({ method: 'notifications/initialized', params: {} });
    const list = await rpc('tools/list', {});
    for (const name of new Set(steps.map(step => step.tool))) assert(list.result.tools.some(tool => tool.name === name), name);
    assert.deepEqual((await call('list_workspace_folders')).value.workspaceFolders, []);
    const root = await call('register_workspace_folder', { path: workspace }, mode === 'cold' ? 540000 : 55000);
    assert.equal(root.value.alreadyRegistered, false);
    const uri = root.value.workspaceFolder.uri;
    assert(uri);
    info.ready = root.stamp;
    progress('ready', { ready: info.ready });
    if (withHisto && mode === 'cold') {
      try {
        const histo = execFileSync(jcmd, [String(javaProcess.pid), 'GC.class_histogram'], {
          encoding: 'utf8',
          maxBuffer: 32 * 1024 * 1024,
        });
        writeFileSync(path.join(dir, 'class-histogram.txt'), histo.split(/\r?\n/).slice(0, 120).join('\n') + '\n');
      } catch (e) {
        progress('histo-error', { message: e.message });
      }
    }
    const folders = (await call('list_workspace_folders')).value.workspaceFolders;
    assert.deepEqual(folders.map(folder => folder.uri), [uri], 'Registered workspace');
    info.plannedChecks = steps.length;
    const seqStart = performance.now();
    for (const [index, spec] of steps.entries()) {
      const num = index + 1;
      const filename = String(num).padStart(2, '0') + '-' + spec.tool + '.json';
      const args = spec.tool === 'type_info' ? { ...spec.args, workspaceFolder: uri } : spec.args;
      const record = { num, question: spec.question, tool: spec.tool, args, filename };
      info.steps.push(record);
      try {
        const response = await call(spec.tool, args);
        record.ms = response.stamp.durationMs;
        save(path.join(dir, filename), { result: response.value });
        spec.check(response.value);
        record.status = 'pass';
      } catch (error) {
        record.status = 'fail';
        record.error = error.message;
        summary.issues.push({ mode, num, tool: spec.tool, message: error.message });
        if (!(error instanceof assert.AssertionError || error instanceof ToolError)) throw error;
      }
      saveSummary();
    }
    info.sequenceMs = Math.round(performance.now() - seqStart);
    info.requestsFinishedWallMs = Date.now();
    const removed = await call('unregister_workspace_folder', { workspaceFolder: uri });
    assert.equal(removed.value.workspaceFolder.uri, uri);
    assert.deepEqual((await call('list_workspace_folders')).value.workspaceFolders, []);
    info.unregistered = true;
    info.unloadMs = removed.stamp.durationMs;
  } catch (error) {
    info.error = error.stack;
    summary.issues.push({ mode, message: error.message });
  } finally {
    clearInterval(watchdog);
    if (!javaProcess.killed) javaProcess.stdin.end();
    const force = setTimeout(() => javaProcess.kill(), 12000);
    info.exit = await end;
    clearTimeout(force);
    const stopMeter = setTimeout(() => meter.kill(), 3000);
    const meterExit = await meterEnd;
    clearTimeout(stopMeter);
    meterInput.close();
    reader.close();
    logs.close();
    info.memory = {
      meterExit, ...(meterError ? { meterError } : {}),
      ready: info.ready ? usageBetween(samples, 0, info.ready.wallMs) : undefined,
      application: info.ready && info.requestsFinishedWallMs ? usageBetween(samples, info.ready.wallMs, info.requestsFinishedWallMs) : undefined,
      lifetime: usageBetween(samples, 0, Infinity),
    };
    if (info.exit.code !== 0 && !info.error) summary.issues.push({ mode, message: 'Unexpected Java exit ' + JSON.stringify(info.exit) });
    if (meterExit.code !== 0 || !info.memory.ready?.count) summary.issues.push({ mode, message: 'Memory sampler incomplete' });
    progress('finish', { exit: info.exit, passed: info.steps.filter(s => s.status === 'pass').length, memory: info.memory });
    for (const stream of [csv, stderr, events]) stream.end();
    await Promise.all([csv, stderr, events].map(stream => finished(stream)));
    saveSummary();
  }
  return !!info.ready && info.exit.code === 0;
}

function compareRc9(mode) {
  const rc9Dir = process.env.RC9_BASELINE_DIR;
  if (!rc9Dir || !existsSync(path.join(rc9Dir, 'summary.json'))) {
    return { skipped: true };
  }
  const rc9 = JSON.parse(readFileSync(path.join(rc9Dir, 'summary.json'), 'utf8'));
  const actual = summary.runs[mode];
  const baseline = rc9.runs.rc9;
  let matches = 0;
  let total = 0;
  const diffs = [];
  for (const expected of baseline.steps) {
    const current = actual.steps.find(s => s.num === expected.num);
    if (!current) continue;
    total++;
    const before = JSON.parse(readFileSync(path.join(rc9Dir, baseline.artifactDir ?? 'rc9', expected.filename), 'utf8'));
    const afterFile = path.join(output, mode, current.filename);
    const after = existsSync(afterFile) ? JSON.parse(readFileSync(afterFile, 'utf8')) : null;
    const ok = Boolean(after) && equal(after.result ?? after.error, before.result ?? before.error);
    if (ok) matches++; else diffs.push({ num: expected.num, tool: expected.tool });
  }
  return { matches, total, diffs };
}

try {
  if (await runMode('cold')) {
    summary.coldSnapshot = await snapshot(true);
    saveSummary();
    await runMode('warm');
    summary.warmSnapshot = await snapshot(false);
    const { integrity, walBytes: coldWal, ...expected } = summary.coldSnapshot;
    const { walBytes: warmWal, ...actual } = summary.warmSnapshot;
    assert.deepEqual(actual, expected, 'Warm run changed the published SQLite snapshot');
    summary.unchangedSnapshot = true;
    summary.rc9Comparison = {
      cold: compareRc9('cold'),
      warm: compareRc9('warm'),
    };
  }
} catch (error) {
  summary.issues.push({ message: error.message, stack: error.stack });
} finally {
  saveSummary();
}
console.log('=== SUMMARY ===');
for (const mode of ['cold', 'warm']) {
  const r = summary.runs[mode];
  if (!r) continue;
  console.log(mode, {
    readyMs: r.ready?.elapsedMs,
    sequenceMs: r.sequenceMs,
    peakWsReadyGB: +(r.memory?.ready?.windowsPeakWorkingSet / 1e9).toFixed(3),
    peakWsGB: +(r.memory?.lifetime?.windowsPeakWorkingSet / 1e9).toFixed(3),
    peakPrivateGB: +(r.memory?.lifetime?.maxPrivateBytes / 1e9).toFixed(3),
    passed: r.steps.filter(s => s.status === 'pass').length,
    rc9: summary.rc9Comparison?.[mode],
  });
}
console.log('Snapshot:', summary.coldSnapshot ? {
  docs: summary.coldSnapshot.docs,
  complete: summary.coldSnapshot.complete,
  integrity: summary.coldSnapshot.integrity,
  verified: summary.coldSnapshot.verifiedExists,
  sizeGB: +(summary.coldSnapshot.bytes / 1e9).toFixed(3),
  unchangedAfterWarm: summary.unchangedSnapshot,
} : null);
console.log('Issues:', summary.issues);
if (summary.issues.length || !summary.unchangedSnapshot || summary.rc9Comparison?.cold?.matches !== 24 || summary.rc9Comparison?.warm?.matches !== 24) {
  process.exitCode = 1;
}
