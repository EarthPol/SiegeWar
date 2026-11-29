// Cleanly stop only harness-owned backends, install freshly built plugins, and restart them.
import fs from 'node:fs';
import path from 'node:path';
import settings from './settings.cjs';
const {repo,home:local,port}=settings;
const secret=JSON.parse(fs.readFileSync(path.join(local,'secrets.json'),'utf8')).fixture;
const targets=process.argv.slice(2);if(targets.length===0)targets.push('main','worker');if(targets.some(target=>!['main','worker'].includes(target))||new Set(targets).size!==targets.length)throw Error('Select main and/or worker only');
const sleep=ms=>new Promise(resolve=>setTimeout(resolve,ms));
async function control(action,payload){const response=await fetch(`http://127.0.0.1:${port(28082)}/${action}`,{method:'POST',headers:{authorization:`Bearer ${secret}`,'content-type':'application/json'},body:JSON.stringify(payload)});const data=await response.json();if(!response.ok)throw Error(JSON.stringify(data));return data;}
for(const target of targets)await control('console',{target,command:'stop'});
for(const target of targets){let stopped=false;const end=Date.now()+90000;while(Date.now()<end){const status=await control('status',{});if(status[target].exitCode!==null){stopped=true;break;}await sleep(500);}if(!stopped)throw Error(`${target} did not stop; plugin files were not replaced`);const module=target==='main'?'towny-bridge':'runtime';const artifact=target==='main'?'siege-towny-bridge':'siege-runtime';fs.copyFileSync(path.join(repo,module,'target',`${artifact}-0.1.0-SNAPSHOT.jar`),path.join(local,target,'plugins',`${artifact}.jar`));fs.copyFileSync(path.join(repo,'test-harness','paper-fixture','target','siege-paper-fixture-0.1.0-SNAPSHOT.jar'),path.join(local,target,'plugins','siege-local-fixture.jar'));console.log(`${target} refreshed`);await control('start',{target});}
