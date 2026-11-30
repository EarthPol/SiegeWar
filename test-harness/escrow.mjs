// Actual offline inventory custody, independent of the disposable siege after commit.
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import assert from 'node:assert/strict';
import {createRequire} from 'node:module';
import {spawn} from 'node:child_process';
import settings from './settings.cjs';
const {repo,home,assetHome,port}=settings;
if(!['.local-network-escrow','.local-network-escrow-fault','.local-network-canvas','.local-network-canvas-discard'].includes(path.basename(home)))throw Error('Escrow qualification requires its own fresh test namespace');
const require=createRequire(import.meta.url);
const nbt=require(path.join(assetHome,'npm','node_modules','prismarine-nbt'));
const secrets=JSON.parse(fs.readFileSync(path.join(home,'secrets.json'),'utf8'));
const setup=JSON.parse(fs.readFileSync(path.join(home,'qualification.json'),'utf8'));
const file=path.join(home,'escrow.json');
const evidence=fs.existsSync(file)?JSON.parse(fs.readFileSync(file,'utf8')):{siegeId:setup.siegeId,startedAt:new Date().toISOString(),checks:[]};
assert.equal(evidence.siegeId,setup.siegeId);
const save=()=>fs.writeFileSync(file,JSON.stringify(evidence,null,2));
const sleep=ms=>new Promise(resolve=>setTimeout(resolve,ms));
const worldName=`siege_${evidence.siegeId}`;
function levelDirectory(backend){const text=fs.readFileSync(path.join(home,backend,'server.properties'),'utf8');const level=/^level-name=(.+)$/m.exec(text)?.[1].trim();if(!level||level.includes('/')||level.includes('\\'))throw Error('Invalid disposable level name');return path.join(home,backend,level);}
const canvas=['.local-network-canvas','.local-network-canvas-discard'].includes(path.basename(home));
const worldDirectory=canvas?path.join(levelDirectory('worker'),'dimensions','minecraft',worldName):path.join(home,'worker',worldName);
const instanceFile=path.join(home,'worker','plugins','SiegeRuntime','instances',`${evidence.siegeId}.json`);
function instance(){const envelope=JSON.parse(fs.readFileSync(instanceFile,'utf8'));const payload=Buffer.from(envelope.payload,'base64');assert.equal(crypto.createHash('sha256').update(payload).digest('hex'),envelope.checksum);return JSON.parse(payload);}
async function post(base,endpoint,body={}){const response=await fetch(`http://127.0.0.1:${port(base)}${endpoint}`,{method:'POST',headers:{authorization:`Bearer ${secrets.fixture}`,'content-type':'application/json'},body:JSON.stringify(body),signal:AbortSignal.timeout(45000)});const result=await response.json();if(!response.ok)throw Error(`${endpoint}: ${JSON.stringify(result)}`);return result;}
const fixture=(backend,action,player,more={})=>post(backend==='main'?28083:28084,`/${action}`,{player,...more});
const command=(backend,command,player)=>fixture(backend,'command',player,{command});
async function control(type,payload={}){const response=await fetch(`http://127.0.0.1:${port(28081)}/v1/control`,{method:'POST',headers:{authorization:`Bearer ${secrets.towny}`,'content-type':'application/json'},body:JSON.stringify({schemaVersion:1,commandId:crypto.randomUUID(),type,siegeId:type==='CUSTODY_GET'?null:evidence.siegeId,expectedRevision:-1,actor:{id:'local-offline-escrow',administrator:true},payload}),signal:AbortSignal.timeout(10000)});const result=await response.json();if(!result.accepted)throw Error(`${type}: ${result.code} ${result.message}`);return result.data;}
async function until(label,fn,timeout=90000){let last;const end=Date.now()+timeout;while(Date.now()<end){try{last=await fn();if(last){console.log(`PASS ${label}`);return last;}}catch(error){last=String(error);}await sleep(500);}throw Error(`Timed out ${label}; last=${JSON.stringify(last)}`);}
function checked(name,details={}){evidence.checks.push({name,completedAt:new Date().toISOString(),...details});save();console.log(`VERIFIED ${name}`);}
function carried(state){return state.inventory.filter(item=>item.type!=='AIR').map(item=>({type:item.type,amount:item.amount,id:item.id,normalizedBytes:item.normalizedBytes})).sort((a,b)=>a.id.localeCompare(b.id));}
async function active(backend,player){return until(`${player} active on ${backend}`,async()=>{const state=await fixture(backend,'inspect',player);return state.custody.active&&!state.dead?state:false;});}
function playerFile(backend){return path.join(levelDirectory(backend),...(canvas?['players','data']:['playerdata']),`${evidence.current.uuid}.dat`);}
async function disk(backend){return nbt.simplify((await nbt.parse(fs.readFileSync(playerFile(backend)))).parsed);}
async function healthy(backend){const status=await until(`${backend} enabled and healthy`,async()=>{const value=await post(backend==='main'?28083:28084,'/status');return value.plugins.includes(backend==='main'?'SiegeTownyBridge:true':'SiegeRuntime:true')?value:false;},150000);assert.equal(status.storage.healthy,true);assert.equal(status.custody.quarantined,false);return status;}

async function stage(){
    if(evidence.current)throw Error('Escrow assets already staged; never reseed an active test');
    const siege=await control('GET');assert.equal(siege.lifecycle,'READY');assert.equal(siege.definition.rules.requiredBattleSessions,1);
    await command('main',`stb enter ${evidence.siegeId}`,'SiegeBob');let bob=await active('worker','SiegeBob');assert.deepEqual(carried(bob),carried(setup.beforeBob));
    bob=await fixture('worker','stash','SiegeBob',{slot:bob.inventory.findIndex(item=>item.id==='SiegeBob-pearls')});
    bob=await fixture('worker','drop','SiegeBob',{slot:bob.inventory.findIndex(item=>item.id==='SiegeBob-offhand')});
    evidence.leftChest=await fixture('worker','chestState','SiegeBob');evidence.leftDrops=await fixture('worker','drops','SiegeBob');assert(evidence.leftChest.some(item=>item.id==='SiegeBob-pearls'));assert(evidence.leftDrops.some(drop=>drop.item.id==='SiegeBob-offhand'));
    evidence.current=bob;save();assert.notDeepEqual(carried(bob),carried(setup.beforeBob));
    await post(28085,'/disconnect',{player:'SiegeBob'});await until('Bob offline with actual worker gear',async()=>!(await post(28084,'/status')).players.includes('SiegeBob'));
    evidence.beforeOwner=await control('CUSTODY_GET',{playerId:bob.uuid});assert.equal(evidence.beforeOwner.owner.kind,'WORKER');evidence.beforeDiskHash=crypto.createHash('sha256').update(fs.readFileSync(playerFile('worker'))).digest('hex');const saved=await disk('worker');assert.equal(saved.XpLevel,bob.level);assert.equal(saved.XpTotal,bob.totalExperience);assert(saved.Inventory.length>0);save();checked('Imported nested gear and XP saved offline after leaving different actual items in chest and ground');
}

async function stageSupplies(){
    if(path.basename(home)!=='.local-network-canvas'||evidence.current)throw Error('Canvas existing-supplies stage requires fresh evidence');
    const world=(await post(28084,'/status')).worldDetails.find(value=>value.name===worldName);assert(world);assert.equal(world.key,`minecraft:${worldName}`);assert.equal(path.resolve(world.directory),path.resolve(worldDirectory));evidence.nativeWorldDirectory=world.directory;save();
    const before=await active('main','SiegeBob');assert.equal(carried(before).length,0);assert.equal(before.ender[0].id,'SiegeBob-ender-main-only');assert.equal(before.ender[0].amount,7);
    await fixture('main','enderCarry','SiegeBob');await fixture('main','teleport','SiegeBob',{x:21.5,y:-60,z:8.5});
    const source=await active('main','SiegeBob');assert.equal(source.inventory[0].amount,7);assert(source.ender.every(item=>item.type==='AIR'));evidence.expectedEnder=source.ender;save();
    await command('main',`stb enter ${evidence.siegeId}`,'SiegeBob');let current=await active('worker','SiegeBob');assert.deepEqual(carried(current),carried(source));current=await fixture('worker','stash','SiegeBob',{slot:0,amount:2});assert.equal(current.inventory[0].amount,5);evidence.leftChest=await fixture('worker','chestState','SiegeBob');assert(evidence.leftChest.some(item=>item.id==='SiegeBob-ender-main-only'&&item.amount===2));evidence.current=current;save();
    await post(28085,'/disconnect',{player:'SiegeBob'});await until('Canvas Bob offline with five existing supplies',async()=>!(await post(28084,'/status')).players.includes('SiegeBob'));evidence.beforeOwner=await control('CUSTODY_GET',{playerId:current.uuid});assert.equal(evidence.beforeOwner.owner.kind,'WORKER');evidence.beforeDiskHash=crypto.createHash('sha256').update(fs.readFileSync(playerFile('worker'))).digest('hex');save();checked('Canvas imported seven actual main supplies, stored two and saved only five carried supplies offline');
}

async function finish(){
    assert(evidence.current);assert.equal(instance().state.phase,'PREPARATION');await command('main',`stb battle ${evidence.siegeId} 4 14`);
    await until('Authorized final battle started',async()=>instance().state.phase==='BATTLE');await post(28082,'/kill',{target:'coordinator'});
    await until('Offline-owner siege reached terminal during coordinator outage',async()=>instance().state.phase==='RETURN_ONLY',45000);
    assert.equal(crypto.createHash('sha256').update(fs.readFileSync(playerFile('worker'))).digest('hex'),evidence.beforeDiskHash);assert(fs.existsSync(worldDirectory));assert(!(await post(28084,'/status')).players.includes('SiegeBob'));checked('Unavailable coordinator prevented offline drain and world deletion at the terminal boundary');
}

async function escrow(){
    await post(28082,'/start',{target:'coordinator'});
    const owner=await until('Offline current inventory committed to durable escrow',async()=>{const value=await control('CUSTODY_GET',{playerId:evidence.current.uuid});return value.owner.kind==='ESCROW'?value:false;});
    assert.equal(owner.ownershipEpoch,evidence.beforeOwner.ownershipEpoch+1);assert.equal(owner.transfer.reason,'CLOSURE_RETURN');assert.equal(owner.transfer.phase,'ESCROWED');assert.equal(owner.transfer.source.kind,'WORKER');assert.equal(owner.transfer.destination.kind,'TOWNY');assert(owner.transfer.payload.itemsBase64.length>0);
    const source=await disk('worker');assert.equal((source.Inventory??[]).length,0);assert.equal(source.XpLevel,0);assert.equal(source.XpTotal,0);
    const closed=await until('World deleted while escrow owner stays offline',async()=>{const siege=await control('GET');return siege.lifecycle==='CLOSED'&&siege.cleanupStatus==='DELETED'?siege:false;});assert.equal(instance().provisioning,'DELETED');assert(!fs.existsSync(worldDirectory));assert(!(await post(28084,'/status')).players.includes('SiegeBob'));
    evidence.escrowOwner=owner;evidence.closed=closed;save();checked('Positive source drain transferred custody into escrow and allowed world/chest/drop deletion before reconnect');
}

async function refreshBeforeEscrow(){
    assert.equal(instance().state.phase,'RETURN_ONLY');assert.equal(crypto.createHash('sha256').update(fs.readFileSync(playerFile('worker'))).digest('hex'),evidence.beforeDiskHash);
    await new Promise((resolve,reject)=>{const child=spawn(process.execPath,['test-harness/refresh.mjs','main','worker'],{cwd:repo,env:process.env,stdio:'inherit',windowsHide:true});child.on('error',reject);child.on('exit',code=>code===0?resolve():reject(Error(`Backend refresh exited ${code}`)));});
    await healthy('main');await healthy('worker');assert.equal(instance().state.phase,'RETURN_ONLY');assert.equal(crypto.createHash('sha256').update(fs.readFileSync(playerFile('worker'))).digest('hex'),evidence.beforeDiskHash);checked('Final backend artifacts preserved terminal offline source bytes before escrow');
}

async function restart(){
    assert(evidence.escrowOwner);for(const target of ['main','worker'])await post(28082,'/console',{target,command:'stop'});
    await until('Both backends stopped cleanly',async()=>{const status=await post(28082,'/status');return status.main.exitCode===0&&status.worker.exitCode===0;});
    await post(28082,'/kill',{target:'coordinator'});await until('Coordinator stopped before durable restart',async()=>{const state=(await post(28082,'/status')).coordinator;return state.exitCode!==null||state.signalCode!==null;});await post(28082,'/start',{target:'coordinator'});for(const target of ['main','worker'])await post(28082,'/start',{target});
    await healthy('main');await healthy('worker');const owner=await control('CUSTODY_GET',{playerId:evidence.current.uuid});assert.deepEqual(owner,evidence.escrowOwner);assert.equal(instance().provisioning,'DELETED');assert(!fs.existsSync(worldDirectory));
    await post(28082,'/console',{target:'worker',command:'stop'});await until('Source worker stopped before any return delivery',async()=>(await post(28082,'/status')).worker.exitCode===0);checked('Coordinator and both backend restarts preserved escrow; source worker then stopped permanently');
}

async function deliver(){
    const worker=(await post(28082,'/status')).worker;assert.equal(worker.exitCode,0);await post(28085,'/connect',{player:'SiegeBob'});const returned=await active('main','SiegeBob');assert.deepEqual(carried(returned),carried(evidence.current));assert.equal(returned.level,evidence.current.level);assert.equal(returned.exp,evidence.current.exp);assert.equal(returned.totalExperience,evidence.current.totalExperience);if(evidence.expectedEnder)assert.deepEqual(returned.ender,evidence.expectedEnder);else assert.equal(returned.ender[0].id,'SiegeBob-ender-main-only');assert(Math.abs(returned.x-setup.beforeBob.x)<3&&Math.abs(returned.y-setup.beforeBob.y)<3&&Math.abs(returned.z-setup.beforeBob.z)<3);
    const owner=await until('Main activated escrow exactly once',async()=>{const value=await control('CUSTODY_GET',{playerId:returned.uuid});return value.owner.kind==='TOWNY'&&value.transfer.phase==='COMPLETE'?value:false;});assert.equal(owner.ownershipEpoch,evidence.escrowOwner.ownershipEpoch+1);assert.equal(owner.transfer.reason,'CLOSURE_RETURN');assert.equal(owner.transfer.transferId,evidence.escrowOwner.transfer.transferId);assert.equal(((await disk('worker')).Inventory??[]).length,0);
    evidence.returned=returned;evidence.deliveredOwner=owner;save();checked('Offline escrow delivered exact current gear, nested items and XP at normal main departure with worker unavailable');
    await post(28085,'/disconnect',{player:'SiegeBob'});await sleep(500);await post(28085,'/connect',{player:'SiegeBob'});const reconnected=await active('main','SiegeBob');assert.deepEqual(carried(reconnected),carried(returned));assert.equal(reconnected.totalExperience,returned.totalExperience);const after=await control('CUSTODY_GET',{playerId:returned.uuid});assert.equal(after.ownershipEpoch,owner.ownershipEpoch);assert.equal(after.transfer.transferId,owner.transfer.transferId);assert(!fs.existsSync(worldDirectory));assert.deepEqual((await control('GET')).results,evidence.closed.results);if(path.basename(home)==='.local-network-canvas'){await post(28085,'/connect',{player:'SiegeAlice'});const alice=await active('main','SiegeAlice');assert.deepEqual(carried(alice),carried(setup.returnedAlice));assert.equal(alice.ender[0].id,'SiegeAlice-ender-main-only');evidence.finalAlice=alice;save();}checked('Reconnect retained one inventory and stable completed epoch without recreating discarded items');
}

async function discard() {
    assert(evidence.escrowOwner && evidence.closed);
    const worker = (await post(28082, '/status')).worker;
    assert.equal(worker.exitCode, 0);
    assert(!(await post(28083, '/status')).players.includes('SiegeBob'));
    const playerId = evidence.current.uuid;
    const {transferId} = evidence.escrowOwner.transfer;
    const ownershipEpoch = evidence.escrowOwner.ownershipEpoch;
    const original = await control('CUSTODY_INSPECT', {playerId});
    assert.equal(original.view.owner.kind, 'ESCROW');
    assert.equal(original.view.transfer.phase, 'ESCROWED');
    assert.match(original.payloadFingerprint, /^[a-f0-9]{64}$/);

    const before = await disk('main');
    assert.equal((before.Inventory ?? []).length, 0);
    assert((before.EnderItems ?? []).length > 0, 'Test requires actual ender storage to preserve');
    const payloadPath = path.join(home, 'coordinator', 'data', 'custody-payloads', transferId + '.json');
    assert(fs.existsSync(payloadPath));

    await command('main', `stb custody discard-prepare ${playerId} ${transferId} ${ownershipEpoch} ${original.payloadFingerprint} Fixture discard`);
    const waitProof = async label => until(label, async () => {
        const value = await control('CUSTODY_INSPECT', {playerId});
        if (!value.plan || value.plan.status !== 'READY') return false;
        assert.equal(value.plan.proofs[0].journalStage, 'DISCARD_READY');
        assert.equal(value.plan.proofs[0].payloadFingerprint, original.payloadFingerprint);
        return value;
    });
    const first = await waitProof('Towny proved the exact native offline drain');
    assert.equal(first.view.owner.kind, 'ESCROW');
    assert.equal((await control('CUSTODY_ROUTE', {playerId})).allowed, false);
    assert(fs.existsSync(payloadPath), 'Prepare is nondestructive');
    await command('main', `stb custody discard-abort ${playerId} ${transferId} ${ownershipEpoch} ${first.plan.planId}`);
    const aborted = await until('Abort reopened the same untouched escrow', async () => {
        const value = await control('CUSTODY_INSPECT', {playerId});
        return value.view.transfer.phase === 'ESCROWED' && value.plan == null ? value : false;
    });
    assert.equal(aborted.view.ownershipEpoch, ownershipEpoch);
    assert.equal(aborted.payloadFingerprint, original.payloadFingerprint);
    assert(fs.existsSync(payloadPath));
    assert.equal((await control('CUSTODY_ROUTE', {playerId})).allowed, true);
    await command('main', `stb custody discard-prepare ${playerId} ${transferId} ${ownershipEpoch} ${original.payloadFingerprint} Fixture discard`);
    const ready = await waitProof('Towny reobserved the same drain for a new discard plan');
    assert.notEqual(ready.plan.planId, first.plan.planId);
    const cmd = `stb custody discard-commit ${playerId} ${transferId} ${ownershipEpoch} ${ready.plan.planId}`;
    await command('main', cmd);

    const terminal = await until('Audited terminal Towny ownership and exact payload removal', async () => {
        const value = await control('CUSTODY_GET', {playerId});
        return value.owner.kind === 'TOWNY' && value.transfer.phase === 'COMPLETE' && !fs.existsSync(payloadPath) ? value : false;
    });
    assert.equal(terminal.ownershipEpoch, ownershipEpoch + 1);
    assert.equal(terminal.transfer.transferId, transferId);
    assert.equal(terminal.transfer.discard.payloadFingerprint, original.payloadFingerprint);
    assert(terminal.transfer.payload == null, "Discarded payload cannot be returned by the coordinator");
    const observed = await disk('main');
    assert.deepEqual(observed.EnderItems, before.EnderItems);
    assert.deepEqual(observed.BukkitValues, before.BukkitValues);
    assert.deepEqual(observed.Pos, before.Pos);
    assert.equal((observed.Inventory ?? []).length, 0);

    await command('main', cmd);
    await post(28085, '/connect', {player:'SiegeBob'});
    const joined = await active('main', 'SiegeBob');
    assert.equal(carried(joined).length, 0);
    assert.equal(joined.totalExperience, 0);
    assert.equal(joined.ender[0].id, 'SiegeBob-ender-main-only');
    await post(28085, '/disconnect', {player:'SiegeBob'});
    await until('Discarded owner logged out', async () => !(await post(28083, '/status')).players.includes('SiegeBob'));
    await post(28085, '/connect', {player:'SiegeBob'});
    const rejoined = await active('main', 'SiegeBob');
    assert.equal(carried(rejoined).length, 0);
    assert.deepEqual(rejoined.ender, joined.ender);
    assert.equal((await control('CUSTODY_GET', {playerId})).ownershipEpoch, terminal.ownershipEpoch);
    evidence.discard = {transferId, ownershipEpoch:terminal.ownershipEpoch, payloadPresent:false,
        nativeReceipt:terminal.transfer.discard.observation.storageReceipt, enderPreserved:true, replayStable:true};
    checked('Exact offline discard preserved unrelated native Towny state and did not import escrow on reconnect');
}

async function faultHeld(){
    if(path.basename(home)!=='.local-network-escrow-fault')throw Error('Fault hold check requires the dedicated fault namespace');
    const status=await post(28084,'/status');assert.equal(status.custody.quarantined,true);const owner=await control('CUSTODY_GET',{playerId:evidence.current.uuid});assert.equal(owner.owner.kind,'WORKER');assert.equal(owner.ownershipEpoch,evidence.beforeOwner.ownershipEpoch);assert.equal(crypto.createHash('sha256').update(fs.readFileSync(playerFile('worker'))).digest('hex'),evidence.beforeDiskHash);assert(fs.existsSync(worldDirectory));assert(fs.existsSync(path.join(home,'worker','plugins','SiegeRuntime','storage-checkpoints','FAULT')));checked('Releasing native file denial did not release source custody, change saved items or clear quarantine');
}

try{const mode=process.argv[2]??'all';if(mode==='stage'||mode==='all')await stage();if(mode==='stage-supplies')await stageSupplies();if(mode==='finish'||mode==='all')await finish();if(mode==='refresh')await refreshBeforeEscrow();if(mode==='escrow'||mode==='all')await escrow();if(mode==='restart'||mode==='all')await restart();if(mode==='deliver'||mode==='all')await deliver();if(mode==='discard')await discard();if(mode==='fault-held')await faultHeld();evidence.finishedAt=new Date().toISOString();delete evidence.failure;save();}
catch(error){evidence.failure={at:new Date().toISOString(),error:String(error)};save();throw error;}
