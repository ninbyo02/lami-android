import test from 'node:test';
import assert from 'node:assert/strict';
import {once} from 'node:events';
import {randomUUID} from 'node:crypto';
import {createGateway} from './gateway.mjs';
import {mockAdapter} from './adapters.mjs';
const token='a'.repeat(64);
test('authenticated game protocol, no auto-connection, bounded actions, cancelled movement',async()=>{
  let created=0;
  const server=createGateway({token,makeAdapter:()=>{created++;return mockAdapter();}});
  server.listen(0,'127.0.0.1');await once(server,'listening');
  const url='http://127.0.0.1:'+server.address().port+'/v1/game';
  async function call(body,auth=token){const r=await fetch(url,{method:'POST',headers:{'content-type':'application/json',authorization:'Bearer '+auth},body:JSON.stringify(body)});return [r.status,await r.json()];}
  try{
    assert.equal(created,0);assert.equal((await call({op:'connect'},'wrong'))[0],401);assert.equal(created,0);
    const [status,c]=await call({op:'connect'});assert.equal(status,200);const session=c.result.session;
    assert.equal(created,1);assert.equal((await call({op:'connect'}))[0],409);
    const rpc=(op,args={})=>call({session,op,...args});
    assert.equal((await rpc('getCapabilities'))[1].result.length,2);
    assert.equal((await rpc('observe'))[1].result.state.position.x,0);
    assert.equal((await rpc('execute',{id:randomUUID(),action:'chat',arguments:{message:' /op me'}}))[0],400);
    assert.equal((await rpc('execute',{id:randomUUID(),action:'eval',arguments:{}}))[0],400);
    const id=randomUUID();const args={id,action:'move',arguments:{direction:'forward',durationMs:1000}};
    assert.equal((await rpc('execute',args))[1].result,id);
    assert.equal((await rpc('execute',args))[1].result,id);
    assert.equal((await rpc('execute',{...args,id:randomUUID()}))[0],409);
    assert.equal((await rpc('cancel',{id}))[1].result,true);
    await new Promise(r=>setTimeout(r,50));
    assert.equal((await rpc('getActionStatus',{id}))[1].result.status,'cancelled');
    assert.equal((await rpc('observe'))[1].result.state.position.x,0);
    const id2=randomUUID();await rpc('execute',{...args,id:id2,arguments:{direction:'forward',durationMs:100}});
    await new Promise(r=>setTimeout(r,200));
    assert.equal((await rpc('getActionStatus',{id:id2}))[1].result.status,'succeeded');
    assert.equal((await rpc('observe'))[1].result.state.position.x,1);
    assert.equal((await rpc('close'))[1].result,true);
    assert.equal((await rpc('observe'))[0],409);
  }finally{server.closeAllConnections();await new Promise(r=>server.close(r));}
});
test('lease closes disconnected clients',async()=>{
  let closed=false,clock=0;
  const server=createGateway({token,leaseMs:20,now:()=>clock,makeAdapter:()=>({...mockAdapter(),close(){closed=true;}})});
  server.listen(0,'127.0.0.1');await once(server,'listening');
  try{
    await fetch('http://127.0.0.1:'+server.address().port+'/v1/game',{method:'POST',headers:{'content-type':'application/json',authorization:'Bearer '+token},body:'{"op":"connect"}'});
    clock=100;await new Promise(r=>setTimeout(r,60));assert.equal(closed,true);
  }finally{server.closeAllConnections();await new Promise(r=>server.close(r));}
});
