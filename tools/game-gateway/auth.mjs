import { createRequire } from 'node:module';
import { generateKeyPairSync } from 'node:crypto';
const require=createRequire(import.meta.url);
if(process.env.BDS_AUTH!=='microsoft'||!process.env.BDS_USERNAME)throw Error('Dedicated Microsoft account name required');
// Resolve the exact dependency used by pinned bedboo/bedrock-protocol.
const fromBedboo=createRequire(require.resolve('bedboo'));
const fromProtocol=createRequire(fromBedboo.resolve('bedrock-protocol'));
const {Authflow,Titles}=fromProtocol('prismarine-auth');
const {publicKey}=generateKeyPairSync('ec',{namedCurve:'secp384r1'});
const auth=new Authflow(process.env.BDS_USERNAME,process.env.BDS_AUTH_CACHE||'/auth',
  {authTitle:Titles.MinecraftNintendoSwitch,deviceType:'Nintendo',flow:'live'});
// Interactive device login on a trusted operator terminal, never through Game API.
// Cache tokens privately; never print returned token/chain. No BDS connection is made.
try {await auth.getMinecraftBedrockToken(publicKey);console.log('Bedrock authentication succeeded; cache saved.');}
catch {console.error('Bedrock authentication failed. Verify account and license.');process.exitCode=1;}
