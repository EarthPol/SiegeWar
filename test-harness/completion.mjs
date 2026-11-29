// Step 5 qualification: use only the fresh isolated namespace, never prior fault evidence.
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import settings from './settings.cjs';
const {repo,home,port}=settings;
if(path.basename(home)!=='.local-network-step5')throw Error('Completion qualification requires SIEGE_TEST_HOME=.local-network-step5');
const secrets=JSON.parse(fs.readFileSync(path.join(home,'secrets.json'),'utf8'));
const setup=JSON.parse(fs.readFileSync(path.join(home,'qualification.json'),'utf8'));
const file=path.join(home,'completion.json');
const evidence=fs.existsSync(file)?JSON.parse(fs.readFileSync(file,'utf8')):{siegeId:setup.siegeId,startedAt:new Date().toISOString(),checks:[]};
assert.equal(evidence.siegeId,setup.siegeId);
const save=()=>fs.writeFileSync(file,JSON.stringify(evidence,null,2));
const sleep=ms=>new Promise(resolve=>setTimeout(resolve,ms));
const instanceFile=path.join(home,'worker','plugins','SiegeRuntime','instances',`${evidence.siegeId}.json`);
const worldName=`siege_${evidence.siegeId}`;
const worldDirectory=path.join(home,'worker',worldName);
function instance(){const envelope=JSON.parse(fs.readFileSync(instanceFile,'utf8'));const bytes=Buffer.from(envelope.payload,'base64');assert.equal(crypto.createHash('sha256').update(bytes).digest('hex'),envelope.checksum);return JSON.parse(bytes.toString('utf8'));}
async function post(base,endpoint,body={}){const response=await fetch(`http://127.0.0.1:${port(base)}${endpoint}`,{method:'POST',headers:{authorization:`Bearer ${secrets.fixture}`,'content-type':'application/json'},body:JSON.stringify(body),signal:AbortSignal.timeout(45000)});const value=await response.json();if(!response.ok)throw Error(`${endpoint}: ${JSON.stringify(value)}`);return value;}
const fixture=(backend,action,player,more={})=>post(backend==='main'?28083:28084,`/${action}`,{player,...more});
const command=(backend,command,player)=>fixture(backend,'command',player,{command});
async function control(type,payload={},allowReject=false){const response=await fetch(`http://127.0.0.1:${port(28081)}/v1/control`,{method:'POST',headers:{authorization:`Bearer ${secrets.towny}`,'content-type':'application/json'},body:JSON.stringify({schemaVersion:1,commandId:crypto.randomUUID(),type,siegeId:type==='CUSTODY_GET'?null:evidence.siegeId,expectedRevision:-1,actor:{id:'local-completion-qualification',administrator:true},payload}),signal:AbortSignal.timeout(10000)});const value=await response.json();if(!value.accepted&&!allowReject)throw Error(`${type}: ${value.code} ${value.message}`);return allowReject?value:value.data;}
async function until(label,fn,timeout=90000){let last;const end=Date.now()+timeout;while(Date.now()<end){try{last=await fn();if(last){console.log(`PASS ${label}`);return last;}}catch(error){last=String(error);}await sleep(500);}throw Error(`Timed out ${label}; last=${JSON.stringify(last)}`);}
function checked(name,details={}){evidence.checks.push({name,completedAt:new Date().toISOString(),...details});save();console.log(`VERIFIED ${name}`);}
function carried(state){return state.inventory.filter(item=>item.type!=='AIR').map(item=>({type:item.type,amount:item.amount,id:item.id,normalizedBytes:item.normalizedBytes})).sort((a,b)=>a.id.localeCompare(b.id));}
async function active(backend,player){return until(`${player} active on ${backend}`,async()=>{const state=await fixture(backend,'inspect',player);return state.custody.active&&!state.dead?state:false;});}
async function enter(player){await command('main',`stb enter ${evidence.siegeId}`,player);return active('worker',player);}
async function refreshWorker(){await new Promise((resolve,reject)=>{const child=spawn(process.execPath,['test-harness/refresh.mjs','worker'],{cwd:repo,env:process.env,stdio:'inherit',windowsHide:true});child.on('error',reject);child.on('exit',code=>code===0?resolve():reject(Error(`Worker refresh exited ${code}`)));});}

async function stage(){
    if(evidence.staged)throw Error('Stage already completed; use finish or verify without reseeding assets');
    const view=await control('GET');assert.equal(view.lifecycle,'READY');assert.equal(view.definition.rules.requiredBattleSessions,1);
    let alice=await enter('SiegeAlice');const bob=await enter('SiegeBob');
    assert.deepEqual(carried(alice),carried(setup.beforeAlice));assert.deepEqual(carried(bob),carried(setup.beforeBob));
    const stashSlot=alice.inventory.findIndex(item=>item.id==='SiegeAlice-pearls');assert(stashSlot>=0);alice=await fixture('worker','stash','SiegeAlice',{slot:stashSlot});
    const dropSlot=alice.inventory.findIndex(item=>item.id==='SiegeAlice-withdrawal');assert(dropSlot>=0);alice=await fixture('worker','drop','SiegeAlice',{slot:dropSlot});
    evidence.leftChest=await fixture('worker','chestState','SiegeAlice');evidence.leftDrops=await fixture('worker','drops','SiegeAlice');
    assert(evidence.leftChest.some(item=>item.id==='SiegeAlice-pearls'&&item.amount===5));assert(evidence.leftDrops.some(drop=>drop.item.id==='SiegeAlice-withdrawal'&&drop.item.amount===13));
    evidence.carriedAlice=alice;evidence.carriedBob=bob;save();
    await post(28085,'/disconnect',{player:'SiegeBob'});
    await until('Bob offline while worker retains custody',async()=>!(await post(28084,'/status')).players.includes('SiegeBob'));
    const ownership=await control('CUSTODY_GET',{playerId:bob.uuid});assert.equal(ownership.owner.kind,'WORKER');
    evidence.staged=true;save();checked('Imported assets split into retained carried gear, instance chest and ground drops; offline ownership retained');
}

async function finish(){
    assert(evidence.staged);assert.equal(instance().state.phase,'PREPARATION');
    await command('main',`stb battle ${evidence.siegeId} 4 14`);
    await until('Authorized final battle started',async()=>instance().state.phase==='BATTLE');
    await post(28082,'/kill',{target:'coordinator'});
    await until('Battle completed independently during coordinator outage',async()=>instance().state.phase==='RETURN_ONLY',45000);
    const held=await fixture('worker','inspect','SiegeAlice');assert.deepEqual(carried(held),carried(evidence.carriedAlice));assert(fs.existsSync(worldDirectory));
    checked('Terminal battle during coordinator outage preserved carried gear and retained the instance');
    await post(28082,'/start',{target:'coordinator'});
    const alice=await active('main','SiegeAlice');assert.deepEqual(carried(alice),carried(evidence.carriedAlice));assert.equal(alice.ender[0].id,'SiegeAlice-ender-main-only');
    const pending=await until('Settlement applied while offline custody blocks deletion',async()=>{const view=await control('GET');return view.lifecycle==='OUTCOME_RECORDED'&&view.settlement?.status==='APPLIED'&&view.cleanupStatus==='DRAINING'?view:false;});
    const bobOwner=await control('CUSTODY_GET',{playerId:evidence.carriedBob.uuid});assert.equal(bobOwner.owner.kind,'WORKER');assert(fs.existsSync(worldDirectory));assert.equal(instance().provisioning,'READY');
    evidence.outcomeId=pending.settlement.outcomeId;evidence.results=pending.results;evidence.returnedAlice=alice;save();checked('Online current inventory returned; offline worker owner kept settled siege DRAINING');
}

async function drain(){
    assert(evidence.outcomeId);
    await post(28085,'/connect',{player:'SiegeBob'});const bob=await active('main','SiegeBob');assert.deepEqual(carried(bob),carried(evidence.carriedBob));assert.equal(bob.ender[0].id,'SiegeBob-ender-main-only');
    const closed=await until('Returned final owner allowed CLOSED and DELETED',async()=>{const view=await control('GET');return view.lifecycle==='CLOSED'&&view.cleanupStatus==='DELETED'?view:false;});
    assert.equal(instance().provisioning,'DELETED');assert(!fs.existsSync(worldDirectory));assert(!(await post(28084,'/status')).worlds.includes(worldName));assert.deepEqual(closed.results,evidence.results);assert.equal(closed.settlement.outcomeId,evidence.outcomeId);
    evidence.closed=closed;evidence.returnedBob=bob;save();checked('Offline carried inventory returned before world, retained chest items and ground drops were permanently deleted');
}

async function refreshPending(){
    assert(evidence.outcomeId);assert.equal(instance().provisioning,'READY');
    const properties=fs.readFileSync(path.join(home,'worker','server.properties'),'utf8');const level=/^level-name=(.+)$/m.exec(properties)?.[1].trim();if(!level||level.includes('/')||level.includes('\\'))throw Error('Invalid fixture level name');
    const bobFile=path.join(home,'worker',level,'playerdata',`${evidence.carriedBob.uuid}.dat`);const hash=()=>crypto.createHash('sha256').update(fs.readFileSync(bobFile)).digest('hex');const before=hash();const owner=await control('CUSTODY_GET',{playerId:evidence.carriedBob.uuid});
    await refreshWorker();
    const restarted=await until('Worker refreshed while offline owner remains held',async()=>{const state=await post(28084,'/status');return state.plugins.includes('SiegeRuntime:true')?state:false;},150000);assert.equal(restarted.custody.quarantined,false);assert.equal(restarted.storage.healthy,true);assert.equal(hash(),before);
    const after=await control('CUSTODY_GET',{playerId:evidence.carriedBob.uuid});assert.deepEqual(after.owner,owner.owner);assert.equal(after.ownershipEpoch,owner.ownershipEpoch);assert.equal(instance().provisioning,'READY');assert(fs.existsSync(worldDirectory));assert.equal((await control('GET')).cleanupStatus,'DRAINING');
    evidence.returnedAlice=await active('main','SiegeAlice');assert.deepEqual(carried(evidence.returnedAlice),carried(evidence.carriedAlice));checked('Clean worker refresh preserved exact offline player-file bytes, owner and epoch while deletion remained blocked');
}

async function verify(installFinal=false){
    assert(evidence.closed);
    if(installFinal)await refreshWorker();
    else{await post(28082,'/console',{target:'worker',command:'stop'});await until('Worker cleanly stopped',async()=>(await post(28082,'/status')).worker.exitCode!==null);await post(28082,'/start',{target:'worker'});}
    const restarted=await until('Worker restarted with deleted tombstone',async()=>{const status=await post(28084,'/status');return status.plugins.includes('SiegeRuntime:true')?status:false;},150000);
    assert.equal(restarted.custody.quarantined,false);assert.equal(restarted.storage.healthy,true);
    assert.equal(instance().provisioning,'DELETED');assert(!fs.existsSync(worldDirectory));assert(!(await post(28084,'/status')).worlds.includes(worldName));
    const closed=await control('GET');assert.equal(closed.lifecycle,'CLOSED');assert.deepEqual(closed.results,evidence.results);assert.equal(closed.settlement.outcomeId,evidence.outcomeId);
    const retry=await control('RETRY',{},true);assert.equal(retry.accepted,false);
    await command('main',`stb enter ${evidence.siegeId}`,'SiegeAlice');await sleep(1500);
    assert.deepEqual(carried(await active('main','SiegeAlice')),carried(evidence.returnedAlice));assert.deepEqual(carried(await active('main','SiegeBob')),carried(evidence.returnedBob));assert(!fs.existsSync(worldDirectory));
    checked('Clean worker restart retained tombstone and historical outcome; retry and player reentry could not recreate discarded world');
}

try{const mode=process.argv[2]??'all';if(mode==='stage'||mode==='all')await stage();if(mode==='finish'||mode==='all')await finish();if(mode==='refresh-pending')await refreshPending();if(mode==='drain'||mode==='all')await drain();if(mode==='verify'||mode==='all'||mode==='verify-final')await verify(mode==='verify-final');evidence.finishedAt=new Date().toISOString();delete evidence.failure;save();}
catch(error){evidence.failure={at:new Date().toISOString(),error:String(error)};save();throw error;}
