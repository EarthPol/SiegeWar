// Every mutable test run stays in its own ignored repository-local namespace.
const path=require('node:path');
const repo=path.resolve(__dirname,'..');
const home=path.resolve(process.env.SIEGE_TEST_HOME??path.join(repo,'.local-network'));
if(path.dirname(home)!==repo||!/^\.local-network(?:-[a-z0-9-]+)?$/.test(path.basename(home)))throw Error('SIEGE_TEST_HOME must be a repository-local .local-network namespace');
const offset=Number(process.env.SIEGE_TEST_PORT_OFFSET??0);
if(!Number.isSafeInteger(offset)||offset<0||offset>30000)throw Error('Invalid test port offset');
const assetHome=path.resolve(process.env.SIEGE_TEST_ASSET_HOME??path.join(repo,'.local-network'));
module.exports={repo,home,assetHome,port:base=>base+offset};
