// Disposable loopback qualification only. No production paths or account credentials are used.
import fs from 'node:fs';
import path from 'node:path';
import http from 'node:http';
import crypto from 'node:crypto';
import {spawn} from 'node:child_process';
import settings from './settings.cjs';

const {repo,home,assetHome,port}=settings;
const java=process.env.SIEGE_TEST_JAVA ?? String.raw`C:\Users\loic\.jdks\temurin-25.0.4.1\bin\java.exe`;
const serverJar=process.env.SIEGE_TEST_SERVER_JAR?path.resolve(process.env.SIEGE_TEST_SERVER_JAR):path.join(assetHome,'downloads','paper-1.21.8-55.jar');
const proxyJar=process.env.SIEGE_TEST_PROXY_JAR?path.resolve(process.env.SIEGE_TEST_PROXY_JAR):path.join(assetHome,'downloads','velocity-3.4.0-566.jar');
const townyJar=process.env.SIEGE_TEST_TOWNY_JAR?path.resolve(process.env.SIEGE_TEST_TOWNY_JAR):path.join(process.env.USERPROFILE,'.m2','repository','com','palmergames','bukkit','towny','towny','0.102.0.10','towny-0.102.0.10.jar');
const secretsFile=path.join(home,'secrets.json');
fs.mkdirSync(home,{recursive:true});
const secrets=fs.existsSync(secretsFile)?JSON.parse(fs.readFileSync(secretsFile,'utf8')):
    Object.fromEntries(['towny','worker','proxy','fixture','forwarding'].map(key=>[key,crypto.randomBytes(32).toString('hex')]));
if(!fs.existsSync(secretsFile))fs.writeFileSync(secretsFile,JSON.stringify(secrets,null,2));
const write=(file,content)=>{fs.mkdirSync(path.dirname(file),{recursive:true});fs.writeFileSync(file,content);};
const json=(file,obj)=>write(file,JSON.stringify(obj,null,2));
const copy=(source,target)=>{fs.mkdirSync(path.dirname(target),{recursive:true});fs.copyFileSync(source,target);};
const artifact=(module,name)=>path.join(repo,module,'target',`${name}-0.1.0-SNAPSHOT.jar`);
const commonEnv={...process.env,SIEGE_FIXTURE_MODE:'LOCALHOST_DISPOSABLE_ONLY',SIEGE_FIXTURE_TOKEN:secrets.fixture,
    SIEGE_TOWNY_TOKEN:secrets.towny,SIEGE_WORKER_TOKEN:secrets.worker,SIEGE_WORKER_EU_TOKEN:secrets.worker,
    SIEGE_PROXY_TOKEN:secrets.proxy,SIEGE_COORDINATOR_CONFIG:path.join(home,'coordinator','config.json')};

function prepare(){
    for(const input of [
        artifact('towny-bridge','siege-towny-bridge'),
        artifact('runtime','siege-runtime'),
        artifact('coordinator','siege-coordinator'),
        artifact('velocity','siege-velocity'),
        artifact('test-harness/paper-fixture','siege-paper-fixture'),
        artifact('test-harness/velocity-fixture','siege-velocity-fixture'),
        townyJar
    ]){
        if(!fs.existsSync(input))throw Error(`Required qualification artifact is missing: ${input}`);
    }
    for(const [server,serverPort] of [['main',port(25591)],['worker',port(25592)]]) {
        const dir=path.join(home,server);fs.mkdirSync(dir,{recursive:true});
        write(path.join(dir,'eula.txt'),'eula=true\n');
        write(path.join(dir,'bukkit.yml'),'settings:\n  allow-end: false\n');
        write(path.join(dir,'server.properties'),`server-ip=127.0.0.1\nserver-port=${serverPort}\nonline-mode=false\nenforce-secure-profile=false\nwhite-list=false\nenforce-whitelist=false\nlevel-name=fixture-flat\nlevel-type=minecraft:flat\ngenerator-settings={"layers":[{"block":"minecraft:bedrock","height":1},{"block":"minecraft:dirt","height":2},{"block":"minecraft:grass_block","height":1}],"biome":"minecraft:plains"}\nspawn-protection=0\ndifficulty=peaceful\nspawn-monsters=false\nview-distance=3\nsimulation-distance=3\nmax-players=6\nallow-nether=false\nnetwork-compression-threshold=256\nmax-tick-time=120000\n`);
        write(path.join(dir,'config','paper-global.yml'),`_version: 30\nproxies:\n  velocity:\n    enabled: true\n    online-mode: true\n    secret: '${secrets.forwarding}'\n`);
        write(path.join(dir,'plugins','bStats','config.yml'),'enabled: false\n');
        copy(artifact('test-harness/paper-fixture','siege-paper-fixture'),path.join(dir,'plugins','siege-local-fixture.jar'));
        if(process.env.SIEGE_TEST_STORAGE_PLUGIN)copy(path.resolve(process.env.SIEGE_TEST_STORAGE_PLUGIN),path.join(dir,'plugins','siege-storage.jar'));
        const configFile=path.join(repo,server==='main'?'towny-bridge':'runtime','src','main','resources','config.yml');
        let config=fs.readFileSync(configFile,'utf8').replaceAll('\r\n','\n').replaceAll('http://127.0.0.1:8081',`http://127.0.0.1:${port(28081)}`);
        config=config.replace('transfers:\n  enabled: false','transfers:\n  enabled: true').replace('poll-seconds: 5','poll-seconds: 1');
        if (process.env.SIEGE_TEST_REQUIRED_BATTLES && server === 'main') {
            const battles = Number(process.env.SIEGE_TEST_REQUIRED_BATTLES);
            if (!Number.isSafeInteger(battles) || battles < 1) throw Error('Invalid test battle count');
            const countSetting = /^([ \t]*required-battle-sessions: )[1-9]\d*$/m;
            if (!countSetting.test(config)) throw Error('Expected a configured bridge battle count');
            config = config.replace(countSetting, (_setting, prefix) => prefix + battles);
        }
        if(server==='worker')config=config.replace('worker:\n  enabled: false','worker:\n  enabled: true');
        else config=config.replace('surround-blocks: 32','surround-blocks: 16');
        write(path.join(dir,'plugins',server==='main'?'SiegeTownyBridge':'SiegeRuntime','config.yml'),config);
        copy(artifact(server==='main'?'towny-bridge':'runtime',server==='main'?'siege-towny-bridge':'siege-runtime'),path.join(dir,'plugins',server==='main'?'siege-towny-bridge.jar':'siege-runtime.jar'));
        if(server==='main')copy(townyJar,path.join(dir,'plugins','Towny.jar'));
    }
    const proxy=path.join(home,'proxy');
    write(path.join(proxy,'forwarding.secret'),secrets.forwarding);
    write(path.join(proxy,'velocity.toml'),`config-version = "2.7"\nbind = "127.0.0.1:${port(25590)}"\nmotd = "Disposable siege qualification"\nshow-max-players = 6\nonline-mode = true\nforce-key-authentication = false\nplayer-info-forwarding-mode = "modern"\nforwarding-secret-file = "forwarding.secret"\nannounce-forge = false\nkick-existing-players = false\nping-passthrough = "DISABLED"\n[servers]\ntowny = "127.0.0.1:${port(25591)}"\nsiege-eu = "127.0.0.1:${port(25592)}"\ntry = ["towny"]\n[advanced]\ncompression-threshold = 256\ncompression-level = -1\nlogin-ratelimit = 0\nconnection-timeout = 5000\nread-timeout = 30000\nhaproxy-protocol = false\nbungee-plugin-message-channel = true\nshow-ping-requests = false\nfailover-on-unexpected-server-disconnect = false\nannounce-proxy-commands = false\n[query]\nenabled = false\n`);
    fs.appendFileSync(path.join(proxy,'velocity.toml'),'\n[forced-hosts]\n"lobby.example.com" = ["towny"]\n"factions.example.com" = ["towny"]\n"minigames.example.com" = ["towny"]\n');
    copy(artifact('velocity','siege-velocity'),path.join(proxy,'plugins','siege-routing.jar'));
    copy(artifact('test-harness/velocity-fixture','siege-velocity-fixture'),path.join(proxy,'plugins','siege-local-fixture.jar'));
    json(path.join(proxy,'plugins','siege-routing','config.json'),{schemaVersion:1,enabled:true,coordinatorUrl:`http://127.0.0.1:${port(28081)}`,tokenEnvironment:'SIEGE_PROXY_TOKEN',mainServerName:'towny',workerServerNames:['siege-eu'],pollMillis:500});
    json(path.join(home,'coordinator','config.json'),{schemaVersion:1,bindHost:'127.0.0.1',port:port(28081),dataDirectory:'data',maxArtifactBytes:67108864,townyToken:{env:'SIEGE_TOWNY_TOKEN'},proxyToken:{env:'SIEGE_PROXY_TOKEN'},mainServerName:'towny',workers:[{id:'eu-1',region:'eu',serverName:'siege-eu',token:{env:'SIEGE_WORKER_EU_TOKEN'}}]});
    console.log('Prepared disposable loopback network; credentials remain under the ignored test namespace.');
}

const running=new Map();
function start(target){
    if(running.get(target)?.exitCode===null&&running.get(target)?.signalCode===null)return {pid:running.get(target).pid,alreadyRunning:true};
    const cwd=path.join(home,target);fs.mkdirSync(cwd,{recursive:true});
    const isPaper=target==='main'||target==='worker';
    let jar=isPaper?serverJar:target==='proxy'?proxyJar:artifact('coordinator','siege-coordinator');
    const args=['-Xms256M',isPaper?'-Xmx1500M':'-Xmx512M'];
    if(isPaper&&process.env.SIEGE_TEST_ACTIVE_PROCESSORS){const processors=Number(process.env.SIEGE_TEST_ACTIVE_PROCESSORS);if(!Number.isSafeInteger(processors)||processors<1)throw Error('Invalid test processor count');args.push(`-XX:ActiveProcessorCount=${processors}`);}
    if(isPaper&&process.env.SIEGE_TEST_JAVA_AGENT){
        const profile=process.env.SIEGE_TEST_STORAGE_PROFILE;
        const checkpointDirectory=process.env.SIEGE_TEST_STORAGE_CHECKPOINT_DIRECTORY
            ??(profile==='canvas-26.2-941'?'storage-checkpoints-region-v2':'storage-checkpoints');
        if(profile&&!/^[a-z][a-z0-9.-]+$/.test(profile))throw Error('Invalid test storage profile');
        if(!/^storage-checkpoints(?:-[a-z0-9.-]+)?$/.test(checkpointDirectory))throw Error('Invalid test storage checkpoint directory');
        const directory=`plugins/${target==='main'?'SiegeTownyBridge':'SiegeRuntime'}/${checkpointDirectory}`;
        args.push(`-javaagent:${path.resolve(process.env.SIEGE_TEST_JAVA_AGENT)}=${profile?`profile=${profile},dir=${directory}`:directory}`);
    }
    args.push('-jar',jar);if(isPaper)args.push('--nogui');
    const output=fs.openSync(path.join(cwd,'harness.log'),'a');
    const child=spawn(java,args,{cwd,env:{...commonEnv,SIEGE_FIXTURE_PORT:String(port(target==='main'?28083:28084)),SIEGE_FIXTURE_REGION_THREADS:process.env.SIEGE_TEST_REGION_THREADS??'false'},stdio:['pipe',output,output],windowsHide:true});
    child.on('exit',(code,signal)=>console.log(`${target} exited ${code} ${signal??''}`));running.set(target,child);
    json(path.join(home,'processes.json'),Object.fromEntries([...running].map(([key,value])=>[key,value.pid])));
    return {pid:child.pid};
}

if(process.argv.includes('prepare')){prepare();process.exit(0);}
if(process.argv.includes('serve')) {
    const server=http.createServer(async(req,res)=>{
        if(!req.socket.remoteAddress?.endsWith('127.0.0.1')&&req.socket.remoteAddress!=='::1'){res.writeHead(403).end();return;}
        if(req.headers.authorization!==`Bearer ${secrets.fixture}`){res.writeHead(403).end();return;}
        let chunks=[];for await(const chunk of req){chunks.push(chunk);if(Buffer.concat(chunks).length>65536){res.writeHead(413).end();return;}}
        try{const input=JSON.parse(Buffer.concat(chunks).toString()||'{}');let result;
            if(req.url==='/start'){if(!['coordinator','main','worker','proxy'].includes(input.target))throw Error('Invalid target');result=start(input.target);}
            else if(req.url==='/console'){const child=running.get(input.target);if(!child||child.exitCode!==null||child.signalCode!==null)throw Error('Target not running');child.stdin.write(input.command+'\n');result={sent:true};}
            else if(req.url==='/kill'){const child=running.get(input.target);if(!child||child.exitCode!==null||child.signalCode!==null)throw Error('Target not running');child.kill('SIGKILL');result={killed:true};}
            else if(req.url==='/status')result=Object.fromEntries([...running].map(([key,value])=>[key,{pid:value.pid,exitCode:value.exitCode,signalCode:value.signalCode}]));
            else if(req.url==='/shutdown'){for(const[target,child]of running){if(child.exitCode===null)child.stdin.write(target==='proxy'?'shutdown\n':target==='coordinator'?'':'stop\n');}result={stopping:true};}
            else throw Error('Unknown harness control');res.writeHead(200,{'content-type':'application/json'}).end(JSON.stringify(result));
        }catch(error){res.writeHead(500,{'content-type':'application/json'}).end(JSON.stringify({error:String(error)}));}
    });
    server.listen(port(28082),'127.0.0.1',()=>console.log(`Loopback network controller ready on ${port(28082)}.`));
    for(const target of ['coordinator','main','worker','proxy'])start(target);
}
