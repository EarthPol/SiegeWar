// Wire-only, pinned upstream PR data for the isolated Canvas qualification clients.
// This does not claim 26.2 support for Mineflayer/world physics or change production dependencies.
const fs=require('node:fs');
const path=require('node:path');
const crypto=require('node:crypto');
const {home,assetHome}=require('./settings.cjs');
if(!['.local-network-canvas','.local-network-canvas-discard','.local-network-scoped','.local-network-bot-live'].includes(path.basename(home)))throw Error('Canvas wire overlay is restricted to the isolated Canvas namespaces');
const root=path.join(assetHome,'protocol-776');
const pinned={
    'protocol.json':'6616b2df2bb8cb3ed520d55aba835115ae2258099409d97c6c559105e8d120d7',
    'version.json':'e4a731efdc228a6dafd61eb842e8eb76f9d6b766979254d743e161b86d7c1d0c'
};
const values={};
for(const [name,hash]of Object.entries(pinned)){const bytes=fs.readFileSync(path.join(root,name));if(crypto.createHash('sha256').update(bytes).digest('hex')!==hash)throw Error(`Pinned Canvas wire schema changed: ${name}`);values[name]=JSON.parse(bytes);}
const version=values['version.json'];if(version.version!==776||version.minecraftVersion!=='26.2')throw Error('Canvas wire schema version mismatch');
const packageRoot=path.join(assetHome,'npm','node_modules','minecraft-data');
if(require(path.join(packageRoot,'package.json')).version!=='3.117.0')throw Error('Canvas wire overlay requires minecraft-data 3.117.0');
const data=require(path.join(packageRoot,'data.js'));
data.pc['26.2']={protocol:values['protocol.json'],version};
module.exports={version:'26.2',protocol:776,dataVersion:4903,
    source:'https://github.com/PrismarineJS/minecraft-data/pull/1333',commit:'4005723728fe00435209ebdd2234e9fb1184a184',hashes:pinned};
