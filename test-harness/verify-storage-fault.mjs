// Stop/restart only the disposable main backend owned by network.mjs, after storage-fault.ps1.
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';

const local=path.resolve(path.dirname(fileURLToPath(import.meta.url)),'../.local-network');
const secret=JSON.parse(fs.readFileSync(path.join(local,'secrets.json'),'utf8')).fixture;
const evidenceFile=path.join(local,'storage-fault.json');
const evidence=JSON.parse(fs.readFileSync(evidenceFile,'utf8'));
const store=path.join(local,'main/plugins/SiegeTownyBridge/storage-checkpoints');
const marker=()=>crypto.createHash('sha256').update(fs.readFileSync(path.join(store,'FAULT'))).digest('hex').toUpperCase();
const head=()=>fs.readFileSync(path.join(store,'HEAD'),'utf8').trim();
const unchanged=()=>{assert.equal(marker(),evidence.faultSha256);assert.equal(head(),evidence.head);};
async function post(port,action,body={}) {
    const result=await fetch(`http://127.0.0.1:${port}/${action}`,{method:'POST',headers:{authorization:`Bearer ${secret}`,'content-type':'application/json'},body:JSON.stringify(body),signal:AbortSignal.timeout(45000)});
    const value=await result.json();assert(result.ok,`Disposable controller ${action} rejected request`);return value;
}
async function exitOfMain() {
    const end=Date.now()+45000;
    while(Date.now()<end) {
        const state=await post(28082,'status');
        if(state.main.exitCode!==null)return state.main.exitCode;
        await new Promise(resolve=>setTimeout(resolve,500));
    }
    throw Error('Disposable main did not exit within 45 seconds');
}

assert(evidence.backendQuarantined&&evidence.persistentFault,'Run the real write-fault scenario first');
await post(28083,'command',{command:'minecraft:save-all flush'});
assert((await post(28083,'inspect',{player:evidence.player})).custody.quarantined);
unchanged();evidence.laterSuccessfulSaveStayedQuarantined=true;

// These controller actions address the already launched disposable child, never an arbitrary PID.
await post(28082,'console',{target:'main',command:'stop'});
await exitOfMain();
const log=path.join(local,'main/harness.log');
const logOffset=fs.statSync(log).size;
await post(28082,'start',{target:'main'});
assert.notEqual(await exitOfMain(),0,'Changed faulted storage unexpectedly started');
assert(fs.readFileSync(log).subarray(logOffset).toString('utf8').includes('Previous storage fault requires exact checkpoint evidence before backend startup'),'Startup failed for a reason other than the expected storage proof refusal');
unchanged();
let listening=false;
try {await fetch('http://127.0.0.1:28083/status',{method:'POST',headers:{authorization:`Bearer ${secret}`},signal:AbortSignal.timeout(1000)});listening=true;}catch{}
assert(!listening,'Faulted backend started its fixture listener');
evidence.faultAndHeadUnchangedAfterRestart=true;
evidence.startupRefusedBeforeListening=true;
fs.writeFileSync(evidenceFile,JSON.stringify(evidence,null,2));
console.log('PASS sticky storage fault after release, unchanged HEAD, and refused main restart.');
