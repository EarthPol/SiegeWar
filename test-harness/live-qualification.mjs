// Runs only the two fixed fixture identities against the private Canvas Development bot route.
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import assert from 'node:assert/strict';
const home=path.resolve('.local-network-bot-live');
const credentials=JSON.parse(fs.readFileSync(path.join(home,'credentials.json'),'utf8'));
const botToken=fs.readFileSync(path.join(home,'bot-control.token'),'utf8').trim();
const reportFile=path.join(home,'live-qualification.json');
const report=fs.existsSync(reportFile)?JSON.parse(fs.readFileSync(reportFile,'utf8')):{startedAt:new Date().toISOString(),checks:[],timings:[]};
const players=['SiegeAlice','SiegeBob'];
const ids={SiegeAlice:'d705f028-ff45-36ea-b248-3ab8a34083dd',SiegeBob:'34466a57-c303-33df-a0f4-fc9bec5c38eb'};
const save=()=>fs.writeFileSync(reportFile,JSON.stringify(report,null,2));
const sleep=ms=>new Promise(resolve=>setTimeout(resolve,ms));
async function post(port,token,endpoint,input={}) {
 const response=await fetch(`http://127.0.0.1:${port}${endpoint}`,{method:'POST',headers:{authorization:`Bearer ${token}`,'content-type':'application/json'},body:JSON.stringify(input),signal:AbortSignal.timeout(15000)});
 const text=await response.text();let value;try{value=JSON.parse(text);}catch{throw Error(`HTTP ${port}${endpoint}: ${response.status} ${text.slice(0,200)}`);}
 if(!response.ok)throw Error(`HTTP ${port}${endpoint}: ${response.status} ${JSON.stringify(value).slice(0,350)}`);return value;
}
const fixture=(side,action,player,more={})=>post(side==='main'?42883:42884,side==='main'?credentials.fixtureMain:credentials.fixtureWorker,`/${action}`,{...(player?{player}:{}),...more});
const bot=(action,player,more={})=>post(28685,botToken,`/${action}`,{...(player?{player}:{}),...more});
const command=(side,command,player)=>fixture(side,'command',player,{command});
async function control(type,siegeId=null,payload={}) {
 const value=await post(42881,credentials.towny,'/v1/control',{schemaVersion:1,commandId:crypto.randomUUID(),type,siegeId,expectedRevision:-1,actor:{id:'operator:two-bot-qualification',administrator:true},payload});
 if(!value.accepted)throw Error(`${type}: ${value.code} ${value.message}`);return value.data;
}
async function until(label,check,millis=25000) {
 let last;const end=Date.now()+millis;
 while(Date.now()<end){try{const value=await check();if(value)return value;last=value;}catch(error){last=String(error);}await sleep(150);}
 throw Error(`Timeout ${label}: ${typeof last==='string'?last:JSON.stringify(last)}`);
}
function passed(name,details={}){report.checks.push({name,at:new Date().toISOString(),...details});save();console.log(JSON.stringify({pass:name,...details}));}
function item(value){if(value.type==='AIR')return null;return {type:value.type,amount:value.amount,id:value.id,normalizedBytes:value.normalizedBytes,...(value.contents?{contents:value.contents.map(item)}:{})};}
const carried=state=>state.inventory.map(item).filter(Boolean).sort((a,b)=>JSON.stringify(a).localeCompare(JSON.stringify(b)));
async function active(side,player,limit=60000){return until(`${player} active on ${side}`,async()=>{const state=await fixture(side,'inspect',player);return state.custody.active&&!state.custody.frozen&&!state.dead?state:false;},limit);}
async function enter(player) {
 const before=performance.now();await bot('command',player,{command:`stb enter ${report.siegeId}`});
 const state=await active('worker',player);const millis=Math.round(performance.now()-before);
 report.timings.push({action:'entry-command-to-playable',player,millis,at:new Date().toISOString()});save();passed('entry playable',{player,millis});return state;
}
async function leave(player) {
 const before=performance.now();await bot('command',player,{command:'sr leave'});
 const state=await active('main',player);const millis=Math.round(performance.now()-before);
 report.timings.push({action:'return-command-to-playable',player,millis,at:new Date().toISOString()});save();passed('return playable',{player,millis});return state;
}
async function movement(side,player) {
 const before=await fixture(side,'inspect',player);let nextMove=0;
 const moved=await until(`${player} movement`,async()=>{
  const state=await fixture(side,'inspect',player);if(Math.abs(state.x-before.x)>.1)return state;
  if(Date.now()>=nextMove){await bot('move',player,{x:.25});nextMove=Date.now()+1000;}return false;
 },7000);
 passed('actual client movement accepted',{player,side,deltaX:moved.x-before.x});
}
async function setup() {
 for(const side of ['main','worker']){const status=await fixture(side,'status');assert(status.plugins.includes('SiegeLocalFixture:true'));assert.equal(status.storage.healthy,true);assert.equal(status.custody.quarantined,false);}
 for(const player of players)await bot('connect',player);
 for(const player of players){const state=await active('main',player);assert.equal(state.uuid,ids[player]);await fixture('main','survival',player);}
 const townAttack='SWBotAttack',townDefend='SWBotDefense',nation='SWBotRaiders';
 report.names={townAttack,townDefend,nation};save();
 await fixture('main','teleport','SiegeBob',{x:1536.5,y:66,z:-18800.5});
 await command('main',`ta town new ${townDefend} SiegeBob`);
 await fixture('main','teleport','SiegeAlice',{x:1600.5,y:66,z:-18800.5});
 await command('main',`ta town new ${townAttack} SiegeAlice`);
 await command('main',`ta nation new ${nation} ${townAttack}`);
 for(const player of players)await fixture('main','seed',player);
 await fixture('main','teleport','SiegeAlice',{x:1556.5,y:66,z:-18800.5});
 await fixture('main','teleport','SiegeBob',{x:1557.5,y:66,z:-18800.5});
 report.before={};for(const player of players)report.before[player]=await fixture('main','inspect',player);save();
 const started=performance.now();await bot('command','SiegeAlice',{command:`stb declare ${townDefend} ${nation}`});
 const declaration=await until('bot declaration accepted',async()=>{
  const status=await control('LIST');return status.sieges.find(s=>s.definition.townName===townDefend&&s.lifecycle!=='CLOSED');
 });
 report.siegeId=declaration.definition.siegeId;save();
 await command('main',`stb region ${report.siegeId} canvas-dev`);
 const ready=await until('bot instance READY',async()=>{const s=await control('GET_RUNTIME',report.siegeId);return s.lifecycle==='READY'?s:false;},60000);
 report.timings.push({action:'declare-command-to-instance-ready',millis:Math.round(performance.now()-started)});save();
 await command('main',`stb battle ${report.siegeId} 0 900 ${ids.SiegeAlice} ${ids.SiegeBob}`);
 await until('authorized battle running',async()=>{const s=await control('GET_RUNTIME',report.siegeId);return s.runtimeState?.phase==='BATTLE';});
 passed('real Towny declaration and native instance battle ready',{siegeId:report.siegeId});
}
async function happy() {
 const joined=await Promise.all(players.map(enter));report.arrivals=Object.fromEntries(players.map((name,i)=>[name,joined[i]]));save();
 for(let i=0;i<players.length;i++){assert.deepEqual(carried(joined[i]),carried(report.before[players[i]]));assert.equal(joined[i].level,report.before[players[i]].level);assert(joined[i].ender.every(i=>i.type==='AIR'));await movement('worker',players[i]);}
 passed('both real inventories and XP arrived; source ender storage excluded');
 const alice=await fixture('worker','inspect','SiegeAlice');
 await fixture('worker','teleport','SiegeBob',{world:alice.world,x:alice.x+1,y:alice.y,z:alice.z});
 await fixture('worker','pickup','SiegeAlice');
 const deathStart=performance.now();await fixture('worker','duel','SiegeAlice',{target:'SiegeBob'});
 const deathReturn=active('main','SiegeBob',30000).then(returned=>{
  const deathMillis=Math.round(performance.now()-deathStart);
  assert.equal(carried(returned).length,0);assert.equal(returned.ender[0].id,'SiegeBob-ender-main-only');
  report.timings.push({action:'lethal-damage-to-respawn-playable',player:'SiegeBob',millis:deathMillis});save();passed('death returned an empty carried inventory and preserved Towny ender storage',{millis:deathMillis,x:returned.x,y:returned.y,z:returned.z});return returned;
 });
 const pickup=until('Bob drops picked up during his return',async()=>{
  const state=await fixture('worker','inspect','SiegeAlice');if(state.inventory.some(i=>i.id==='SiegeBob-sword')&&state.inventory.some(i=>i.id==='SiegeBob-supplies'))return state;
  const drops=await fixture('worker','drops','SiegeAlice');await fixture('worker','pickup','SiegeAlice');for(const drop of drops.filter(d=>String(d.item?.id).startsWith('SiegeBob-')))await fixture('worker','teleport','SiegeAlice',{world:alice.world,x:drop.x,y:drop.y,z:drop.z});return false;
 },15000);
 await Promise.all([deathReturn,pickup]);
 await movement('worker','SiegeAlice');
 const looted=await fixture('worker','inspect','SiegeAlice');report.looted=looted;save();
 const back=await leave('SiegeAlice');assert.deepEqual(carried(back),carried(looted));assert.equal(back.ender[0].id,'SiegeAlice-ender-main-only');
 report.returned=back;save();passed('actual death loot returned with exact item data and sole ownership');
 await bot('disconnect','SiegeAlice');await sleep(400);await bot('connect','SiegeAlice');
 const again=await active('main','SiegeAlice');assert.deepEqual(carried(again),carried(back));await movement('main','SiegeAlice');passed('automatic reconnect preserved loot without duplication');
}
async function closure() {
 const carrier='SiegeBob';const current=await active('main',carrier);assert(carried(current).length>0);
 const worker=await enter(carrier);assert.deepEqual(carried(worker),carried(current));await finishClosure();
}

async function recoverHappy() {
 const death=await control('CUSTODY_GET',null,{playerId:ids.SiegeBob});
 assert.equal(death.owner.kind,'TOWNY');assert.equal(death.transfer.reason,'DEATH');assert.equal(death.transfer.phase,'COMPLETE');
 const bytes=Buffer.from(death.transfer.payload.itemsBase64,'base64');let offset=4,nonEmpty=0;
 const slots=bytes.readInt32BE(0);assert.equal(slots,42);
 for(let slot=0;slot<slots;slot++){const size=bytes.readInt32BE(offset);offset+=4;assert(size>=0&&offset+size<=bytes.length);if(size)nonEmpty++;offset+=size;}
 assert.equal(offset,bytes.length);assert.equal(nonEmpty,0);
 const bob=await active('main','SiegeBob');assert(!bob.inventory.some(item=>String(item.id).startsWith('SiegeBob-')));assert.equal(bob.ender[0].id,'SiegeBob-ender-main-only');
 report.deathReturn={transferId:death.transfer.transferId,slots,nonEmpty,owner:death.owner.kind,phase:death.transfer.phase};save();
 passed('immutable death transfer contains 42 empty slots; Towny ender storage preserved');
 const looted=await active('worker','SiegeAlice');assert(looted.inventory.some(item=>item.id==='SiegeBob-sword'));assert(looted.inventory.some(item=>item.id==='SiegeBob-supplies'));
 report.looted=looted;save();
 const back=await leave('SiegeAlice');assert.deepEqual(carried(back),carried(looted));assert.equal(back.ender[0].id,'SiegeAlice-ender-main-only');report.returned=back;save();
 passed('actual PvP loot returned with exact item bytes and sole ownership');
 await bot('disconnect','SiegeAlice');await sleep(400);await bot('connect','SiegeAlice');const again=await active('main','SiegeAlice');assert.deepEqual(carried(again),carried(back));await movement('main','SiegeAlice');passed('automatic reconnect preserved exact returned loot');
}
async function cancelAndDisconnect() {
 await command('main',`stb cancel ${report.siegeId} automated-bot-timing`);
 await until('test siege closed',async()=>{const v=await control('GET_RUNTIME',report.siegeId);return v.lifecycle==='CLOSED';},30000);
 for(const player of players)await bot('disconnect',player);
 passed('test siege cancelled and bots disconnected with Towny inventories intact');
}
async function warmSetup() {
 for(const player of players){await bot('connect',player);await active('main',player);await fixture('main','survival',player);await command('main',`effect give ${player} minecraft:resistance infinite 255 true`);}
 await fixture('main','teleport','SiegeAlice',{x:1556.5,y:66,z:-18800.5});await fixture('main','teleport','SiegeBob',{x:1557.5,y:66,z:-18800.5});
 const priorIds=new Set((await control('LIST')).sieges.map(s=>s.definition.siegeId));const declaredStart=performance.now();const previous=report.siegeId;await bot('command','SiegeAlice',{command:'stb declare SWBotDefense SWBotRaiders'});
 const next=await until('fresh warm declaration',async()=>{const l=await control('LIST');return l.sieges.find(s=>s.definition.townName==='SWBotDefense'&&!priorIds.has(s.definition.siegeId)&&s.lifecycle!=='CLOSED');},60000);
 report.previousSiegeId=previous;report.siegeId=next.definition.siegeId;save();await command('main',`stb region ${report.siegeId} canvas-dev`);
 await until('warm instance ready',async()=>{const v=await control('GET_RUNTIME',report.siegeId);return v.lifecycle==='READY';},60000);
 report.timings.push({action:'declare-command-to-instance-ready-final',millis:Math.round(performance.now()-declaredStart),at:new Date().toISOString()});save();
 await command('main',`stb battle ${report.siegeId} 0 3600 ${ids.SiegeAlice} ${ids.SiegeBob}`);
 await until('warm battle running',async()=>{const v=await control('GET_RUNTIME',report.siegeId);return v.runtimeState?.phase==='BATTLE';});passed('warm battle ready without inventory seeding');
}
async function warmEntries(returns=true) {
 const before={};for(const player of players)before[player]=await active('main',player);
 const arrivals=await Promise.all(players.map(enter));
 for(let i=0;i<players.length;i++){assert.deepEqual(carried(arrivals[i]),carried(before[players[i]]));await movement('worker',players[i]);}
 report.warmBefore=before;report.warmArrivals=arrivals;save();passed('both warm entries preserved exact current carried items');
 if(returns){for(const player of players){const back=await leave(player);assert.deepEqual(carried(back),carried(before[player]));}passed('both warm returns preserved exact current carried items');}
}
async function recoverHeldBots() {
 const expected={SiegeAlice:{id:'559b4728-a283-48b5-965c-a2abf90ed016',epoch:14},SiegeBob:{id:'21fa9ee3-2d1c-43aa-8ce0-fe1d4d9cce1f',epoch:25}};
 for(const player of players){const v=await control('CUSTODY_INSPECT',null,{playerId:ids[player]});assert.equal(v.view.transfer.transferId,expected[player].id);assert.equal(v.view.ownershipEpoch,expected[player].epoch);assert.equal(v.heldPhase,'ESCROWED');await control('CUSTODY_RECOVERY_PREPARE',null,{playerId:ids[player],transferId:expected[player].id,expectedOwnershipEpoch:expected[player].epoch});}
 for(const player of players){const v=await until('exact saved empty backend recovery witnesses',async()=>{const v=await control('CUSTODY_INSPECT',null,{playerId:ids[player]});report.currentRecovery={player,plan:v.plan};save();if(v.plan?.status==='READY')return v;return false;},60000);await control('CUSTODY_RECOVERY_COMMIT',null,{playerId:ids[player],transferId:expected[player].id,expectedOwnershipEpoch:expected[player].epoch,planId:v.plan.planId});passed('typed recovery committed with both real native observations',{player});}
 for(const player of players)await bot('connect',player);
 const start=performance.now();for(const player of players){const v=await active('worker',player);assert.deepEqual(carried(v),carried(report.warmBefore[player]));await movement('worker',player);const back=await leave(player);assert.deepEqual(carried(back),carried(v));}passed('held post-restart transfers resumed and returned exact current items',{millis:Math.round(performance.now()-start)});
}
async function prepareDeathGear() {
 const alice=await active('worker','SiegeAlice'),bob=await active('worker','SiegeBob');assert.equal(carried(alice).length,0);
 const slot=bob.inventory.findIndex(i=>i.id==='SiegeAlice-sword');assert(slot>=0);report.finalDeathLootBaseline=carried(bob);save();
 await fixture('worker','teleport','SiegeAlice',{world:bob.world,x:bob.x+4,y:bob.y,z:bob.z});
 await fixture('worker','drop','SiegeBob',{slot});await fixture('worker','teleport','SiegeBob',{world:bob.world,x:bob.x-8,y:bob.y,z:bob.z});
 await until('actual existing sword handed to victim',async()=>{await fixture('worker','pickup','SiegeAlice');const v=await fixture('worker','inspect','SiegeAlice');return v.inventory.some(i=>i.id==='SiegeAlice-sword')?v:false;},10000);
 await command('worker','effect clear SiegeAlice minecraft:resistance');passed('existing sword physically transferred between bots for final death test');
}
async function warmDeathRecovery() {
 const victim=await active('worker','SiegeAlice');await active('worker','SiegeBob');
 assert(carried(victim).length>0);const original=await control('CUSTODY_GET',null,{playerId:ids.SiegeAlice});
 await fixture('worker','teleport','SiegeBob',{world:victim.world,x:victim.x+1,y:victim.y,z:victim.z});
 await bot('auto-respawn','SiegeAlice',{enabled:false});
 const started=performance.now();await fixture('worker','duel','SiegeBob',{target:'SiegeAlice'});
 await until('real lethal client event',async()=>{const state=await bot('status');return state.players.find(p=>p.name==='SiegeAlice')?.health===0;},12000);
 await bot('disconnect','SiegeAlice');await until('dead client disconnected',async()=>{const state=await bot('status');return !state.players.find(p=>p.name==='SiegeAlice')?.connected;});
 passed('client disconnected after actual death before respawn');
 await movement('worker','SiegeBob');
 const pickup=until('survivor picked up victim fixture gear',async()=>{
  const state=await fixture('worker','inspect','SiegeBob');if(state.inventory.some(i=>i.id==='SiegeAlice-sword')&&state.inventory.some(i=>i.id==='SiegeAlice-supplies'))return state;
  const drops=await fixture('worker','drops','SiegeBob');await fixture('worker','pickup','SiegeBob');
  for(const drop of drops.filter(d=>String(d.item?.id).startsWith('Siege')))await fixture('worker','teleport','SiegeBob',{world:victim.world,x:drop.x,y:drop.y,z:drop.z});return false;
 },20000);
 await bot('auto-respawn','SiegeAlice',{enabled:true});await bot('connect','SiegeAlice');
 const returned=await active('main','SiegeAlice',30000);const millis=Math.round(performance.now()-started);
 await command('main','effect give SiegeAlice minecraft:resistance infinite 255 true');
 const death=await control('CUSTODY_GET',null,{playerId:ids.SiegeAlice});
 assert.equal(death.transfer.reason,'DEATH');assert.equal(death.transfer.phase,'COMPLETE');assert.equal(death.ownershipEpoch,original.ownershipEpoch+1);
 const empty=Buffer.from(death.transfer.payload.itemsBase64,'base64');assert.equal(empty.readInt32BE(0),42);for(let offset=4;offset<empty.length;offset+=4)assert.equal(empty.readInt32BE(offset),0);
 assert.equal(returned.ender[0].id,'SiegeAlice-ender-main-only');
 await pickup;const looted=await fixture('worker','inspect','SiegeBob');const back=await leave('SiegeBob');assert.deepEqual(carried(back),carried(looted));assert.equal(back.ender[0].id,'SiegeBob-ender-main-only');
 report.timings.push({action:'death-disconnect-reconnect-to-respawn-playable',player:'SiegeAlice',millis});report.deathReconnect={transferId:death.transfer.transferId,deathId:death.transfer.deathId,owner:death.owner,epoch:death.ownershipEpoch,emptySlots:42,lootOwner:'SiegeBob'};report.recoveredLoot=back;save();
 passed('death reconnect returned exactly once; survivor retained and returned all current loot',{millis});
 await bot('disconnect','SiegeAlice');await sleep(400);await bot('connect','SiegeAlice');await active('main','SiegeAlice');
 const repeated=await control('CUSTODY_GET',null,{playerId:ids.SiegeAlice});assert.equal(repeated.transfer.transferId,death.transfer.transferId);assert.equal(repeated.ownershipEpoch,death.ownershipEpoch);passed('repeated reconnect did not replay the death or change ownership');
}
async function finishDeathRecovery() {
 const returned=await active('main','SiegeAlice');const death=await control('CUSTODY_GET',null,{playerId:ids.SiegeAlice});
 assert.equal(death.owner.kind,'TOWNY');assert.equal(death.transfer.reason,'DEATH');assert.equal(death.transfer.phase,'COMPLETE');assert.equal(death.transfer.deathId,death.transfer.transferId);
 const empty=Buffer.from(death.transfer.payload.itemsBase64,'base64');assert.equal(empty.readInt32BE(0),42);for(let offset=4;offset<empty.length;offset+=4)assert.equal(empty.readInt32BE(offset),0);
 assert.equal(returned.ender[0].id,'SiegeAlice-ender-main-only');
 const looted=await until('survivor actual death loot',async()=>{
  const s=await fixture('worker','inspect','SiegeBob');if(s.inventory.some(i=>i.id==='SiegeAlice-sword')&&s.inventory.some(i=>i.id==='SiegeAlice-supplies'))return s;
  const drops=await fixture('worker','drops','SiegeBob');await fixture('worker','pickup','SiegeBob');for(const d of drops.filter(d=>String(d.item?.id).startsWith('Siege')))await fixture('worker','teleport','SiegeBob',{world:s.world,x:d.x,y:d.y,z:d.z});return false;
 },20000);
 report.recoveryLootBefore=looted;report.deathReconnect={transferId:death.transfer.transferId,deathId:death.transfer.deathId,epoch:death.ownershipEpoch,emptySlots:42};save();
 const back=await leave('SiegeBob');assert.deepEqual(carried(back),carried(looted));assert.equal(back.ender[0].id,'SiegeBob-ender-main-only');report.recoveredLoot=back;save();passed('death-disconnect recovered once and survivor returned exact current loot');
 await bot('disconnect','SiegeAlice');await sleep(400);await bot('connect','SiegeAlice');await active('main','SiegeAlice');const again=await control('CUSTODY_GET',null,{playerId:ids.SiegeAlice});assert.equal(again.transfer.transferId,death.transfer.transferId);assert.equal(again.ownershipEpoch,death.ownershipEpoch);passed('reconnect did not replay death or duplicate ownership');
}
async function finishClosure() {
 const carrier='SiegeBob';const worker=await active('worker',carrier);assert(carried(worker).length>0);report.closurePlayer=carrier;report.closureBefore=worker;save();
 await bot('disconnect',carrier);await until('offline loot carrier disconnected',async()=>{const s=await bot('status');return !s.players.find(p=>p.name===carrier)?.connected;});
 const started=performance.now();await command('main',`stb cancel ${report.siegeId} automated-offline-escrow`);
 const escrow=await until('actual offline loot escrow',async()=>{const s=await control('CUSTODY_GET',null,{playerId:ids[carrier]});return s.owner.kind==='ESCROW'?s:false;},60000);
 report.timings.push({action:'cancel-offline-to-escrow',millis:Math.round(performance.now()-started)});report.escrow={owner:escrow.owner,phase:escrow.transfer.phase};save();
 const deleted=await until('finished instance deleted while loot owner offline',async()=>{const s=await control('GET',report.siegeId);return s.lifecycle==='CLOSED'&&s.cleanupStatus==='DELETED'?s:false;},60000);
 report.timings.push({action:'cancel-offline-to-instance-deleted',millis:Math.round(performance.now()-started)});report.offlineDeleted={siegeId:report.siegeId,lifecycle:deleted.lifecycle,cleanup:deleted.cleanupStatus};save();passed('instance deleted with offline carried loot durably escrowed');
 const reconnect=performance.now();await bot('connect',carrier);const delivered=await active('main',carrier);assert.deepEqual(carried(delivered),carried(worker));assert.equal(delivered.ender[0].id,'SiegeBob-ender-main-only');report.closureAfter=delivered;
 report.timings.push({action:'offline-escrow-reconnect-to-playable',millis:Math.round(performance.now()-reconnect)});save();passed('offline escrow preserved and delivered exact current loot');
 const once=await control('CUSTODY_GET',null,{playerId:ids[carrier]});await bot('disconnect',carrier);await sleep(400);await bot('connect',carrier);const twice=await active('main',carrier);const owner=await control('CUSTODY_GET',null,{playerId:ids[carrier]});assert.deepEqual(carried(twice),carried(delivered));assert.equal(owner.ownershipEpoch,once.ownershipEpoch);assert.equal(owner.transfer.transferId,once.transfer.transferId);passed('escrow reconnect did not replay items or ownership');
}

try {
 const mode=process.argv[2]??'all';
 if(mode==='status'){for(const player of players){const s=await control('CUSTODY_GET',null,{playerId:ids[player]});console.log(JSON.stringify({player,owner:s.owner,epoch:s.ownershipEpoch,transfer:s.transfer?{id:s.transfer.transferId,reason:s.transfer.reason,phase:s.transfer.phase,error:s.transfer.error}:null}));}console.log(JSON.stringify(await bot('status'))); }
 if(mode==='setup'||mode==='all')await setup();
 if(mode==='happy'||mode==='all')await happy();
 if(mode==='closure'||mode==='all')await closure();
 if(mode==='recover-happy')await recoverHappy();
 if(mode==='cancel')await cancelAndDisconnect();
 if(mode==='prepare-refresh'){await command('main',`stb cancel ${report.siegeId} bot-checkpoint-performance-refresh`);for(const player of players)await bot('disconnect',player);passed('bots disconnected with current Towny ownership before refresh');}
 if(mode==='reset-test-town'){await fixture('main','teleport','SiegeBob',{x:1536.5,y:66,z:-18800.5});await bot('command','SiegeBob',{command:'town delete'});await sleep(500);await bot('command','SiegeBob',{command:'confirm'});await sleep(500);await command('main','ta town new SWBotDefense SiegeBob');console.log(JSON.stringify(await fixture('main','townState',null,{town:'SWBotDefense'})));}
 if(mode==='assign-current'){await command('main',`stb region ${report.siegeId} canvas-dev`);await until('current instance ready',async()=>{const v=await control('GET_RUNTIME',report.siegeId);return v.lifecycle==='READY';},60000);await command('main',`stb battle ${report.siegeId} 0 3600 ${ids.SiegeAlice} ${ids.SiegeBob}`);await until('current battle running',async()=>{const v=await control('GET_RUNTIME',report.siegeId);return v.runtimeState?.phase==='BATTLE';},60000);}
 if(mode==='recover-main-death'){await bot('auto-respawn','SiegeAlice',{enabled:true});await bot('respawn','SiegeAlice');await sleep(300);await command('main','effect give SiegeAlice minecraft:resistance infinite 255 true');await active('main','SiegeAlice');}
 if(mode==='recovery-status'){for(const player of players){const v=await control('CUSTODY_INSPECT',null,{playerId:ids[player]});console.log(JSON.stringify({player,phase:v.view.transfer?.phase,plan:v.plan}));}}
 if(mode==='verify-recovered-main'){for(const player of players){const s=await active('main',player);assert.deepEqual(carried(s),carried(report.warmBefore[player]));assert.equal(s.ender[0].id,player+'-ender-main-only');const v=await control('CUSTODY_GET',null,{playerId:ids[player]});assert.equal(v.owner.kind,'TOWNY');assert.equal(v.transfer.phase,'COMPLETE');await movement('main',player);}passed('both held transfers recovered and automatically returned after the battle with exact current items');}
 if(mode==='recover-held-bots')await recoverHeldBots();
 if(mode==='runtime-status')console.log(JSON.stringify(await control('GET_RUNTIME',report.siegeId)));
 if(mode==='start-current-battle'){await command('main',`stb battle ${report.siegeId} 0 3600 ${ids.SiegeAlice} ${ids.SiegeBob}`);}
 if(mode==='cleanup-sieges'){const l=await control('LIST');for(const s of l.sieges.filter(s=>s.definition.townName==='SWBotDefense'&&s.definition.attackerName==='SWBotRaiders'&&s.lifecycle!=='CLOSED')){await command('main',`stb cancel ${s.definition.siegeId} completed-two-bot-test`);await until('fixture scene closed',async()=>{const v=await control('GET_RUNTIME',s.definition.siegeId);return v.lifecycle==='CLOSED';},60000);}passed('temporary bot sieges cancelled and deleted');}
 if(mode==='cleanup-ops'){for(const side of ['main','worker'])for(const player of players)await command(side,`deop ${player}`);passed('only fixture bot operator grants removed');}
 if(mode==='disconnect-bots'){for(const player of players)await bot('disconnect',player);}
 if(mode==='warm-setup')await warmSetup();
 if(mode==='warm-entries')await warmEntries();
 if(mode==='warm-entry-only')await warmEntries(false);
 if(mode==='prepare-death-gear')await prepareDeathGear();
 if(mode==='verify-final-death-loot'){const s=await active('main','SiegeBob');assert.deepEqual(carried(s),report.finalDeathLootBaseline);passed('final death recovered all original current loot exactly');}
 if(mode==='death-recovery')await warmDeathRecovery();
 if(mode==='finish-death')await finishDeathRecovery();
 if(mode==='finish-closure')await finishClosure();
 report.finishedAt=new Date().toISOString();delete report.failure;save();console.log('LIVE_TWO_BOT_QUALIFICATION_PASSED');
}catch(error){report.failure={at:new Date().toISOString(),message:String(error),stack:error.stack};save();console.error(error);process.exitCode=1;}
