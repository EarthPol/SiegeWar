// Fixed disposable test identities; the proxy fixture accepts these only from loopback.
const path=require('node:path');
const {home,assetHome,port}=require('./settings.cjs');
const minecraftVersion=process.env.SIEGE_TEST_MINECRAFT_VERSION??'1.21.8';
if(minecraftVersion==='26.2')require('./canvas-protocol.cjs');
const mc=require(path.join(assetHome,'npm/node_modules/minecraft-protocol'));
const http=require('node:http');
const fs=require('node:fs');
const secrets=JSON.parse(fs.readFileSync(path.join(home,'secrets.json'),'utf8'));
const bots=new Map();
function connect(name){
    if(!['SiegeAlice','SiegeBob','SiegeDefender'].includes(name))throw Error('Unknown fixture identity');
    if(bots.has(name))return;
    const client=mc.createClient({host:'127.0.0.1',port:port(25590),username:name,auth:'offline',version:minecraftVersion});
    client.on('login',()=>console.log(`${name} login`));
    client.on('position',packet=>{client.write('teleport_confirm',{teleportId:packet.teleportId});});
    client.on('death_combat_event',()=>{setTimeout(()=>client.write('client_command',{actionId:0}),300);});
    client.on('system_chat',packet=>console.log(`${name} chat ${JSON.stringify(packet.content)}`));
    client.on('disconnect',packet=>console.log(`${name} disconnect ${JSON.stringify(packet)}`));
    client.on('error',error=>console.log(`${name} error ${error.message}`));
    client.on('end',reason=>{console.log(`${name} end ${reason}`);bots.delete(name);});
    bots.set(name,client);
}
http.createServer(async(req,res)=>{
    if(req.headers.authorization!==`Bearer ${secrets.fixture}`){res.writeHead(403).end();return;}
    let chunks=[];for await(const chunk of req)chunks.push(chunk);
    try{const input=JSON.parse(Buffer.concat(chunks).toString()||'{}');
        if(req.url==='/connect')connect(input.player);
        else if(req.url==='/disconnect'){bots.get(input.player)?.end('fixture reconnect');}
        else if(req.url==='/respawn')bots.get(input.player)?.write('client_command',{actionId:0});
        else if(req.url==='/command')bots.get(input.player)?.write('chat_command',{command:input.command,timestamp:BigInt(Date.now()),salt:0n,argumentSignatures:[],messageCount:0,acknowledged:Buffer.alloc(3)});
        else if(req.url!=='/status')throw Error('Unknown bot action');
        res.writeHead(200,{'content-type':'application/json'}).end(JSON.stringify({players:[...bots.keys()]}));
    }catch(error){res.writeHead(500).end(String(error));}
}).listen(port(28085),'127.0.0.1',()=>console.log(`Loopback bot controller ready on ${port(28085)}.`));
