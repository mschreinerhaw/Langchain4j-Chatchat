import {mask} from './field-replay.js';
import {Rolling,retention} from './rolling.js';
import {DatabaseSync} from 'node:sqlite';
import {Worker} from 'node:worker_threads';
import {createHash} from 'node:crypto';
import type {FastifyInstance,FastifyRequest} from 'fastify';
import {z} from 'zod';
import {link} from './history-capture.js';
import {parserName,type RecordView} from './replay-package.js';
import {limit,pack} from './replay-zip.js';
import {GatewayError} from './config.js';

const scope=z.enum(['off','once','continuous','task','session']);
const clientRef=z.string().regex(/^[a-f0-9]{32}$/).optional();
const rule=z.object({mode:scope,principal:z.string().regex(/^[a-f0-9]{32}$/).optional(),
  client:clientRef,
  target:z.string().regex(/^[a-f0-9]{32}$/).optional(),model:z.string().min(1).max(240).optional(),
  ...retention,deepUntil:z.number().int().nonnegative().optional(),
  version:z.number().int().nonnegative()}).strict();
export type Policy=z.infer<typeof rule>;
const update=rule.omit({deepUntil:true}).extend({deep:z.boolean().optional(),target:z.string().regex(/^[A-Za-z0-9_-]{1,128}$/).optional()});
type Client={id:string;mode:string;capturePrincipal?:{tenant:string;user:string}};
const controls=`CREATE TABLE IF NOT EXISTS capture_policy(id INTEGER PRIMARY KEY CHECK(id=1),value TEXT)`;
const filter=z.object({task:z.string().max(128).optional(),principal:z.string().max(32).optional(),model:z.string().max(240).optional(),request:z.string().max(256).optional(),
  client:clientRef,
  session:z.string().max(256).optional(),status:z.enum(['normal','error']).optional(),
  from:z.number().int().nonnegative().optional(),to:z.number().int().nonnegative().optional()}).strict();
const selection=z.discriminatedUnion('scope',[
  z.object({scope:z.literal('selection'),ids:z.array(z.string().uuid()).min(1).max(2000)}).strict(),
  z.object({scope:z.literal('filter'),filter}).strict(),
  z.object({scope:z.literal('task'),id:z.string().uuid()}).strict(),
  z.object({scope:z.literal('session'),id:z.string().uuid()}).strict()
]);
type Row={id:string;task:string|null;attempt:string|null;principal:string|null;model:string;session:string|null;client:string;requestId:string|null;status:number;
  outcome:string;time:number;bytes:number;limited:number};
const fields='id,model,session,client,requestId,status,outcome,time,bytes,limited,principal,task,attempt,pin,reason,debug';
const issue=(status:number,message:string)=>new GatewayError(status,'capture_history',message);
function setting(name:string,value:number,max:number){
  return z.coerce.number().int().min(1).max(max).parse(process.env[name]??value);
}

// Reapply the protocol allowlist to free strings, including legacy records.
// Join split names/arguments first, then restore the original frame count.
function sanitizeExport(row:RecordView){
  const names=new Map<string,string>();
  for(const request of [row.inbound,row.forwarded]){
    if(!request)continue;
    for(const fn of request.tools){
      names.set(fn.name,fn.name);
      for(const {key} of fn.properties)names.set(key,key);
    }
    for(const message of request.messages)for(const call of message.calls??[]){
      if(call.args)call.args=mask(call.args,names);
    }
  }
  const redact=(items:{text:string}[])=>{
    const raw=items.map(x=>x.text).join('');
    if(!raw)return;
    const safe=mask(raw,names);
    let offset=0;
    for(const x of items){
      const from=Math.round(offset*safe.length/raw.length);
      offset+=x.text.length;
      x.text=safe.slice(from,Math.round(offset*safe.length/raw.length));
    }
  };
  for(const side of [row.upstream,row.gateway]){
    if(side.fallback)side.fallback=mask(side.fallback,names);
    for(const {data} of side.parts){
      redact(data.frames);
      const groups=new Map<number,{args?:string}[]>();
      for(const frame of data.frames)for(const call of frame.calls??[]){
        if(call.args===undefined)continue;
        const group=groups.get(call.index)??[];
        group.push(call);groups.set(call.index,group);
      }
      for(const group of groups.values()){
        const parts=group.map(c=>({text:c.args!}));
        redact(parts);
        group.forEach((c,i)=>c.args=parts[i].text);
      }
    }
  }
  return row;
}

export class History {
  private db:DatabaseSync;
  private busy=false;
  private disk:Rolling;
  private cached?:Policy;
  private timer:ReturnType<typeof setInterval>;
  private readonly defaults={hours:setting('CAPTURE_HOURS',24,8760),count:setting('CAPTURE_COUNT',1000000,5000000),
    mib:setting('CAPTURE_MIB',10240,1048576)};
  private readonly principals=new Map<string,string>();
  private readonly clients:{value:string;label:string;bound:boolean}[]=[];
  private readonly choices:{value:string;label:string}[]=[];
  private current():z.infer<typeof rule>{
    if(this.cached)return this.cached;
    const row=this.db.prepare('SELECT value FROM capture_policy WHERE id=1').get();
    return this.cached=rule.parse(JSON.parse(String(row!.value)));
  }
  private change(next:z.infer<typeof rule>,actor:string){
    const result=this.db.prepare("UPDATE capture_policy SET value=? WHERE id=1 AND json_extract(value,'$.version')=?")
      .run(JSON.stringify({...next,version:next.version+1}),next.version);
    this.cached=undefined;
    if(!result.changes)throw issue(409,'捕获策略已变更，请重新查询');
    this.audit(actor,'capture-'+next.mode,true,0,'');
  }
  claim(client:string,model:string,trace?:Record<string,string>){
    const policy=this.current();
    const principal=this.principals.get(client);
    if(policy.client&&(principal||policy.client!==link(this.key,'client')(client)))return;
    if(policy.mode==='off'||policy.model&&policy.model!==model||policy.principal&&policy.principal!==principal)return;
    if(policy.mode==='task'||policy.mode==='session'){
      const raw=trace?.[policy.mode+'Id'];
      if(!principal||!raw||policy.target!==link(this.key,policy.mode+'/'+principal)(raw))return;
    }
    // Claim on admission, before awaiting proxy I/O. SQLite CAS prevents double claims.
    if(policy.mode==='once')this.change({...policy,mode:'off'},'auto');
    return {principal};
  }
  private configure(payload:unknown,actor:string){
    const {deep,...next}=update.parse(payload);
    if(deep&&next.mode!=='session')throw issue(400,'深度诊断必须限定会话');
    if(next.principal&&!this.choices.some(c=>c.value===next.principal))throw issue(400,'无效的关联范围');
    if(next.client&&(next.principal||!this.clients.some(c=>c.value===next.client&&!c.bound)))
      throw issue(400,'客户端范围已变更，请重新选择客户端');
    if(next.mode==='session'||next.mode==='task'){
      if(!next.principal||!next.target)throw issue(400,'请选择已绑定客户端并输入 Runtime 原始 ID');
      next.target=link(this.key,next.mode+'/'+next.principal)(next.target);
    }else delete next.target;
    this.change(rule.parse({...next,deepUntil:deep?Date.now()+next.debugHours*3600000:undefined}),actor);
    this.clean();
    return this.current();
  }
  constructor(file:string,private key:Buffer,clients:Client[]=[]){
    this.db=new DatabaseSync(file);
    this.db.exec(`PRAGMA journal_mode=WAL; PRAGMA synchronous=NORMAL; PRAGMA secure_delete=ON;
      CREATE TABLE IF NOT EXISTS history(id TEXT PRIMARY KEY,model TEXT,session TEXT,client TEXT,
        requestId TEXT,status INTEGER,outcome TEXT,time INTEGER,bytes INTEGER,limited INTEGER,data TEXT);
      CREATE TABLE IF NOT EXISTS operations(time INTEGER,actor TEXT,action TEXT,ok INTEGER,count INTEGER,digest TEXT);`);
    const columns=this.db.prepare('PRAGMA table_info(history)').all();
    for(const key of ['task','attempt','principal']){
      if(!columns.some(c=>c.name===key))this.db.exec('ALTER TABLE history ADD COLUMN '+key+' TEXT');
    }
    this.db.function('capture_ref',(kind,id,value)=>link(key,kind+'/'+id)(value)??null);
    this.db.exec(controls+'; CREATE INDEX IF NOT EXISTS history_client_time ON history(client,time)');
    this.disk=new Rolling(this.db,file,key);
    this.db.prepare('INSERT OR IGNORE INTO capture_policy VALUES (1,?)').run(JSON.stringify({...this.defaults,mode:process.env.CAPTURE_MODE==='off'?'off':'continuous',version:0}));
    const old=this.current();
    if(old.version===0&&old.count===1000&&old.hours===168&&old.mib===12)
      this.db.prepare('UPDATE capture_policy SET value=? WHERE id=1').run(JSON.stringify({...old,...this.defaults}));
    this.cached=undefined;
    for(const client of clients){
      const p=client.capturePrincipal;
      this.clients.push({label:client.id,value:link(key,'client')(client.id)!,bound:client.mode==='runtime_managed'&&!!p});
      if(client.mode!=='runtime_managed'||!p)continue;
      const value=link(key,'principal')(JSON.stringify([client.id,p.tenant,p.user]))!;
      this.principals.set(client.id,value);
      this.choices.push({label:client.id,value});
    }
    this.clean();
    this.timer=setInterval(()=>{try{this.clean();}catch{console.error('Capture retention failed');}},60000).unref();
  }
  close(){clearInterval(this.timer);this.disk.close();this.db.close();}
  get policy(){return this.current();}
  get principalsByClient(){return this.principals;}
  get stats(){return this.disk.stats();}
  clean(purge=false){
    const policy=this.policy;
    if(policy.deepUntil&&policy.deepUntil<=Date.now())this.change({...policy,mode:'off',deepUntil:undefined},'auto');
    this.disk.clean(policy,purge);
    this.db.prepare('DELETE FROM operations WHERE time<? OR rowid IN (SELECT rowid FROM operations ORDER BY rowid DESC LIMIT -1 OFFSET 5000)').run(Date.now()-30*86400000);
  }
  save(row:RecordView,alias:string){
    const p=this.policy;
    if(row.time<Date.now()-(row.finding||row.outcome==='error'?p.errorHours:p.hours)*3600000)return;
    let pin=0;
    if(row.session&&row.principal)pin=Number(this.db.prepare('SELECT max(pin) AS pin FROM history WHERE principal=? AND session=? AND client=?').get(row.principal,row.session,row.client)?.pin??0);
    this.disk.save(row,alias,p,false,pin);
  }
  private list(f:z.infer<typeof filter>,page=1,size?:number,ids?:string[]){
    const where:string[]=[],args:(string|number)[]=[];
    for(const [key,value] of Object.entries({model:f.model,client:f.client,principal:f.principal,outcome:f.status})){
      if(value){where.push(key+'=?');args.push(value);}
    }
    if(ids){where.push('id IN (SELECT value FROM json_each(?))');args.push(JSON.stringify(ids));}
    if(f.from!==undefined){where.push('time>=?');args.push(f.from);}
    if(f.to!==undefined){where.push('time<=?');args.push(f.to);}
    for(const kind of ['session','task','request'] as const){
      const value=f[kind];
      if(!value)continue;
      const column=kind==='request'?'requestId':kind;
      const principals=f.principal?[f.principal]:this.db.prepare('SELECT DISTINCT principal FROM history WHERE principal IS NOT NULL').all().map(r=>String(r.principal));
      const hashes=principals.map(p=>link(this.key,kind+'/'+p)(value));
      const conditions=[column+' IN (SELECT value FROM json_each(?))'];
      args.push(JSON.stringify([value,...hashes]));
      if(!f.principal){
        conditions.push('(principal IS NULL AND ('+column+'=? OR '+column+'=capture_ref(?,id,?)))');
        args.push(link(this.key,kind)(value)!,kind,value);
      }
      if(kind==='request'){conditions.push('id=?');args.push(value);}
      where.push('('+conditions.join(' OR ')+')');
    }
    const clause=where.length?' WHERE '+where.join(' AND '):'';
    const total=Number(this.db.prepare('SELECT count(*) n FROM history'+clause).get(...args)!.n);
    const current=size?Math.min(page,Math.max(1,Math.ceil(total/size))):1;
    const rows=this.db.prepare('SELECT '+fields+' FROM history'+clause+' ORDER BY time DESC,rowid DESC LIMIT ? OFFSET ?')
      .all(...args,size??2001,size?(current-1)*size:0) as Row[];
    let exportable=total===1;
    if(total>1&&total<=2000&&rows[0]?.principal){
      const all=total===rows.length?rows:this.db.prepare('SELECT client,principal FROM history'+clause).all(...args);
      exportable=all.every(r=>r.client===rows[0].client&&r.principal===rows[0].principal);
    }
    return {rows,total,page:current,exportable};
  }
  private anchor(kind:'task'|'session',id:string){
    const anchor=this.db.prepare('SELECT '+fields+' FROM history WHERE id=?').get(id) as Row|undefined;
    if(!anchor?.principal||!anchor[kind])throw issue(404,'缺少可信身份或 Runtime 标识');
    return anchor;
  }
  private group(kind:'task'|'session',id:string){
    const a=this.anchor(kind,id);
    return this.db.prepare('SELECT '+fields+' FROM history WHERE principal=? AND client=? AND '+kind+'=? ORDER BY time DESC,rowid DESC LIMIT 2001')
      .all(a.principal,a.client,a[kind]) as Row[];
  }
  private read(id:string):RecordView{
    try{return this.disk.read(id);}catch{throw issue(404,'报文已清理或完整性校验失败');}
  }
  private archive(input:z.infer<typeof selection>){
    let rows:Row[];
    if(input.scope==='selection'){
      const ids=new Set(input.ids);
      rows=this.list({},1,undefined,[...ids]).rows;
      if(ids.size!==rows.length)throw issue(409,'所选记录有变动，请刷新');
    }else if(input.scope==='session'||input.scope==='task'){
      rows=this.group(input.scope,input.id);
    }else rows=this.list(input.filter).rows;
    if(rows.length>1&&(!rows[0].principal||rows.some(r=>r.client!==rows[0].client||r.principal!==rows[0].principal)))
      throw issue(409,'这些记录未绑定同一可信身份，请在每条记录右侧单独导出 ZIP。选择客户端本身不会建立身份绑定。');
    if(!rows.length)throw issue(404,'没有匹配的捕获记录');
    if(rows.length>2000)throw issue(413,'超过 2000 条，请缩小范围');
    let size=0;
    const records=rows.reverse().map(r=>{
      const data=sanitizeExport(this.read(r.id));
      size+=Buffer.byteLength(JSON.stringify(data))+1;
      if(size>limit-256)throw issue(413,'回放包超过 16 MiB，请分批导出');
      return data;
    });
    return {count:records.length,bytes:pack(Buffer.from(JSON.stringify({format:'gateway-replay-v2',scope:input.scope,records})))};
  }
  private async replay(bytes:Buffer,parser?:string):Promise<unknown[]>{
    if(this.busy)throw issue(429,'已有回放任务');
    this.busy=true;
    try{
      const worker=new Worker(new URL('./history-worker.js',import.meta.url),{workerData:{bytes,parser},
        env:{},execArgv:[],resourceLimits:{maxOldGenerationSizeMb:192,stackSizeMb:4}});
      try{
        return await new Promise<unknown[]>((resolve,reject)=>{
          const fail=()=>reject(issue(422,'回放包格式、完整性、资源限制或解析器校验失败'));
          const timer=setTimeout(fail,30000);
          worker.once('message',rows=>Array.isArray(rows)?resolve(rows):fail());
          worker.once('error',fail);
          worker.once('exit',()=>{clearTimeout(timer);fail();});
        });
      }finally{await worker.terminate();}
    }finally{this.busy=false;}
  }
  audit(actor:string,action:string,ok:boolean,count:number,digest:string){
    this.db.prepare('INSERT INTO operations VALUES (?,?,?,?,?,?)').run(Date.now(),link(this.key,'actor')(actor)??'unknown',action,ok?1:0,count,digest);
  }
  register(admin:FastifyInstance,owner:(req:FastifyRequest)=>string){
    routes(admin,owner,(...args)=>this.execute(...args),async()=>this.close());
  }
  async execute(action:string,body:unknown,actor:string,params?:unknown){
    if(action==='stats')return {storage:this.stats,version:this.policy.version};
    if(action==='policy')return this.configure(body,actor);
    if(action==='clean'){
      const {purge}=z.object({purge:z.boolean()}).strict().parse(body);
      this.audit(actor,purge?'purge-unpinned':'cleanup',true,0,'');
      this.clean(purge);
      return this.stats;
    }
    if(action==='pin'){
      const {id,keep}=z.object({id:z.string().uuid(),keep:z.boolean()}).strict().parse(body);
      const anchor=this.anchor('session',id);
      const pin=keep?Date.now()+this.policy.pinHours*3600000:0;
      const n=this.db.prepare('UPDATE history SET pin=? WHERE principal=? AND client=? AND session=?').run(pin,anchor.principal,anchor.client,anchor.session).changes;
      this.audit(actor,keep?'pin':'unpin',true,Number(n),id);
      return {pin};
    }
    if(action==='timeline'){
      const {id}=z.object({id:z.string().uuid()}).strict().parse(body);
      const rows=this.group('session',id).reverse();
      if(rows.length>2000)throw issue(413,'会话超过 2000 条，请使用会话筛选分页查看');
      this.audit(actor,'timeline',true,rows.length,id);
      return {rows};
    }
    const query=filter.extend({page:z.number().int().positive().optional(),size:z.number().int().min(1).max(100).optional()});
    if(action==='list'){
      const {page=1,size,...criteria}=query.parse(body);
      return {clients:this.clients,principals:this.choices,...this.list(criteria,page,size),policy:this.policy,storage:this.stats,
        audit:this.db.prepare('SELECT * FROM operations ORDER BY rowid DESC LIMIT 20').all()};
    }
    let count=0,ok=false,digest='';
    try{
      if(action==='export'){
        const result=this.archive(selection.parse(body));
        digest=createHash('sha256').update(result.bytes).digest('hex');
        count=result.count;ok=true;

        return result.bytes;
      }
      if(action==='import'){
        if(!Buffer.isBuffer(body))throw issue(400,'请上传 ZIP');
        digest=createHash('sha256').update(body).digest('hex');
        const rows=await this.replay(body,z.object({parser:parserName}).strict().parse(params).parser);
        count=rows.length;ok=true;return {rows};
      }
      const {id,parser}=z.object({id:z.string().uuid(),parser:parserName}).strict().parse(body);
      const row=this.read(id);
      digest=id;
      const result=action==='detail'?row:(await this.replay(this.archive({scope:'selection',ids:[id]}).bytes,parser))[0];
      ok=true;count=1;return result;
    }finally{
      this.audit(actor,action,ok,count,digest);
    }
  }
}
export function routes(admin:FastifyInstance,owner:(req:FastifyRequest)=>string,
  execute:(action:string,body:unknown,actor:string,params?:unknown)=>Promise<unknown>,close:()=>Promise<void>){
  const root='/admin/request-capture/history';
  admin.addHook('onClose',close);
  admin.addContentTypeParser('application/zip',{parseAs:'buffer',bodyLimit:limit+256},(_req,b,done)=>done(null,b));
  for(const action of ['list','stats','policy','timeline','pin','clean','detail','diagnose','export','import']){
    admin.post(action==='list'?root:root+'/'+action,{bodyLimit:action==='import'?limit+256:250000},async(req,reply)=>{
      if(action==='import'&&!Buffer.isBuffer(req.body))throw issue(400,'请上传 ZIP');
      const result=await execute(action,req.body,owner(req),req.query);
      if(action==='export'){
        reply.type('application/zip').header('Content-Disposition','attachment; filename="replay.zip"');
        return Buffer.from(result as Uint8Array);
      }
      return result;
    });
  }
}
