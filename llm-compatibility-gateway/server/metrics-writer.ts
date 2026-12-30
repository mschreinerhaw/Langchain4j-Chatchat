import {parentPort,workerData,Worker} from 'node:worker_threads';
import {DatabaseSync} from 'node:sqlite';
import {summarizeTraffic,type TrafficRange,type TrafficTrend} from './traffic.js';
import {readTraffic} from './config.js';

// Keep essential monitoring independent of the body store, even when its volume is unavailable.
if(parentPort){
  const port=parentPort;
  const db=new DatabaseSync(workerData.file);
  db.exec('PRAGMA busy_timeout=250; PRAGMA synchronous=NORMAL; PRAGMA wal_autocheckpoint=500');
  const insert=db.prepare('INSERT INTO metrics VALUES (?,?,?)');
  let hours=720;
  const cleanup=setInterval(()=>{
    try{
      const expiry=new Date(Date.now()-hours*3600000).toISOString();
      db.prepare('DELETE FROM metrics WHERE rowid IN (SELECT rowid FROM metrics WHERE time<? LIMIT 10000)').run(expiry);
    }catch{console.error('Metadata cleanup failed');}
  },60000).unref();
  port.on('message',m=>{
    if(m.hours){hours=m.hours;return;}
    if(m.close){clearInterval(cleanup);db.close();port.close();return;}
    if(m.range){
      try{port.postMessage({serial:m.serial,traffic:readTraffic(db,m.range)});}
      catch{port.postMessage({serial:m.serial});}
      return;
    }
    let failed=false;
    try{
      db.exec('BEGIN IMMEDIATE');
      for(const [id,time,data] of m.rows)insert.run(id,time,data);
      db.exec('COMMIT');
    }catch{
      failed=true;
      if(db.isTransaction)db.exec('ROLLBACK');
    }
    port.postMessage({count:m.rows.length,failed});
  });
}

export class MetricQueue {
  private worker?:Worker;
  private rows:string[][]=[];
  private count=0;
  private serial=0;
  private waiting=new Map<number,(value?:TrafficTrend)=>void>();
  private timer:ReturnType<typeof setTimeout>|undefined;
  private closed=false;
  private hours=720;
  lost=0;
  constructor(private file:string){this.start();}
  private start(){
    if(this.closed)return;
    const retry=()=>{
      this.worker=undefined;
      this.lost+=this.count;
      this.count=0;this.rows=[];
      for(const finish of this.waiting.values())finish();
      if(!this.closed)setTimeout(()=>this.start(),5000).unref();
    };
    try{
      const w=new Worker(new URL('./metrics-writer.js',import.meta.url),{workerData:{file:this.file},env:{},execArgv:[]});
      this.worker=w;
      w.once('exit',retry);
      w.on('error',()=>console.error('Metrics worker unavailable'));
      w.on('message',m=>{
        if(m.serial)this.waiting.get(m.serial)?.(m.traffic);
        else{this.count-=m.count;if(m.failed)this.lost+=m.count;}
      });
      this.retention(this.hours);
    }catch{retry();}
  }
  retention(hours:number){
    this.hours=hours;
    this.worker?.postMessage({hours});
  }
  record(id:string,metadata:object){
    if(!this.worker||this.count>=1024){this.lost++;return;}
    const value=JSON.stringify(metadata);
    if(value.length>8192){this.lost++;return;}
    this.rows.push([id,new Date().toISOString(),value]);
    this.count++;
    if(this.rows.length>=64)this.flush();
    else this.timer??=setTimeout(()=>this.flush(),10).unref();
  }
  private flush(){
    clearTimeout(this.timer);this.timer=undefined;
    if(this.rows.length)this.worker?.postMessage({rows:this.rows});
    this.rows=[];
  }
  async traffic(range:TrafficRange){
    this.flush();
    return new Promise<TrafficTrend>(resolve=>{
      const serial=++this.serial;
      const finish=(value?:TrafficTrend)=>{
        clearTimeout(timer);this.waiting.delete(serial);
        resolve(value??summarizeTraffic([],range,Date.now()));
      };
      const timer=setTimeout(finish,5000).unref();
      if(!this.worker||this.waiting.size>=16)return finish();
      this.waiting.set(serial,finish);
      this.worker.postMessage({range,serial});
    });
  }
  close(){
    this.closed=true;
    this.flush();
    this.worker?.postMessage({close:true});
  }
}
