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
const rule=z.object({mode:scope,principal:z.string().regex(/^[a-f0-9]{32}$/).optional(),
  target:z.string().regex(/^[a-f0-9]{32}$/).optional(),model:z.string().min(1).max(240).optional(),
  hours:z.number().int().min(1).max(8760),count:z.number().int().min(1).max(2000),mib:z.number().int().min(1).max(15),
  version:z.number().int().nonnegative()}).strict();
const update=rule.extend({target:z.string().regex(/^[A-Za-z0-9_-]{1,128}$/).optional()});
type Client={id:string;mode:string;capturePrincipal?:{tenant:string;user:string}};
const controls=`CREATE TABLE IF NOT EXISTS capture_policy(id INTEGER PRIMARY KEY CHECK(id=1),value TEXT)`;
const filter=z.object({task:z.string().max(128).optional(),principal:z.string().max(32).optional(),model:z.string().max(240).optional(),request:z.string().max(256).optional(),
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
const issue=(status:number,message:string)=>new GatewayError(status,'capture_history',message);
function setting(name:string,value:number,max:number){
  return z.coerce.number().int().min(1).max(max).parse(process.env[name]??value);
}

export class History {
  private db:DatabaseSync;
  private busy=false;
  private nextClean=0;
  private timer:ReturnType<typeof setInterval>;
  private readonly defaults={hours:setting('CAPTURE_HOURS',168,8760),count:setting('CAPTURE_COUNT',1000,2000),
    mib:setting('CAPTURE_MIB',12,15)};
  private readonly principals=new Map<string,string>();
  private readonly choices:{value:string;label:string}[]=[];
  private current():z.infer<typeof rule>{
    const row=this.db.prepare('SELECT value FROM capture_policy WHERE id=1').get();
    return rule.parse(JSON.parse(String(row!.value)));
  }
  private change(next:z.infer<typeof rule>,actor:string){
    const result=this.db.prepare("UPDATE capture_policy SET value=? WHERE id=1 AND json_extract(value,'$.version')=?")
      .run(JSON.stringify({...next,version:next.version+1}),next.version);
    if(!result.changes)throw issue(409,'捕获策略已变更，请重新查询');
    this.audit(actor,'capture-'+next.mode,true,0,'');
  }
  claim(client:string,model:string,trace?:Record<string,string>){
    const policy=this.current();
    const principal=this.principals.get(client);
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
    const next=update.parse(payload);
    if(next.principal&&!this.choices.some(c=>c.value===next.principal))throw issue(400,'无效的关联范围');
    if(next.mode==='session'||next.mode==='task'){
      if(!next.principal||!next.target)throw issue(400,'请选择已绑定客户端并输入 Runtime 原始 ID');
      next.target=link(this.key,next.mode+'/'+next.principal)(next.target);
    }else delete next.target;
    this.change(rule.parse(next),actor);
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
    this.db.exec(controls);
    this.db.prepare('INSERT OR IGNORE INTO capture_policy VALUES (1,?)').run(JSON.stringify({...this.defaults,mode:'continuous',version:0}));
    for(const client of clients){
      const p=client.capturePrincipal;
      if(client.mode!=='runtime_managed'||!p)continue;
      const value=link(key,'principal')(JSON.stringify([client.id,p.tenant,p.user]))!;
      this.principals.set(client.id,value);
      this.choices.push({label:client.id,value});
    }
    this.clean();
    this.timer=setInterval(()=>{try{this.clean();}catch{console.error('Capture retention failed');}},60000).unref();
  }
  close(){clearInterval(this.timer);this.db.close();}
  get policy(){return this.current();}
  clean(){
    this.db.prepare('DELETE FROM history WHERE time<?').run(Date.now()-this.policy.hours*3600000);
    this.db.prepare(`DELETE FROM history WHERE rowid IN (SELECT rowid FROM (
      SELECT rowid,row_number() OVER w AS n,sum(bytes) OVER w AS size FROM history
      WINDOW w AS (ORDER BY time DESC,rowid DESC)) WHERE n>? OR size>?)`).run(this.policy.count,this.policy.mib*1048576);
    this.db.prepare('DELETE FROM operations WHERE time<? OR rowid IN (SELECT rowid FROM operations ORDER BY rowid DESC LIMIT -1 OFFSET 5000)').run(Date.now()-30*86400000);
  }
  save(row:RecordView,alias:string){
    let json=JSON.stringify(row);
    if(Buffer.byteLength(json)>1000000){
      row.inbound={...row.inbound,messages:[],tools:[],limited:true};
      delete row.forwarded;
      for(const side of [row.upstream,row.gateway]){side.parts=[];side.limited=true;}
      json=JSON.stringify(row);
    }
    const limited=row.inbound.limited||row.forwarded?.limited||row.upstream.limited||row.gateway.limited;
    this.db.prepare('INSERT INTO history(id,model,session,client,requestId,status,outcome,time,bytes,limited,data,task,attempt,principal) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)').run(row.id,alias,row.session??null,row.client,
      row.requestId??null,row.status,row.outcome,row.time,Buffer.byteLength(json),limited?1:0,json,row.task??null,row.attempt??null,row.principal??null);
    const {count,mib}=this.policy;
    const totals=this.db.prepare('SELECT COUNT(*) AS n,SUM(bytes) AS size FROM history').get()!;
    if(Number(totals.n)>count||Number(totals.size)>mib*1048576||Date.now()>=this.nextClean){
      this.clean();
      this.nextClean=Date.now()+60000;
    }
  }
  private list(f:z.infer<typeof filter>){
    this.clean();
    const rows=this.db.prepare('SELECT id,model,session,client,requestId,status,outcome,time,bytes,limited,principal,task,attempt FROM history ORDER BY time DESC,rowid DESC').all() as Row[];
    const lookup=new Map<string,string|undefined>();
    const match=(r:Row,kind:'session'|'task'|'request',value?:string)=>{
      if(!value)return true;
      const stored=kind==='request'?r.requestId:r[kind];
      if(!stored)return false;
      if(stored===value)return true;
      const scope=kind+'/'+(r.principal??r.id);
      if(!lookup.has(scope))lookup.set(scope,link(this.key,scope)(value));
      return stored===lookup.get(scope)||(!r.principal&&stored===link(this.key,kind)(value));
    };
    return rows.filter(r=>(!f.model||r.model===f.model)&&(!f.status||f.status===r.outcome)
      &&(!f.principal||r.principal===f.principal)
      &&(r.id===f.request||match(r,'request',f.request))
      &&match(r,'task',f.task)&&match(r,'session',f.session)
      &&(f.from===undefined||r.time>=f.from)&&(f.to===undefined||r.time<=f.to));
  }
  private group(kind:'task'|'session',id:string){
    const rows=this.list({});
    const anchor=rows.find(r=>r.id===id);
    if(!anchor?.principal||!anchor[kind])throw issue(404,'缺少可信身份或 Runtime 标识');
    return rows.filter(r=>r.client===anchor.client&&r.principal===anchor.principal&&r[kind]===anchor[kind]);
  }
  private read(id:string):RecordView{
    const row=this.db.prepare('SELECT data FROM history WHERE id=? AND time>=?').get(id,Date.now()-this.policy.hours*3600000);
    if(!row)throw issue(404,'捕获已过期或不存在');
    return JSON.parse(String(row.data));
  }
  private archive(input:z.infer<typeof selection>){
    let rows=this.list(input.scope==='filter'?input.filter:{});
    if(input.scope==='selection'){
      const ids=new Set(input.ids);
      rows=rows.filter(r=>ids.has(r.id));
      if(ids.size!==rows.length)throw issue(409,'所选记录有变动，请刷新');
    }else if(input.scope==='session'||input.scope==='task'){
      rows=this.group(input.scope,input.id);
    }
    if(rows.length>1&&(!rows[0].principal||rows.some(r=>r.client!==rows[0].client||r.principal!==rows[0].principal)))
      throw issue(409,'批量导出需要同一个可信身份范围。请选择一个绑定客户端或单条导出');
    if(!rows.length)throw issue(404,'没有匹配的捕获记录');
    const records=rows.reverse().map(r=>this.read(r.id));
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
    const root='/admin/request-capture/history';
    admin.addHook('onClose',async()=>this.close());
    admin.addContentTypeParser('application/zip',{parseAs:'buffer',bodyLimit:limit+256},(_req,b,done)=>done(null,b));
    admin.post(root+'/policy',async req=>this.configure(req.body,owner(req)));
    admin.post(root+'/timeline',async req=>{
      const {id}=z.object({id:z.string().uuid()}).strict().parse(req.body);
      const rows=this.group('session',id).reverse();
      this.audit(owner(req),'timeline',true,rows.length,id);
      return {rows};
    });
    const query=filter.extend({page:z.number().int().positive().optional(),size:z.number().int().min(1).max(100).optional()});
    admin.post(root,async req=>{
      const {page=1,size,...criteria}=query.parse(req.body);
      const all=this.list(criteria);
      const current=size?Math.min(page,Math.max(1,Math.ceil(all.length/size))):1;
      return {principals:this.choices,rows:size?all.slice((current-1)*size,current*size):all,
        page:current,total:all.length,policy:this.policy,
        audit:this.db.prepare('SELECT * FROM operations ORDER BY rowid DESC LIMIT 20').all()};
    });
    for(const action of ['detail','diagnose','export','import']){
      admin.post(root+'/'+action,{bodyLimit:action==='import'?limit+256:250000},async(req,reply)=>{
        let count=0,ok=false,digest='';
        try{
          if(action==='export'){
            const result=this.archive(selection.parse(req.body));
            digest=createHash('sha256').update(result.bytes).digest('hex');
            count=result.count;ok=true;
            reply.type('application/zip').header('Content-Disposition','attachment; filename="replay.zip"');
            return result.bytes;
          }
          if(action==='import'){
            if(!Buffer.isBuffer(req.body))throw issue(400,'请上传 ZIP');
            digest=createHash('sha256').update(req.body).digest('hex');
            const rows=await this.replay(req.body,z.object({parser:parserName}).strict().parse(req.query).parser);
            count=rows.length;ok=true;return {rows};
          }
          const {id,parser}=z.object({id:z.string().uuid(),parser:parserName}).strict().parse(req.body);
          const row=this.read(id);
          digest=id;
          const result=action==='detail'?row:(await this.replay(this.archive({scope:'selection',ids:[id]}).bytes,parser))[0];
          ok=true;count=1;return result;
        }finally{
          this.audit(owner(req),action,ok,count,digest);
        }
      });
    }
  }
}
