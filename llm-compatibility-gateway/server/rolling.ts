import {DatabaseSync,type StatementSync} from 'node:sqlite';
import {mkdirSync,opendirSync,readFileSync,writeFileSync,unlinkSync,statfsSync,renameSync,mkdtempSync,rmSync,lstatSync} from 'node:fs';
import {join,dirname} from 'node:path';
import {tmpdir} from 'node:os';
import {gzipSync,gunzipSync} from 'node:zlib';
import {record,type RecordView} from './replay-package.js';
import {createHmac,timingSafeEqual} from 'node:crypto';
import {z} from 'zod';

const hours=z.number().int().min(1).max(8760);
export const retention={
  hours,errorHours:hours.default(168),sseHours:hours.default(24),pinHours:hours.default(168),
  debugHours:hours.max(24).default(2),metadataHours:hours.default(720),
  count:z.number().int().min(1).max(5000000),mib:z.number().int().min(1).max(1048576),
  requestKiB:z.number().int().min(1).max(4096).default(4096),
  freeMiB:z.number().int().min(1).max(10485760).default(10240),
  freePercent:z.number().int().min(1).max(95).default(15),
};
const schema=z.object(retention);
type Policy=z.infer<typeof schema>;
const hour=3600000,MiB=1048576;
const uuid=z.string().uuid();
const filename=/^[a-f0-9-]{36}\.gz(?:\.tmp)?$/;
export class Rolling {
  private dir:string;
  private temp:boolean;
  private used=0;
  private count=0;
  private block=4096;
  private lastClean=0;
  private free=0;
  private reserve=0;
  private paused=true;
  private insert:StatementSync;
  constructor(private db:DatabaseSync,file:string,private key:Buffer){
    this.temp=file===':memory:';
    this.dir=this.temp?mkdtempSync(join(tmpdir(),'gateway-roll-')):join(process.env.CAPTURE_DIR||dirname(file),'replay-bodies');
    mkdirSync(this.dir,{recursive:true,mode:0o700});
    if(!lstatSync(this.dir).isDirectory())throw Error('invalid capture directory');
    this.block=statfsSync(this.dir).bsize||4096;
    const columns=db.prepare('PRAGMA table_info(history)').all();
    for(const [k,t] of Object.entries({pin:'INTEGER DEFAULT 0',sse:'INTEGER DEFAULT 0',debug:'INTEGER DEFAULT 0',reason:'TEXT',signature:'BLOB',path:'TEXT'})){
      if(!columns.some(c=>c.name===k))db.exec('ALTER TABLE history ADD COLUMN '+k+' '+t);
    }
    db.exec(`CREATE UNIQUE INDEX IF NOT EXISTS capture_path ON history(path);
      CREATE INDEX IF NOT EXISTS capture_time ON history(time);
      CREATE INDEX IF NOT EXISTS capture_session ON history(principal,session);
      CREATE INDEX IF NOT EXISTS capture_task ON history(principal,task);
      CREATE INDEX IF NOT EXISTS capture_request ON history(requestId);
      PRAGMA wal_autocheckpoint=500; PRAGMA journal_size_limit=8388608;`);
    this.insert=this.db.prepare(`INSERT OR REPLACE INTO history(id,model,session,client,requestId,status,outcome,time,bytes,limited,data,task,attempt,principal,path,signature,pin,sse,debug,reason)
        VALUES (?,?,?,?,?,?,?,?,?,?,NULL,?,?,?,?,?,?,?,?,?)`);
    // A crash between the file and index commits must never leave unaccounted bodies.
    const check=db.prepare('SELECT 1 FROM history WHERE path=?');
    const scan=opendirSync(this.dir);
    try{
      for(let entry; (entry=scan.readSync());){
        const name=entry.name;
        if(entry.isFile()&&filename.test(name)&&!check.get(name))unlinkSync(join(this.dir,name));
      }
    }finally{scan.closeSync();}
    const totals=db.prepare('SELECT count(*) n,coalesce(sum(CAST((bytes+?-1)/? AS INTEGER)*?),0) b FROM history').get(this.block,this.block,this.block)!;
    this.count=Number(totals.n);this.used=Number(totals.b);
  }
  close(){if(this.temp)rmSync(this.dir,{recursive:true,force:true});}
  private charge(n:number){return Math.ceil(n/this.block)*this.block;}
  private space(p:Policy,size=0){
    this.paused=true;
    const fs=statfsSync(this.dir);
    this.free=fs.bavail*fs.bsize;
    this.reserve=Math.max(p.freeMiB*MiB,fs.blocks*fs.bsize*p.freePercent/100);
    this.paused=this.free-size<this.reserve;
    return !this.paused;
  }
  stats(){
    return {...this.db.prepare('SELECT min(time) oldest,coalesce(sum(bytes),0) compressed,coalesce(sum(limited),0) partial,count(distinct case when principal is not null then session end) sessions,count(case when outcome=\'error\' then 1 end) errors FROM history').get(),
      used:this.used,count:this.count,free:this.free,reserve:this.reserve,paused:this.paused,lastClean:this.lastClean};
  }
  private remove(id:string){
    const row=this.db.prepare('SELECT path,bytes FROM history WHERE id=?').get(id);
    if(!row)return;
    if(row.path){
      try{unlinkSync(join(this.dir,uuid.parse(id)+'.gz'));}
      catch(e){if((e as NodeJS.ErrnoException).code!=='ENOENT')throw e;}
    }
    this.db.prepare('DELETE FROM history WHERE id=?').run(id);
    this.used-=this.charge(Number(row.bytes));this.count--;
  }
  private room(p:Policy,size:number,adding:boolean,except=''){
    const max=p.mib*MiB;
    if(size>max)throw Error('quota');
    const target=this.used+size>=max*0.9?Math.max(size,Math.floor(max*0.8)):max;
    const now=Date.now();
    while(this.count+Number(adding)>p.count||this.used+size>target){
      let batch=this.db.prepare('SELECT id FROM history WHERE id<>? AND pin<=? ORDER BY time,rowid LIMIT 256').all(except,now);
      if(!batch.length)batch=this.db.prepare('SELECT id FROM history WHERE id<>? ORDER BY time,rowid LIMIT 256').all(except);
      if(!batch.length)throw Error('quota');
      for(const r of batch){
        this.remove(String(r.id));
        if(this.count+Number(adding)<=p.count&&this.used+size<=target)break;
      }
    }
  }
  private mac(id:string,bytes:Buffer){return createHmac('sha256',this.key).update(id).update(bytes).digest();}
  read(id:string){
    const row=this.db.prepare('SELECT data,signature FROM history WHERE id=?').get(uuid.parse(id));
    if(!row)throw Error('missing');
    if(row.data){
      const legacy=record.parse(JSON.parse(String(row.data)));
      if(legacy.id!==id)throw Error('identity');
      return legacy;
    }
    const path=join(this.dir,id+'.gz');
    const info=lstatSync(path);
    if(!info.isFile()||info.size>5*MiB)throw Error('integrity');
    const bytes=readFileSync(path);
    if(!timingSafeEqual(this.mac(id,bytes),row.signature as Uint8Array))throw Error('integrity');
    const view=record.parse(JSON.parse(gunzipSync(bytes,{maxOutputLength:4*MiB}).toString()));
    if(view.id!==id)throw Error('identity');
    return view;
  }
  save(row:RecordView,alias:string,p:Policy,replace=false,pin=0){
    const id=uuid.parse(row.id);
    const name=id+'.gz',path=join(this.dir,name);
    let json=JSON.stringify(row);
    if(Buffer.byteLength(json)>p.requestKiB*1024){
      row.inbound={...row.inbound,messages:[],tools:[],limited:true};
      delete row.forwarded;delete row.diagnostic;
      for(const side of [row.upstream,row.gateway]){side.parts=[];side.events=[];side.links=[];delete side.ms;delete side.fallback;side.limited=true;}
      json=JSON.stringify(row);
      if(Buffer.byteLength(json)>p.requestKiB*1024)throw Error('oversize');
    }
    const bytes=gzipSync(json,{level:1});
    const charge=this.charge(bytes.length);
    if(!this.space(p,charge))throw Error('disk');
    this.room(p,charge,!replace,id);
    const limited=row.inbound.limited||row.forwarded?.limited||row.upstream.limited||row.gateway.limited;
    const sig=this.mac(id,bytes);
    const target=replace?path+'.tmp':path;
    let created=false;
    try{
      writeFileSync(target,bytes,{mode:0o600,flag:'wx'});created=true;
      if(replace)renameSync(target,path);
      const previous=replace?Number(this.db.prepare('SELECT bytes FROM history WHERE id=?').get(id)?.bytes):0;
      const reason=row.finding??row.error??null;
      this.insert.run(id,alias,row.session??null,row.client,row.requestId??null,row.status,
        reason?'error':row.outcome,row.time,bytes.length,limited?1:0,row.task??null,row.attempt??null,row.principal??null,name,sig,pin,
        row.inbound.stream&&!row.fragmentsExpired?1:0,row.diagnostic?1:0,reason);
      this.used+=charge-this.charge(previous);if(!replace)this.count++;
    }catch(e){
      if(created&&replace){try{unlinkSync(path);}catch{}}
      try{if((e as NodeJS.ErrnoException).code!=='EEXIST')unlinkSync(target);}catch{}
      throw e;
    }
  }
  clean(p:Policy,purge=false){
    const now=Date.now();
    this.space(p);
    const expired=this.db.prepare(`SELECT id FROM history WHERE pin<=? AND
      (? OR (time<CASE WHEN outcome='error' THEN ? ELSE ? END)) LIMIT 512`);
    for(;;){
      const rows=expired.all(now,purge?1:0,now-p.errorHours*hour,now-p.hours*hour);
      for(const r of rows)this.remove(String(r.id));
      if(rows.length<512)break;
    }
    this.room(p,0,false);
    const before=now-p.sseHours*hour;
    const rows=this.db.prepare(`SELECT id,model,pin,time,sse,debug,data IS NOT NULL AS legacy FROM history WHERE data IS NOT NULL OR
      (sse=1 AND time<? AND pin<=?) OR (debug=1 AND time<?)`).all(before,now,now-p.debugHours*hour);
    for(const r of rows){
      const id=String(r.id);
      try{
        const view=this.read(id);
        if(view.time<now-p.debugHours*hour)delete view.diagnostic;
        if(view.inbound.stream&&view.time<before&&Number(r.pin)<=now){
          for(const side of [view.upstream,view.gateway]){
            delete side.ms;
            side.events=side.events.filter(e=>e!=='data'&&e!=='metadata');
            for(const {data} of side.parts){
              const frames=data.frames;
              const calls=frames.flatMap(f=>f.calls??[]);
              data.frames=[{text:frames.map(f=>f.text).join(''),reason:frames.find(f=>f.reason)?.reason,
                end:frames.at(-1)?.end,calls:calls.length&&calls.length<=128?calls:undefined}];
            }
            side.limited=true;
          }
          view.fragmentsExpired=true;
        }
        this.save(view,String(r.model),p,true,Number(r.pin));
      }catch{
        // Never lose existing legacy records during a failed or space-constrained migration.
        if(!r.legacy)this.remove(id);
      }
    }
    this.lastClean=now;
  }
}
