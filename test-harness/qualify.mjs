import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import assert from 'node:assert/strict';
import settings from './settings.cjs';
import {createRequire} from 'node:module';
const require=createRequire(import.meta.url);
const {repo,home,assetHome,port}=settings;
const secret=JSON.parse(fs.readFileSync(path.join(home,'secrets.json'),'utf8'));
const evidenceFile=path.join(home,'qualification.json');
const evidence=fs.existsSync(evidenceFile)?JSON.parse(fs.readFileSync(evidenceFile,'utf8')):{startedAt:new Date().toISOString(),checks:[]};
const save=()=>fs.writeFileSync(evidenceFile,JSON.stringify(evidence,null,2));
const sleep=ms=>new Promise(resolve=>setTimeout(resolve,ms));
async function post(basePort,endpoint,payload={}){const response=await fetch(`http://127.0.0.1:${port(basePort)}${endpoint}`,{method:'POST',headers:{authorization:`Bearer ${secret.fixture}`,'content-type':'application/json'},body:JSON.stringify(payload),signal:AbortSignal.timeout(45000)});const data=await response.json();if(!response.ok)throw Error(`${port(basePort)}${endpoint}: ${JSON.stringify(data)}`);return data;}
const fixture=(backend,action,player,more={})=>post(backend==='main'?28083:28084,`/${action}`,{player,...more});
const command=(backend,command,player)=>fixture(backend,'command',player,{command});
async function control(type,siegeId=null,payload={}){const response=await fetch(`http://127.0.0.1:${port(28081)}/v1/control`,{method:'POST',headers:{authorization:`Bearer ${secret.towny}`,'content-type':'application/json'},body:JSON.stringify({schemaVersion:1,commandId:crypto.randomUUID(),type,siegeId,expectedRevision:-1,actor:{id:'local-qualification',administrator:true},payload}),signal:AbortSignal.timeout(10000)});const data=await response.json();if(!data.accepted)throw Error(`Control ${type}: ${data.code} ${data.message}`);return data.data;}
async function until(label,fn,timeout=90000){let last;const end=Date.now()+timeout;while(Date.now()<end){try{last=await fn();if(last){console.log(`PASS ${label}`);return last;}}catch(error){last=String(error);}await sleep(500);}throw Error(`Timed out ${label}; last=${JSON.stringify(last)}`);}
function checked(name,details={}){evidence.checks.push({name,completedAt:new Date().toISOString(),...details});save();console.log(`VERIFIED ${name}`);}
function canonical(item){if(item.type==='AIR')return item;const result={type:item.type,amount:item.amount,id:item.id,normalizedBytes:item.normalizedBytes};if(item.contents)result.contents=item.contents.map(canonical);return result;}
function carried(state){return state.inventory.filter(item=>item.type!=='AIR').map(canonical).sort((left,right)=>left.id.localeCompare(right.id));}
async function active(backend,player){return until(`${player} active on ${backend}`,async()=>{const state=await fixture(backend,'inspect',player);return state.custody.active&&!state.dead?state:false;});}
async function enter(player){await command('main',`stb enter ${evidence.siegeId}`,player);return active('worker',player);}
async function leave(player){await command('worker','sr leave',player);return active('main',player);}

async function setup(resume=false){
    await until('Towny fixture backend enabled',async()=>{const status=await post(28083,'/status');return status.plugins.includes('SiegeTownyBridge:true')&&status.plugins.includes('Towny:true');});
    await until('Worker fixture backend enabled',async()=>{const status=await post(28084,'/status');return status.plugins.includes('SiegeRuntime:true');});
    for(const player of ['SiegeAlice','SiegeBob','SiegeDefender'])await post(28085,'/connect',{player});
    for(const player of ['SiegeAlice','SiegeBob','SiegeDefender'])await active('main',player);
    if(!resume){
        await fixture('main','teleport','SiegeDefender',{x:8.5,y:-60,z:8.5});
        await command('main','ta town new Defense SiegeDefender');
        await fixture('main','teleport','SiegeAlice',{x:512.5,y:-60,z:8.5});
        await command('main','ta town new Attack SiegeAlice');
        await command('main','ta nation new Raiders Attack');
        await command('main','ta town Attack add SiegeBob');
        await fixture('main','seed','SiegeAlice');await fixture('main','seed','SiegeBob');
    }
    await fixture('main','chest','SiegeAlice');await fixture('main','withdraw','SiegeAlice');
    await fixture('main','bed','SiegeBob');
    await fixture('main','teleport','SiegeAlice',{x:20.5,y:-60,z:8.5});
    await fixture('main','teleport','SiegeBob',{x:21.5,y:-60,z:8.5});
    evidence.beforeAlice=await fixture('main','inspect','SiegeAlice');evidence.beforeBob=await fixture('main','inspect','SiegeBob');evidence.sourceChest=await fixture('main','chestState','SiegeAlice');save();
    assert(evidence.beforeAlice.inventory.some(item=>item.id==='SiegeAlice-withdrawal'&&item.amount===13));
    await command('main','stb declare Defense Raiders','SiegeAlice');
    const declaration=await until('real Towny declaration',async()=>{const list=await control('LIST');return list.sieges.find(siege=>siege.definition.townName==='Defense');});
    evidence.siegeId=declaration.definition.siegeId;save();
    await command('main',`stb region ${evidence.siegeId} eu`);
    const ready=await until('snapshot provisioned and runtime ready',async()=>{const siege=await control('GET',evidence.siegeId);return siege.lifecycle==='READY'?siege:false;},150000);
    evidence.snapshot=ready.definition.snapshot;save();checked('Towny declaration snapshot and administrator region provisioned',{siegeId:evidence.siegeId});
}

async function happy(){
    await active('main','SiegeAlice');await active('main','SiegeBob');
    const alice=await enter('SiegeAlice');assert.deepEqual(carried(alice),carried(evidence.beforeAlice));assert.equal(alice.level,evidence.beforeAlice.level);assert.equal(alice.exp,evidence.beforeAlice.exp);assert(alice.ender.every(item=>item.type==='AIR'));checked('Nested NBT, enchanted damaged gear, armor/offhand and XP entered real worker');
    const copiedChest=await fixture('worker','chestState','SiegeAlice');assert(copiedChest.every(item=>item.type==='AIR'));checked('Copied snapshot storage was emptied before real inventory admission');
    const bob=await enter('SiegeBob');assert.deepEqual(carried(bob),carried(evidence.beforeBob));
    // chestState may move Alice to the fixture chest at Y=66. Observe from Bob's level,
    // far enough away to keep the items on the ground until they have been counted.
    await fixture('worker','teleport','SiegeAlice',{world:bob.world,x:bob.x+6,y:bob.y,z:bob.z});
    const expectedDrops=carried(bob);
    const expectedIds=new Set(expectedDrops.map(item=>item.id));
    const bobDrops=async()=> (await fixture('worker','drops','SiegeAlice')).filter(drop=>expectedIds.has(drop.item.id));
    await fixture('worker','kill','SiegeBob');
    await post(28085,'/respawn',{player:'SiegeBob'});
    const deadReturn=await active('main','SiegeBob');assert.equal(carried(deadReturn).length,0);assert(deadReturn.x>=5&&deadReturn.x<=11&&deadReturn.y>=64&&deadReturn.y<68&&deadReturn.z>=5&&deadReturn.z<=11);assert.equal(deadReturn.ender[0].id,'SiegeBob-ender-main-only');checked('Death carried losses and normal main bed respawn',{x:deadReturn.x,y:deadReturn.y,z:deadReturn.z});
    const drops=await until('Bob death drops are visible from the worker death site',async()=>{
        const observed=await bobDrops();return observed.length>=expectedDrops.length?observed:false;
    });
    assert.deepEqual(carried({inventory:drops.map(drop=>drop.item)}),expectedDrops);
    assert.equal(new Set(drops.map(drop=>drop.uuid)).size,expectedDrops.length);
    for(const drop of drops){
        await fixture('worker','teleport','SiegeAlice',{world:alice.world,x:drop.x,y:drop.y,z:drop.z});
        await fixture('worker','pickup','SiegeAlice');
        await sleep(300);
    }
    const looted=await until('Alice picked up imported Bob death loot',async()=>{
        const state=await fixture('worker','inspect','SiegeAlice');
        return state.inventory.filter(item=>expectedIds.has(item.id)).length>=expectedDrops.length?state:false;
    });
    assert.deepEqual(carried({inventory:looted.inventory.filter(item=>expectedIds.has(item.id))}),expectedDrops);
    assert.equal((await bobDrops()).length,0);
    const returned=await leave('SiegeAlice');assert.deepEqual(carried(returned),carried(looted));assert.equal(returned.level,looted.level);assert.equal(returned.exp,looted.exp);assert.equal(returned.totalExperience,looted.totalExperience);assert.equal(returned.ender[0].id,'SiegeAlice-ender-main-only');assert.deepEqual(await fixture('main','chestState','SiegeAlice'),evidence.sourceChest);evidence.returnedAlice=returned;save();checked('Voluntary return brought current imported loot and preserved main ender storage and source chest');
    await post(28085,'/disconnect',{player:'SiegeAlice'});await sleep(500);await post(28085,'/connect',{player:'SiegeAlice'});const reconnect=await active('main','SiegeAlice');assert.deepEqual(carried(reconnect),carried(returned));checked('Reconnect preserved sole main inventory ownership');
}

async function declareOnly(){
    await until('Towny fixture backend enabled',async()=>Boolean(await post(28083,'/status')));
    for(const player of ['SiegeAlice','SiegeBob','SiegeDefender'])await post(28085,'/connect',{player});
    for(const player of ['SiegeAlice','SiegeBob','SiegeDefender'])await active('main',player);
    await command('main','stb declare Defense Raiders','SiegeAlice');
    const declaration=await until('real Towny declaration',async()=>{const list=await control('LIST');return list.sieges.find(siege=>siege.definition.townName==='Defense');});
    evidence.siegeId=declaration.definition.siegeId;save();
    await command('main',`stb region ${evidence.siegeId} eu`);
    const ready=await until('snapshot provisioned and runtime ready',async()=>{const siege=await control('GET',evidence.siegeId);return siege.lifecycle==='READY'?siege:false;},150000);
    evidence.snapshot=ready.definition.snapshot;save();checked('Towny declaration snapshot and administrator region provisioned',{siegeId:evidence.siegeId});
}

async function outage(){
    const original=await enter('SiegeAlice');
    await post(28082,'/kill',{target:'coordinator'});await sleep(500);
    await command('worker','sr leave','SiegeAlice');await sleep(1500);
    const held=await fixture('worker','inspect','SiegeAlice');assert.deepEqual(carried(held),carried(original));checked('Coordinator outage retained current source inventory');
    await post(28082,'/start',{target:'coordinator'});await until('coordinator restarted',async()=>Boolean(await control('GET',evidence.siegeId)));
    await active('worker','SiegeAlice');const returned=await leave('SiegeAlice');assert.deepEqual(carried(returned),carried(original));checked('Coordinator restart recovered transfer without duplicated or restored entry gear');
}

async function stageCrash(){
    const bob=await active('main','SiegeBob');assert.equal(carried(bob).length,0);assert.equal(bob.ender[0].id,'SiegeBob-ender-main-only');
    await command('main','minecraft:item replace entity SiegeBob hotbar.0 from entity SiegeBob enderchest.0');
    await command('main','minecraft:item replace entity SiegeBob enderchest.0 with minecraft:air');
    const prepared=await fixture('main','inspect','SiegeBob');assert.equal(prepared.inventory[0].id,'SiegeBob-ender-main-only');assert.equal(prepared.inventory[0].amount,7);assert(prepared.ender.every(item=>item.type==='AIR'));
    const worker=await enter('SiegeBob');assert.deepEqual(carried(worker),carried(prepared));
    evidence.crashBaseline=worker;evidence.crashOwnership=await control('CUSTODY_GET',null,{playerId:worker.uuid});save();checked('Crash scenario staged only existing main ender supplies with exact worker NBT');
}

async function verifyRefresh(){
    await until('Refreshed main backend enabled',async()=>{const status=await post(28083,'/status');return status.plugins.includes('SiegeTownyBridge:true');});
    await until('Refreshed worker backend enabled',async()=>{const status=await post(28084,'/status');return status.plugins.includes('SiegeRuntime:true');});
    for(const player of ['SiegeAlice','SiegeBob','SiegeDefender'])await post(28085,'/connect',{player});
    const alice=await active('main','SiegeAlice');assert.deepEqual(carried(alice),carried(evidence.returnedAlice));
    const bob=await active('worker','SiegeBob');assert.deepEqual(carried(bob),carried(evidence.crashBaseline));
    checked('Clean backend restart retained current main loot and worker supplies with exact NBT');
}

async function verifyMain(){
    const status=await until('Final pinned main backend enabled',async()=>{const state=await post(28083,'/status');return state.plugins.includes('SiegeTownyBridge:true')?state:false;});assert.equal(status.storage.healthy,true);assert.equal(status.custody.quarantined,false);
    await post(28085,'/connect',{player:'SiegeAlice'});const alice=await active('main','SiegeAlice');assert.deepEqual(carried(alice),carried(evidence.returnedAlice));assert.equal(alice.ender[0].id,'SiegeAlice-ender-main-only');assert.deepEqual(await fixture('main','chestState','SiegeAlice'),evidence.sourceChest);checked('Final pinned provider main restart retained current loot, source chest and ender storage');
}

async function crash(){
    const before=await active('worker','SiegeBob');assert.deepEqual(carried(before),carried(evidence.crashBaseline));
    const ownership=await control('CUSTODY_GET',null,{playerId:before.uuid});
    await post(28082,'/kill',{target:'worker'});
    await until('Worker process stopped',async()=>{try{await post(28084,'/status');return false;}catch{return true;}});
    await sleep(700);await post(28082,'/start',{target:'worker'});
    const status=await until('Worker restarted after hard crash',async()=>{const state=await post(28084,'/status');return state.plugins.includes('SiegeRuntime:true')?state:false;});
    const after=await control('CUSTODY_GET',null,{playerId:before.uuid});assert.equal(after.ownershipEpoch,ownership.ownershipEpoch);assert.deepEqual(after.owner,ownership.owner);
    const nbt=require(path.join(assetHome,'npm','node_modules','prismarine-nbt'));
    const disk=async backend=>{const properties=fs.readFileSync(path.join(home,backend,'server.properties'),'utf8');const world=/^level-name=(.+)$/m.exec(properties)?.[1].trim();if(!world||world.includes('/')||world.includes('\\'))throw Error('Invalid disposable playerdata world');return nbt.simplify((await nbt.parse(fs.readFileSync(path.join(home,backend,world,'playerdata',`${before.uuid}.dat`)))).parsed);};
    const source=await disk('main');const destination=await disk('worker');
    assert.equal((source.Inventory??[]).length,0);assert.equal(destination.Inventory.length,1);assert.equal(destination.Inventory[0].id,'minecraft:netherite_ingot');assert.equal(destination.Inventory[0].count,7);
    evidence.crashDisk={sourceInventory:source.Inventory,destinationInventory:destination.Inventory,ownership:after,status};save();
    if(status.custody.quarantined){checked('Unclean worker crash preserved sole durable supplies and fenced backend pending storage reconciliation');}
    else {await post(28085,'/connect',{player:'SiegeBob'});const recovered=await active('worker','SiegeBob');assert.deepEqual(carried(recovered),carried(before));checked('Verified storage proof recovered sole worker inventory after hard crash');}
}

try {
    const mode=process.argv[2]??'all';
    if(mode==='setup'||mode==='all')await setup();
    if(mode==='resume-setup')await setup(true);
    if(mode==='declare-only')await declareOnly();
    if(mode==='happy'||mode==='all')await happy();
    if(mode==='outage'||mode==='all')await outage();
    if(mode==='stage-crash')await stageCrash();
    if(mode==='verify-refresh')await verifyRefresh();
    if(mode==='verify-main')await verifyMain();
    if(mode==='crash')await crash();
    evidence.finishedAt=new Date().toISOString();if(evidence.failure){evidence.failureHistory??=[];evidence.failureHistory.push(evidence.failure);delete evidence.failure;}save();console.log(`Qualification evidence saved to ${evidenceFile}`);
}catch(error){evidence.failure={at:new Date().toISOString(),error:String(error)};save();throw error;}
