import {spawn,spawnSync} from 'node:child_process';
import {existsSync, readFileSync, writeFileSync, mkdtempSync,readdirSync,statSync,openSync,closeSync} from 'node:fs';
import path from 'node:path';
import {pathToFileURL} from 'node:url';
import {createServer} from 'node:net';
import assert from 'node:assert/strict';
const [jar,base,workspace]=process.argv.slice(2);
const dir=mkdtempSync(path.join(base,'http-'));
const cache=path.join(dir,'cache');
console.log('Smoke directory',dir);
const sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function probe(label,flag){
  const s=createServer();await new Promise(r=>s.listen(0,'127.0.0.1',r));
  const port=s.address().port;await new Promise(r=>s.close(r));
  const url='http://127.0.0.1:'+port+'/mcp',fd=openSync(path.join(dir,label+'.log'),'w');
  const bin=path.join(process.env.JAVA_HOME,'bin');
  const p=spawn(path.join(bin,'java.exe'),['-Xmx1200m','-Dserver.address=127.0.0.1','-Dserver.port='+port,'-Dapp.platform-context.enabled=false','-jar',jar,'mcp','--protocol','streamable',...(flag?['--persistent-cache']:[])],{cwd:dir,env:{...process.env,BSL_REFERENCE_CACHE_DIR:cache},stdio:['ignore',fd,fd],windowsHide:true});
  const ended=new Promise(r=>p.on('exit',r));closeSync(fd);
  let id=0;const headers={'Content-Type':'application/json',Accept:'application/json, text/event-stream'};
  async function rpc(method,params,notify=false){
    const msg={jsonrpc:'2.0',method,params};if(!notify)msg.id=++id;
    const res=await fetch(url,{method:'POST',headers,body:JSON.stringify(msg),signal:AbortSignal.timeout(60000)});
    if(res.headers.has('Mcp-Session-Id'))headers['Mcp-Session-Id']=res.headers.get('Mcp-Session-Id');
    const body=await res.text();assert(res.ok,'HTTP '+res.status+' '+body);
    if(notify)return;
    const x=res.headers.get('content-type')?.includes('event-stream')?body.split(/\r?\n/).filter(l=>l.startsWith('data:')).map(l=>JSON.parse(l.slice(5))).find(m=>m.id===id):JSON.parse(body);
    assert(x && !x.error,JSON.stringify(x));return x.result;
  }
  try{
    let init;
    for(let i=0;i<100;i++){
      if(p.exitCode!==null)throw Error('exit '+p.exitCode);
      try {init=await rpc('initialize',{protocolVersion:'2025-11-25',capabilities:{},clientInfo:{name:'basic',version:'1'}});break;}catch(e){if(e.cause?.code!=='ECONNREFUSED')throw e;await sleep(500);}
    }
    assert(init);headers['MCP-Protocol-Version']=init.protocolVersion;
    await rpc('notifications/initialized',{},true);
    const reg=await rpc('tools/call',{name:'register_workspace_folder',arguments:{path:pathToFileURL(workspace).href,name:'TestBSL'}});
    assert(!reg.isError,JSON.stringify(reg));
    const file=path.join(workspace,'Documents','Поступление','Ext','ManagerModule.bsl');
    const symbols=await rpc('tools/call',{name:'document_symbols',arguments:{file}});
    assert(!symbols.isError && JSON.stringify(symbols).includes('ОбработкаПолученияФормы'),JSON.stringify(symbols));
    console.log(label,'OK');
  }catch(e){
    const dump=spawnSync(path.join(bin,'jcmd.exe'),[String(p.pid),'Thread.print'],{encoding:'utf8',timeout:10000,windowsHide:true});
    writeFileSync(path.join(dir,label+'.threads'),dump.stdout||'');
    console.error(readFileSync(path.join(dir,label+'.log'),'utf8').slice(-4000));throw e;
  }finally{p.kill();await ended;}
}
await probe('memory',false);assert(!existsSync(cache));
await probe('cold',true);
const db=path.join(cache,readdirSync(cache)[0],'references.sqlite');assert(existsSync(db));
await probe('warm',true);
assert(/reused 2 documents/.test(readFileSync(path.join(dir,'warm.log'),'utf8')),'expected 2 reused documents');
const mtime=statSync(db).mtimeMs;await probe('memory-with-cache',false);assert.equal(statSync(db).mtimeMs,mtime);
console.log('checked',db);