// Wire-only, pinned upstream PR data for the isolated Canvas qualification clients.
// This does not install or use Mineflayer/world physics.
const fs=require('node:fs');
const path=require('node:path');
const crypto=require('node:crypto');
const {home,assetHome}=require('./settings.cjs');
const minecraftVersion=process.env.SIEGE_TEST_MINECRAFT_VERSION??'26.2';
const profile=require('./canvas-pins.json')[minecraftVersion];
if(!profile)throw Error('Unsupported Canvas wire profile');
const namespaces=minecraftVersion==='26.2'?[profile.namespace,'.local-network-canvas-discard','.local-network-scoped','.local-network-bot-live']:[profile.namespace];
if(!namespaces.includes(path.basename(home)))throw Error('Canvas wire overlay is restricted to the isolated Canvas namespaces');
const root=path.join(assetHome,`protocol-${profile.protocol}`);
const pinned=profile.schemaHashes;
const values={};
for(const [name,hash]of Object.entries(pinned)){const bytes=fs.readFileSync(path.join(root,name));if(crypto.createHash('sha256').update(bytes).digest('hex')!==hash)throw Error(`Pinned Canvas wire schema changed: ${name}`);values[name]=JSON.parse(bytes);}
const version=values['version.json'];if(version.version!==profile.protocol||version.minecraftVersion!==minecraftVersion)throw Error('Canvas wire schema version mismatch');
const packageRoot=path.join(assetHome,'npm','node_modules','minecraft-data');
if(require(path.join(packageRoot,'package.json')).version!==profile.minecraftData)throw Error(`Canvas wire overlay requires minecraft-data ${profile.minecraftData}`);
const data=require(path.join(packageRoot,'data.js'));
if(minecraftVersion==='26.3'){
    const codec=require(path.join(assetHome,'npm','node_modules','minecraft-protocol','src','datatypes','compiler-minecraft.js'));
    if(typeof codec.Read.entityDelta?.[1]!=='function')throw Error('Canvas 26.3 wire overlay requires the pinned entityDelta codec');
}
data.pc[minecraftVersion]={protocol:values['protocol.json'],version};
module.exports={version:minecraftVersion,protocol:profile.protocol,dataVersion:profile.dataVersion,
    source:`https://github.com/PrismarineJS/minecraft-data/pull/${profile.schemaPR}`,commit:profile.schemaCommit,hashes:pinned};
