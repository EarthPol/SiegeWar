// Bind real local checks to the exact role artifacts; never qualifies missing scenarios.
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import assert from 'node:assert/strict';
import {createRequire} from 'node:module';
import settings from './settings.cjs';
const {repo,home,port}=settings;
const minecraftVersion=process.env.SIEGE_TEST_MINECRAFT_VERSION??'26.2';
const profile=createRequire(import.meta.url)('./canvas-pins.json')[minecraftVersion];
assert(profile,'Unsupported Canvas evidence profile');
assert.equal(path.basename(home),profile.namespace);
const read=name=>JSON.parse(fs.readFileSync(path.join(home,name),'utf8'));
const digest=file=>crypto.createHash('sha256').update(fs.readFileSync(file)).digest('hex');
const role=(module,name)=>path.join(repo,module,'target',`${name}-0.1.0-SNAPSHOT.jar`);
function hashes(){
    const artifacts={townyBridge:digest(role('towny-bridge','siege-towny-bridge')),runtime:digest(role('runtime','siege-runtime')),coordinator:digest(role('coordinator','siege-coordinator')),velocity:digest(role('velocity','siege-velocity')),storageAgent:digest(path.join(repo,'storage-provider','target','siege-storage-provider-0.1.0-SNAPSHOT-agent.jar'))};
    for(const [key,file]of [['townyBridge','main/plugins/siege-towny-bridge.jar'],['runtime','worker/plugins/siege-runtime.jar'],['velocity','proxy/plugins/siege-routing.jar']])assert.equal(digest(path.join(home,file)),artifacts[key],`Deployed ${key} differs from its final target`);
    const towny=digest(path.join(home,'main','plugins','Towny.jar'));
    const canvas=digest(path.join(home,'downloads',`canvas-build.${profile.build}.jar`));
    const velocity=digest(path.join(home,'downloads',profile.proxyJar));
    assert.equal(towny,profile.townySha256);
    assert.equal(canvas,profile.launcherSha256);
    assert.equal(velocity,profile.proxySha256);
    for(const name of ['main','worker']){
        assert.equal(digest(path.join(home,name,'versions',minecraftVersion,`canvas-${minecraftVersion}.jar`)),profile.patchedSha256);
    }
    return {artifacts,launchers:{canvas,velocity},dependencies:{towny}};
}
const bindingFile=path.join(home,'qualification-artifacts.json');
if(process.argv[2]==='bind'){
    assert(!fs.existsSync(bindingFile),'Refusing to replace the artifact binding for an active qualification');
    const secrets=read('secrets.json');const backendStatus={};
    for(const [name,base]of [['main',28083],['worker',28084]]){
        const response=await fetch(`http://127.0.0.1:${port(base)}/status`,{method:'POST',headers:{authorization:`Bearer ${secrets.fixture}`},signal:AbortSignal.timeout(15000)});
        assert(response.ok);const status=await response.json();assert.equal(status.storage.healthy,true);assert.equal(status.storage.profile,profile.profile);assert.equal(status.custody.quarantined,false);assert(status.plugins.includes(name==='main'?'SiegeTownyBridge:true':'SiegeRuntime:true'));assert(status.worldDetails?.length>0);backendStatus[name]=status;
    }
    const setup=read('qualification.json');assert(backendStatus.worker.worldDetails.some(world=>world.name===`siege_${setup.siegeId}`&&world.key===`minecraft:siege_${setup.siegeId}`),'Declared siege was not restored as a loaded Canvas world');
    const result={schemaVersion:1,profile:profile.profile,boundAt:new Date().toISOString(),...hashes(),backendStatus};
    fs.writeFileSync(bindingFile,JSON.stringify(result,null,2));console.log('Bound healthy Canvas startup to the final installed role artifact hashes.');
}else if(process.argv[2]==='receipt'){
    const binding=read('qualification-artifacts.json');assert.deepEqual(hashes(),{artifacts:binding.artifacts,launchers:binding.launchers,dependencies:binding.dependencies},'Artifacts changed after the qualification binding');
    const qualification=read('qualification.json'),escrow=read('escrow.json'),fault=read('storage-fault.json');assert(!qualification.failure);assert(!escrow.failure);
    const required=(report,label)=>assert(report.checks.some(check=>check.name===label),`Missing passed scenario: ${label}`);
    required(qualification,'Towny declaration snapshot and administrator region provisioned');
    required(qualification,'Nested NBT, enchanted damaged gear, armor/offhand and XP entered real worker');
    required(qualification,'Copied snapshot storage was emptied before real inventory admission');
    required(qualification,'Death carried losses and normal main bed respawn');
    required(qualification,'Voluntary return brought current imported loot and preserved main ender storage and source chest');
    required(qualification,'Reconnect preserved sole main inventory ownership');
    required(qualification,'Coordinator outage retained current source inventory');
    required(qualification,'Coordinator restart recovered transfer without duplicated or restored entry gear');
    required(escrow,'Canvas imported seven actual main supplies, stored two and saved only five carried supplies offline');
    required(escrow,'Unavailable coordinator prevented offline drain and world deletion at the terminal boundary');
    required(escrow,'Positive source drain transferred custody into escrow and allowed world/chest/drop deletion before reconnect');
    required(escrow,'Coordinator and both backend restarts preserved escrow; source worker then stopped permanently');
    required(escrow,'Offline escrow delivered exact current gear, nested items and XP at normal main departure with worker unavailable');
    required(escrow,'Reconnect retained one inventory and stable completed epoch without recreating discarded items');
    for(const key of ['realNativeWriteDenied','sourceInventoryUnchanged','sourceFileUnchanged','backendQuarantined','persistentFault','ownershipUnchanged','holdAfterRelease'])assert.equal(fault[key],true,`Missing native storage protection: ${key}`);
    const evidence=['qualification-artifacts.json','qualification.json','escrow.json','storage-fault.json'].map(file=>`${profile.namespace}/${file}`);
    const result={schemaVersion:1,profile:profile.profile,qualifiedAt:new Date().toISOString(),artifacts:binding.artifacts,launchers:binding.launchers,dependencies:binding.dependencies,checks:{startup:true,snapshot:true,inventoryTransfer:true,lootReturn:true,deathRespawn:true,offlineClosure:true,restart:true,coordinatorOutage:true,'storage-failure-hold':true},evidence};
    fs.writeFileSync(path.join(home,'canvas-qualification.json'),JSON.stringify(result,null,2));console.log('Wrote exact-artifact Canvas qualification receipt from observed passes.');
}else throw Error('Specify bind or receipt');
