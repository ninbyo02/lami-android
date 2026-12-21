import { readFileSync } from 'node:fs';
import { createGateway } from './gateway.mjs';
import { mockAdapter,bedrockAdapter } from './adapters.mjs';
const mode=process.env.LAMI_MODE || 'mock';
if(!['mock','bedrock'].includes(mode))throw Error('Unknown LAMI_MODE');
const token=process.env.LAMI_TOKEN_FILE?readFileSync(process.env.LAMI_TOKEN_FILE,'utf8').trim():process.env.LAMI_TOKEN;
const server=createGateway({token,makeAdapter:()=>mode==='mock'?mockAdapter():bedrockAdapter(process.env)});
server.listen(Number(process.env.PORT||8787),'0.0.0.0',()=>console.log('LAMI Game Gateway ready (mode='+mode+'; no automatic game connection)'));
for(const sig of ['SIGTERM','SIGINT'])process.on(sig,()=>{server.close(()=>process.exit(0));server.closeAllConnections();});
