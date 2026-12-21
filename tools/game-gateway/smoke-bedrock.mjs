import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';
import {setTimeout as sleep} from 'node:timers/promises';
if(process.env.LAMI_ISOLATED_TEST!=='yes'||process.env.LAMI_MODE!=='bedrock'||process.env.BDS_AUTH!=='offline')throw Error('Smoke is restricted to the isolated offline BDS');
async function call(op,extra={},session) {
  const r=await fetch('http://127.0.0.1:8787/v1/game',{method:'POST',headers:{'content-type':'application/json',authorization:'Bearer '+process.env.LAMI_TOKEN},body:JSON.stringify({op,session,...extra})});
  const j=await r.json();if(!r.ok)throw Error(op+' '+r.status+' '+j.error);
  return j.result;
}
const c=await call('connect');assert.equal(c.protocol,1);
const rpc=(op,args)=>call(op,args,c.session);
try {
  const before=await rpc('observe');assert.equal(before.connected,true);assert.equal(before.state.mode,'bedrock');
  console.log('CONNECTED',JSON.stringify(before.state));
  await sleep(1000);
  const id=randomUUID();
  assert.equal(await rpc('execute',{action:'move',id,arguments:{direction:'forward',durationMs:1000}}),id);
  await sleep(2000);
  const done=await rpc('getActionStatus',{id});assert.equal(done.status,'succeeded');
  const after=await rpc('observe');const p=before.state.position,q=after.state.position;
  console.log('MOVE_RESULT',JSON.stringify(done));
  console.log('BEFORE',JSON.stringify(p),'AFTER',JSON.stringify(q),'HORIZONTAL_DELTA',Math.hypot(q.x-p.x,q.z-p.z));
  assert.ok(Math.hypot(q.x-p.x,q.z-p.z)>0.05,'No horizontal displacement');
  const id2=randomUUID();await rpc('execute',{action:'chat',id:id2,arguments:{message:'LAMI isolated test'}});
  await sleep(500);assert.equal((await rpc('getActionStatus',{id:id2})).status,'succeeded');
  console.log('CHAT_SUBMITTED');
}finally {await rpc('close');console.log('CLOSED');}
