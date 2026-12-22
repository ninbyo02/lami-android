import { createRequire } from 'node:module';
import { setTimeout as wait } from 'node:timers/promises';
const require=createRequire(import.meta.url);
// No real game is touched in mock mode.
export function mockAdapter() {
  let active=true,x=0;
  return {connected:()=>active,observe:()=>({mode:'mock',position:{x,y:64,z:0}}),events:()=>[],
    async execute(name,args,signal) {if(name==='move'){await wait(args.durationMs,undefined,{signal});x++;}return {ok:true};},
    close(){active=false;}};
}
export async function bedrockAdapter(env) {
  // Server target is exclusively operator configuration, never model input.
  if(env.LAMI_ALLOW_BEDROCK!=='yes' || !env.BDS_HOST || !env.BDS_VERSION || !['raknet','nethernet'].includes(env.BDS_TRANSPORT))
    throw Error('Explicit Bedrock target, version and transport required');
  const auth=env.BDS_AUTH || 'microsoft';
  if(!['microsoft','offline'].includes(auth) || (auth==='offline' && env.LAMI_ISOLATED_TEST!=='yes'))
    throw Error('Offline authentication is restricted to an isolated test server');
  if(!env.BDS_USERNAME)throw Error('Dedicated account required');
  const port=Number(env.BDS_PORT || 19132);
  if(!Number.isInteger(port)||port<1||port>65535)throw Error('Invalid port');
  const bedboo=require('bedboo');
  const bot=bedboo.createBot({host:env.BDS_HOST,port,username:env.BDS_USERNAME,version:env.BDS_VERSION,
    transport:env.BDS_TRANSPORT,auth,profilesFolder:env.BDS_AUTH_CACHE || '/auth'});
  let connected=false,closed=false;
  const events=[];
  const add=(event)=>{events.push(event);if(events.length>32)events.shift();};
  const close=()=>{if(closed)return;closed=true;connected=false;try{bot.clearControlStates();}catch{};try{bot.quit();}catch{};};
  bot.on('error',()=>{connected=false;add({type:'error'});});
  bot.on('end',()=>{connected=false;add({type:'disconnected'});});
  bot.on('kicked',()=>{connected=false;add({type:'kicked'});});
  bot.on('chat',(username,message)=>add({type:'chat',username:String(username).slice(0,80),message:String(message).slice(0,256)}));
  try {
    await new Promise((resolve,reject)=>{
      const timeout=setTimeout(()=>finish(Error('Spawn timed out')),15000);
      function finish(error){clearTimeout(timeout);bot.removeListener('spawn',spawn);bot.removeListener('error',fail);bot.removeListener('end',fail);bot.removeListener('kicked',fail);error?reject(error):resolve();}
      function spawn(){connected=true;finish();}
      function fail(){finish(Error('Connection failed'));}
      bot.once('spawn',spawn);bot.once('error',fail);bot.once('end',fail);bot.once('kicked',fail);
    });
  } catch(e){close();throw e;}
  const observe=()=>{
    const p=bot.entity?.position;
    return {mode:'bedrock',position:p?{x:p.x,y:p.y,z:p.z}:null,health:bot.health,food:bot.food,
      inventory:bot.inventory?.items().slice(0,36).map(item=>({name:item.name,count:item.count})) || []};
  };
  return {connected:()=>connected,observe,events:()=>events.slice(),close,
    async execute(name,args,signal){
      if(signal.aborted)throw Error('Cancelled');
      if(!connected)throw Error('Disconnected');
      if(name==='chat'){bot.chat(args.message);return {submitted:true};}
      if(name==='move'){try{bot.setControlState(args.direction,true);await wait(args.durationMs,undefined,{signal});}
        finally{bot.clearControlStates();} return observe();}
      throw Error('Unsupported action');
    }};
}
