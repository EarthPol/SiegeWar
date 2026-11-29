// Two fixed test identities over a loopback-only SSH tunnel to the private qualification proxy.
// No human credentials, public offline-mode connection, world physics simulation, or inventory imports.
const fs=require('node:fs');
const path=require('node:path');
const crypto=require('node:crypto');
const http=require('node:http');
const {home,assetHome}=require('./settings.cjs');
if(path.basename(home)!=='.local-network-bot-live')throw Error('Live bots require a fresh .local-network-bot-live namespace');
require('./canvas-protocol.cjs');
const mc=require(path.join(assetHome,'npm/node_modules/minecraft-protocol'));
const NAMES=new Set(['SiegeAlice','SiegeBob']);
const proxyPort=Number(process.env.SIEGE_LIVE_PROXY_PORT??26090);
const controlPort=Number(process.env.SIEGE_LIVE_BOT_PORT??28685);
for(const value of [proxyPort,controlPort])if(!Number.isInteger(value)||value<1024||value>65535)throw Error('Invalid loopback test port');
fs.mkdirSync(home,{recursive:true});
const tokenFile=path.join(home,'bot-control.token');
if(!fs.existsSync(tokenFile))fs.writeFileSync(tokenFile,crypto.randomBytes(32).toString('hex'),{flag:'wx',mode:0o600});
const token=fs.readFileSync(tokenFile,'utf8').trim();
if(token.length<32)throw Error('Invalid private bot controller token');
const evidence=path.join(home,'bot-events.jsonl');
const bots=new Map();
let closing=false;
function event(player,type,data={}){
 const value={at:new Date().toISOString(),monotonicNs:process.hrtime.bigint().toString(),player,type,...data};
 const line=JSON.stringify(value);fs.appendFileSync(evidence,line+'\n');console.log(line);
}
function snapshot(bot){
 const {name,desired,connected,phase,uuid,entityId,world,position,health,dead,autoRespawn,loginCount,disconnectCount,lastError}=bot;
 return {name,desired,connected,phase,uuid,entityId,world,position,health,dead,autoRespawn,loginCount,disconnectCount,lastError};
}
function write(bot,type,data){
 if(bot.client?.state!=='play')throw Error(`${bot.name} is not in play state`);
 bot.client.write(type,data);
}
function respawn(bot){clearTimeout(bot.respawnTimer);bot.respawnTimer=null;write(bot,'client_command',{actionId:'perform_respawn'});event(bot.name,'respawn_requested');}
function scheduleRespawn(bot,client){
 if(!bot.autoRespawn||bot.respawnTimer)return;
 bot.respawnTimer=setTimeout(()=>{
  bot.respawnTimer=null;
  if(bot.autoRespawn&&bot.dead&&bot.client===client&&client.state==='play')respawn(bot);
 },150);
}
function ensureBot(name){
 if(!NAMES.has(name))throw Error('Only the two fixed disposable bot identities are allowed');
 let bot=bots.get(name);
 if(!bot){bot={name,desired:false,connected:false,phase:'disconnected',dead:false,autoRespawn:true,loginCount:0,disconnectCount:0};bots.set(name,bot);}
 return bot;
}
function connect(name){
 const bot=ensureBot(name);
 bot.desired=true;
 if(bot.client && bot.phase!=='disconnected')return;
 clearTimeout(bot.reconnect);bot.phase='connecting';bot.lastError=null;
 event(name,'connect_requested',{proxyPort});
 const client=mc.createClient({host:'127.0.0.1',port:proxyPort,username:name,auth:'offline',version:'26.2',
  clientSettings:{locale:'en_us',viewDistance:3,chatFlags:0,chatColors:true,skinParts:127,mainHand:1,enableTextFiltering:false,enableServerListing:false}});
 bot.client=client;let loaded=false;
 client.on('state',state=>{bot.phase=state;});
 client.on('login',packet=>{
  bot.connected=true;bot.phase='play';bot.uuid=client.uuid;bot.entityId=packet.entityId;bot.world=packet.worldState?.name;bot.loginCount++;
  loaded=false;bot.dead=false;event(name,'login',{uuid:bot.uuid,entityId:bot.entityId,world:bot.world});
 });
 client.on('respawn',packet=>{bot.world=packet.worldState?.name;loaded=false;event(name,'world_change',{world:bot.world});});
 client.on('position',packet=>{
  const previous=bot.position??{x:0,y:0,z:0,yaw:0,pitch:0};
  const position={};for(const key of ['x','y','z','yaw','pitch'])position[key]=(packet.flags?.[key]?previous[key]:0)+packet[key];
  bot.position=position;client.write('teleport_confirm',{teleportId:packet.teleportId});
  if(!loaded){client.write('player_loaded',{});loaded=true;}
  event(name,'position',{world:bot.world,...position});
 });
 client.on('chunk_batch_finished',()=>{client.write('chunk_batch_received',{chunksPerTick:64});});
 client.on('update_health',packet=>{bot.health=packet.health;bot.dead=packet.health<=0;event(name,'health',{health:packet.health,food:packet.food});
  if(bot.dead)scheduleRespawn(bot,client);else{clearTimeout(bot.respawnTimer);bot.respawnTimer=null;}
 });
 client.on('death_combat_event',()=>{bot.dead=true;event(name,'death');scheduleRespawn(bot,client);});
 client.on('system_chat',packet=>event(name,'system_chat',{content:packet.content}));
 client.on('scoreboard_objective',packet=>event(name,'scoreboard_objective',{content:packet}));
 client.on('scoreboard_score',packet=>event(name,'scoreboard_score',{content:packet}));
 client.on('disconnect',packet=>event(name,'disconnect_packet',{reason:packet.reason??packet}));
 client.on('error',error=>{bot.lastError=error.message;event(name,'error',{message:error.message});});
 const heartbeat=setInterval(()=>{if(client.state==='play'){
  // The fixture places bots on safe ground. These keep protocol ticks alive without pretending to simulate a world.
  client.write('flying',{flags:{onGround:true,hasHorizontalCollision:false}});client.write('tick_end',{});
 }},50);
 client.on('end',reason=>{
  clearInterval(heartbeat);clearTimeout(bot.respawnTimer);bot.respawnTimer=null;bot.connected=false;bot.phase='disconnected';bot.disconnectCount++;bot.client=null;
  event(name,'end',{reason});
  if(bot.desired&&!closing)bot.reconnect=setTimeout(()=>connect(name),Math.min(5_000,1_000+bot.disconnectCount*250));
 });
}
function disconnect(bot){bot.desired=false;clearTimeout(bot.reconnect);bot.client?.end('Autonomous test disconnect');}
const server=http.createServer(async(req,res)=>{
 try {
  if(!req.socket.remoteAddress || !['127.0.0.1','::1','::ffff:127.0.0.1'].includes(req.socket.remoteAddress)
   || req.headers.authorization!==`Bearer ${token}`){res.writeHead(403).end();return;}
  const chunks=[];let bytes=0;for await(const chunk of req){bytes+=chunk.length;if(bytes>8192)throw Error('Request exceeds limit');chunks.push(chunk);}
  const input=JSON.parse(Buffer.concat(chunks).toString()||'{}');
  if(req.url==='/connect')connect(input.player);
  else if(req.url==='/disconnect'){const bot=bots.get(input.player);if(bot)disconnect(bot);}
  else if(req.url==='/command'){
   const bot=bots.get(input.player);if(!bot)throw Error('Unknown bot');
   if(typeof input.command!=='string'||input.command.length>2048)throw Error('Invalid bot command');
   event(bot.name,'command',{command:input.command});write(bot,'chat_command',{command:input.command.replace(/^\//,'')});
  }else if(req.url==='/respawn'){const bot=bots.get(input.player);if(!bot)throw Error('Unknown bot');respawn(bot);}
  else if(req.url==='/auto-respawn'){
   if(typeof input.enabled!=='boolean')throw Error('Auto-respawn enabled must be boolean');
   const bot=ensureBot(input.player);bot.autoRespawn=input.enabled;
   if(!bot.autoRespawn){clearTimeout(bot.respawnTimer);bot.respawnTimer=null;}
   else if(bot.dead&&bot.client?.state==='play')scheduleRespawn(bot,bot.client);
   event(bot.name,'auto_respawn_updated',{enabled:bot.autoRespawn});
  }
  else if(req.url==='/move'){
   const bot=bots.get(input.player);if(!bot?.position)throw Error('Bot position unavailable');
   const next={...bot.position};for(const axis of ['x','y','z']){
    const delta=Number(input[axis]??0);if(!Number.isFinite(delta)||Math.abs(delta)>1)throw Error('Only local motion probes are permitted');next[axis]+=delta;
   }
   write(bot,'position',{x:next.x,y:next.y,z:next.z,flags:{onGround:true,hasHorizontalCollision:false}});bot.position=next;
   event(bot.name,'move_requested',{position:next});
  }else if(req.url==='/place-banner'){
   if(!['SiegeAlice','SiegeBob'].includes(input.player))throw Error('Banner placement is restricted to the two owned fixtures');
   const bot=bots.get(input.player);if(!bot?.position)throw Error('Bot position unavailable');
   if(Math.abs(bot.position.x-1552.5)>3||Math.abs(bot.position.z+18804.5)>3)throw Error('Bot is outside the fixed banner fixture');
   const targetY=Number(input.y??66);if(!Number.isInteger(targetY)||targetY<1||targetY>384||Math.abs(bot.position.y-targetY)>2)throw Error('Invalid fixed-column ground height');
   write(bot,'held_item_slot',{slotId:0});
   // Prismarine's pinned 26.2 schema calls the native use_item_on packet block_place.
   write(bot,'block_place',{hand:'main_hand',location:{x:1552,y:targetY-1,z:-18804},direction:1,cursorX:.5,cursorY:1,cursorZ:.5,insideBlock:false,worldBorderHit:false,sequence:bot.placementSequence=(bot.placementSequence??0)+1});
   event(bot.name,'use_item_on',{location:{x:1552,y:targetY-1,z:-18804},target:{x:1552,y:targetY,z:-18804}});
  }else if(req.url==='/attack'){
   const bot=bots.get(input.player),target=bots.get(input.target);
   if(!bot||!target||!Number.isInteger(target.entityId))throw Error('Unknown bot attacker or target');
   write(bot,'attack',{entityId:target.entityId});event(bot.name,'attack_requested',{target:target.name,entityId:target.entityId});
  }else if(req.url==='/shutdown'){
   closing=true;for(const bot of bots.values())disconnect(bot);setTimeout(()=>server.close(),100);
  }else if(req.url!=='/status')throw Error('Unknown bot operation');
  res.writeHead(200,{'content-type':'application/json'}).end(JSON.stringify({at:new Date().toISOString(),players:[...bots.values()].map(snapshot)}));
 }catch(error){res.writeHead(400,{'content-type':'application/json'}).end(JSON.stringify({error:error.message}));}
});
server.listen(controlPort,'127.0.0.1',()=>event(null,'controller_ready',{controlPort,proxyPort,version:'26.2'}));
function close(){closing=true;for(const bot of bots.values())disconnect(bot);server.close();}
process.on('SIGINT',close);process.on('SIGTERM',close);
