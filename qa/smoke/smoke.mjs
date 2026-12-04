import { spawn } from 'node:child_process';
import { createInterface } from 'node:readline';
import { mkdirSync, mkdtempSync, readdirSync, writeFileSync, existsSync, statSync } from 'node:fs';
import path from 'node:path';
import assert from 'node:assert/strict';
const [jar,base,workspace]=process.argv.slice(2);
const run=mkdtempSync(path.join(base,'smoke-'));
const cache=path.join(run,'cache');
const file=path.join(workspace,'Documents','Поступление','Ext','ManagerModule.bsl');
async function probe(label, enabled){
  const flags=enabled ? ['--persistent-cache'] : [];
  const p=spawn(path.join(process.env.JAVA_HOME,'bin','java.exe'),
    ['-Xmx1200m','-Dapp.platform-context.enabled=false','-Dapp.telemetry.enabled=false','-jar',jar,'mcp',...flags],
    {cwd:run,env:{...process.env,BSL_REFERENCE_CACHE_DIR:cache},windowsHide:true});
  let log='',tail='',responses=new Map(),counter=0;
  p.stderr.on('data',c=>log+=c);
  const ended=new Promise(resolve=>p.on('exit',(code,signal)=>resolve({code,signal})));
  const output=createInterface({input:p.stdout});
  output.on('line',line=>{
    tail+=line+'\n';
    try {const x=JSON.parse(line);responses.get(x.id)?.(x);}catch{}
  });
  function send(msg){p.stdin.write(JSON.stringify({jsonrpc:'2.0',...msg})+'\n');}
  async function rpc(method,params){
    const id=++counter;
    let timer;
    try {
      const ready=new Promise(resolve=>responses.set(id,resolve));
      send({id,method,params});
      const x=await Promise.race([ready,ended.then(v=>{throw Error('process exit '+JSON.stringify(v));}),
        new Promise((_,reject)=>timer=setTimeout(()=>reject(Error('timeout '+method)),90000))]);
      assert(!x.error,JSON.stringify(x.error)); return x.result;
    }finally{clearTimeout(timer);responses.delete(id);}
  }
  try{
    await rpc('initialize',{protocolVersion:'2025-11-25',capabilities:{},clientInfo:{name:'basic-cache-check',version:'1'}});
    send({method:'notifications/initialized',params:{}});
    const register=await rpc('tools/call',{name:'register_workspace_folder',arguments:{path:workspace,name:'TestBSL'}});
    assert(!register.isError,JSON.stringify(register));
    const symbols=await rpc('tools/call',{name:'document_symbols',arguments:{file}});
    assert(!symbols.isError,JSON.stringify(symbols));
    assert(JSON.stringify(symbols).includes('ОбработкаПолученияФормы'));
    console.log(label,'OK');
  } catch(e){console.error(label,(log+'\n'+tail).slice(-6500));throw e;}
  finally{
    p.stdin.end();const stop=setTimeout(()=>p.kill(),6500);await ended;clearTimeout(stop);
    writeFileSync(path.join(run,label+'.log'),log+'\n'+tail);
  }
}
await probe('memory',false);
assert(!existsSync(cache));
await probe('cold',true);
const db=path.join(cache,readdirSync(cache)[0],'references.sqlite');
assert(statSync(db).size>0);
await probe('warm',true);
const mtime=statSync(db).mtimeMs;
await probe('memory-with-cache',false);
assert.equal(statSync(db).mtimeMs,mtime);
console.log('cache:',db,'size:',statSync(db).size);
