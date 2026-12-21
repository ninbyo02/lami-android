import http from 'node:http';
import { randomUUID, timingSafeEqual } from 'node:crypto';

export const capabilities = [
  {name:'move', description:'Move briefly in a direction', parameters:{direction:{enum:['forward','back','left','right']}, durationMs:{type:'integer',minimum:100,maximum:1000}}},
  {name:'chat', description:'Send ordinary player chat (no commands)', parameters:{message:{type:'string',maxLength:120}}}
];
const terminal = new Set(['succeeded','failed','cancelled']);
const err = (status, message) => Object.assign(Error(message), {status});
const obj = v => v !== null && typeof v === 'object' && !Array.isArray(v);
const requireArg = (condition, message) => { if (!condition) throw err(400,message); };
function validate(name,args) {
  requireArg(obj(args), 'Invalid arguments');
  if (name==='move') {
    requireArg(Object.keys(args).length===2 && ['forward','back','left','right'].includes(args.direction) &&
      Number.isInteger(args.durationMs) && args.durationMs>=100 && args.durationMs<=1000,'Invalid move');
  } else if (name==='chat') {
    requireArg(Object.keys(args).length===1 && typeof args.message==='string' &&
      args.message.length>=1 && args.message.length<=120 && args.message.trim().length>0 &&
      !args.message.trimStart().startsWith('/') && !/[\x00-\x1f\x7f]/.test(args.message),'Invalid chat');
  } else throw err(400,'Unsupported action');
}
export function createGateway({token, makeAdapter, leaseMs=20000, now=Date.now}) {
  if (typeof token!=='string' || !/^[A-Za-z0-9_-]{32,128}$/.test(token)) throw Error('A strong token is required');
  let session=null;
  const authorized = header => {
    const expected=Buffer.from('Bearer '+token);
    const actual=Buffer.from(header || '');
    return actual.length===expected.length && timingSafeEqual(actual,expected);
  };
  function close(s) {
    if (session!==s) return;
    session=null;
    s.controller?.abort();
    try { s.adapter?.close(); } catch {}
  }
  const sweep = setInterval(()=>{if(session && now()-session.lastSeen>leaseMs) close(session);},Math.min(1000,leaseMs));
  sweep.unref();
  async function dispatch(body) {
    requireArg(obj(body),'Invalid body');
    if(body.op==='connect') {
      if(session) throw err(409,'Another session is active');
      const s={id:randomUUID(),lastSeen:now(),adapter:null,actions:new Map(),active:null};
      session=s;
      try {
        s.adapter=await makeAdapter();
        if(session!==s) {s.adapter.close();throw err(409,'Connection expired');}
        return {protocol:1,session:s.id};
      } catch(e) { close(s); throw err(503,'Game connection unavailable; verify gateway configuration and authentication locally'); }
    }
    const s=session;
    if(!s || body.session!==s.id || !s.adapter) throw err(409,'No active game session');
    s.lastSeen=now();
    if(!s.adapter.connected() && body.op!=='close') {close(s);throw err(409,'Game disconnected; outcome unknown');}
    switch(body.op) {
      case 'getCapabilities': return capabilities;
      case 'observe': return {connected:true,state:s.adapter.observe()};
      case 'getEvents': return s.adapter.events();
      case 'getActionStatus': return s.actions.get(body.id) || null;
      case 'execute': {
        validate(body.action,body.arguments);
        requireArg(typeof body.id==='string' && /^[a-f0-9-]{36}$/.test(body.id),'Missing action ID');
        const old=s.actions.get(body.id);
        if(old) {if(old.name!==body.action || old.argsKey!==JSON.stringify(body.arguments))throw err(409,'Action ID already used');return old.id;}
        if(s.active) throw err(409,'An action is already active');
        if(s.actions.size>=256) throw err(409,'Session action limit reached; reconnect');
        const action={id:body.id,name:body.action,status:'running',argsKey:JSON.stringify(body.arguments)};
        s.actions.set(action.id,action);
        s.active=action;
        const controller=new AbortController();
        s.controller=controller;
        Promise.resolve().then(()=>s.adapter.execute(action.name,body.arguments,controller.signal))
          .then(result=>{action.status=controller.signal.aborted?'cancelled':'succeeded';action.result=result;})
          .catch(()=>{action.status=controller.signal.aborted?'cancelled':'failed';action.result={message:'Action interrupted or failed; do not retry automatically'};})
          .finally(()=>{s.active=null;s.controller=null;});
        return action.id;
      }
      case 'cancel': {
        const a=s.actions.get(body.id);
        if(!a || terminal.has(a.status) || s.active!==a || a.status==='cancel_requested')return false;
        a.status='cancel_requested';s.controller.abort();return true;
      }
      case 'close': close(s);return true;
      default: throw err(400,'Unsupported operation');
    }
  }
  const server=http.createServer(async(req,res)=>{
    const send=(status,result)=>{res.writeHead(status,{'content-type':'application/json','cache-control':'no-store'});res.end(JSON.stringify(result));};
    try {
      if(req.method!=='POST' || req.url!=='/v1/game')return send(404,{error:'Not found'});
      if(!authorized(req.headers.authorization))return send(401,{error:'Unauthorized'});
      if(req.headers.origin || req.headers['content-type']?.split(';')[0]!=='application/json')return send(400,{error:'Invalid request'});
      const len=Number(req.headers['content-length']);
      if(!Number.isInteger(len)||len<2||len>8192)return send(413,{error:'Invalid request size'});
      let size=0;const chunks=[];
      for await(const chunk of req){size+=chunk.length;if(size>8192)throw err(413,'Request too large');chunks.push(chunk);}
      let body;try{body=JSON.parse(Buffer.concat(chunks).toString('utf8'));}catch{throw err(400,'Invalid JSON');}
      const result=await dispatch(body);
      // Internal action arguments are retained only for idempotency, not returned to clients.
      if(obj(result)&&'argsKey' in result){const {argsKey,...publicResult}=result;return send(200,{result:publicResult});}
      send(200,{result});
    }catch(e){send(e.status||500,{error:e.status?e.message:'Gateway operation failed'});}
  });
  server.requestTimeout=10000;server.headersTimeout=5000;server.keepAliveTimeout=2000;
  server.on('close',()=>{clearInterval(sweep);if(session)close(session);});
  return server;
}
