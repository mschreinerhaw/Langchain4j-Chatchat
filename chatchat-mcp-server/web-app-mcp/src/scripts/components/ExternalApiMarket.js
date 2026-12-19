import ImportDatabase from '../../components/ImportDatabase.vue';
import { API_BASE } from '../../services/config';
import { apiFetch } from '../../services/http';
import { getToken } from '../../services/session';
import { assetsApi } from '../../services/api';

const root = API_BASE + '/api-services/external-sources';
const send = (path, method, value) => apiFetch(root + path, { method, body: JSON.stringify(value) });

export default {
  components: { ImportDatabase },
  name: 'ExternalApiMarket',
  props: { importing: Boolean, initialSource: String },
  emits: ['error', 'registered', 'source', 'import', 'market', 'test'],
  data() {
    return {
      busy:false, creating:false, reviewing:false, sources:[], databases:[], gateways:[],
      selected:this.initialSource, status:'', picks:[], queue:[], mode:'DB', existing:false, upload:null, dragging:false, fileError:'', receipt:'', minutes:0, page:1, query:'', total:0, items:[], form:{}, columns:{}, linked:false,
      relation:{}, detail:null, row:null, review:{},
      labels:{INCOMPLETE:'缺少 Skills 描述',REVIEW:'待审核', UNPUBLISHED:'源端未发布', MISSING:'源端缺失', INVALID:'定义不合规'},
      fields:{id:'唯一标识',name:'英文名称',title:'中文简称',description:'Skills 描述',state:'发布状态（0 已发布）',
        input:'参数（可选）',output:'返回字段（可选）',version:'版本（可选）'}
    };
  },
  computed:{
    liveTable(){ return this.form.format==='STANDARD' && this.form.tableName==='ld_dataservice_api'; },
    manual(){ return ['EXCEL','DDL','PUSH'].includes(this.current?.config.format); },
    extension(){ return this.mode==='DDL'?'.sql':'.xlsx'; },
    fileSize(){
      const bytes=this.upload?.size || 0;
      if(bytes<1024)return bytes+' B';
      return bytes<1048576?(bytes/1024).toFixed(1)+' KB':(bytes/1048576).toFixed(2)+' MB';
    },
    ready(){
      if(!this.form.name?.trim())return false;
      if(this.mode!=='DB')return !!this.upload;
      return !!this.form.datasourceId && !!this.form.database && !!this.form.tableName;
    },
    current(){ return this.sources.find(s=>s.id===this.selected); },
    canRegister(){ return this.detail?.status==='REVIEW' && !this.row?.serviceId; },
    summary(){
      const s=this.current;
      if(!s?.lastAttempt)return '等待首次同步';
      const date=new Date(s.lastAttempt).toLocaleString();
      if(s.result==='FAILED')return date+' 同步失败，保留上次快照。请检查资产权限、字段和唯一键。';
      const r=JSON.parse(s.result);
      return date+' · 读取 '+r.received+' 项，新增或变更 '+r.changed+' 项，缺失 '+r.missing+' 项，异常 '+r.invalid+' 项';
    }
  },
  mounted(){ this.run(async()=>{ await this.refresh(); await this.list(); }); },
  methods:{
    async run(fn){
      if(this.busy)return;
      this.busy=true;
      try{ await fn(); }catch(e){ this.$emit('error',e); }finally{ this.busy=false; }
    },
    async refresh(){
      this.sources=await apiFetch(root);
      if(!this.current)this.selected=this.sources[0]?.id || '';
      this.$emit('source',this.selected);
      this.minutes=this.current?.config.intervalMinutes ?? 0;
    },
    async list(){
      this.picks=[];
      if(!this.selected || this.importing)return;
      this.items=[];
      const params=new URLSearchParams({q:this.query,page:this.page,status:this.status || ''});
      const result=await apiFetch(root+'/'+this.selected+'/items?'+params);
      this.items=result.items; this.total=result.total;
    },
    selectSource(){
      this.$emit('source',this.selected);
      this.minutes=this.current.config.intervalMinutes;
       this.receipt=''; this.query=''; this.status=''; this.search();
    },
    sourceLabel(s){
      const kind=({EXCEL:'Excel',DDL:'SQL 文件',PUSH:'手动导入'})[s.config.format] || s.config.tableName;
      return [s.config.name,s.config.database,kind].filter(Boolean).join(' · ');
    },
    download(template){
      this.run(async()=>{
        const path=root+'/excel'+(template?'':'?source='+encodeURIComponent(this.selected));
        const response=await fetch(path,{headers:{Authorization:'Bearer '+getToken()}});
        if(!response.ok || !response.headers.get('content-type')?.includes('spreadsheetml')){
          const error=await response.json().catch(()=>({}));
          throw new Error(error.message || '下载失败，请检查登录状态和来源');
        }
        const url=URL.createObjectURL(await response.blob());
        const link=document.createElement('a');
        link.href=url; link.download=template?'API导入模板.xlsx':'API定义.xlsx';
        link.click();
        setTimeout(()=>URL.revokeObjectURL(url),1000);
      });
    },
    eligible(row){ return row.status==='REVIEW' && !row.serviceId; },
    search(){this.go(1);},
    go(page){ this.run(async()=>{this.page=page;await this.list();}); },
    async pull(){
      try{ await send('/'+this.selected+'/sync','POST'); }
      finally{ await this.refresh(); this.page=1; await this.list(); }
    },
    sync(){this.run(()=>this.pull());},
    removeSource(){
      this.run(async()=>{
        await send('/'+this.selected,'DELETE');
        this.selected='';this.receipt='';this.page=1;this.items=[];this.query='';
        await this.refresh();await this.list();
      });
    },
    schedule(){this.run(async()=>{await send('/'+this.selected+'/schedule?minutes='+this.minutes,'PUT');await this.refresh();});},
    openSource(existing=false){
      this.existing=existing;
      this.mode=existing?(this.current.config.format==='DDL'?'DDL':'EXCEL'):'DB';
      this.form={name:existing?this.current.config.name:'',datasourceId:'',format:'STANDARD',database:'',tableName:'ld_dataservice_api',intervalMinutes:0};
      this.linked=false; this.relation={}; this.clearFile(); this.receipt='';
      this.columns={id:'id',name:'api_id',title:'api_name',description:'description',state:'state'};
      this.creating=true;
      if(!existing)this.run(async()=>{this.databases=await apiFetch(API_BASE+'/sql/metadata-imports/assets');});
    },
    clearFile(){
      this.upload=null;
      this.dragging=false;
      this.fileError='';
      if(this.$refs.fileInput)this.$refs.fileInput.value='';
    },
    chooseFile(files){
      this.dragging=false;
      if(this.busy || !files?.length)return;
      const file=files[0], count=files.length;
      this.clearFile();
      if(count!==1)this.fileError='每次请选择一个文件';
      else if(!file.name.toLowerCase().endsWith(this.extension))this.fileError='请选择 '+this.extension+' 文件';
      else if(!file.size)this.fileError='文件为空，请重新选择';
      else if(file.size>5*1024*1024)this.fileError='文件超过 5 MB，请拆分后导入';
      else this.upload=file;
    },
    async importFile(){
      const query=new URLSearchParams(this.existing?{source:this.selected}:{name:this.form.name});
      const ddl=this.mode==='DDL';
      let body=this.upload;
      if(ddl){
        try{
          body=new TextDecoder('utf-8',{fatal:true}).decode(await this.upload.arrayBuffer());
        }catch{
          this.fileError='无法读取 SQL 文件，请另存为 UTF-8 后重试';
          return;
        }
        if(!body.trim() || body.length>2000000){
          this.fileError='SQL 内容不能为空或超过 200 万字符';
          return;
        }
      }
      const result=await apiFetch(root+(ddl?'/ddl?':'/excel?')+query,{
        method:'POST',body,
        headers:{'Content-Type':ddl?'text/plain; charset=UTF-8':'application/octet-stream'}
      });
      this.selected=result.source;
      this.receipt='已导入 '+result.count+' 条定义，请前往 API 市场点击同步。';
      this.creating=false;
      await this.refresh();
    },
    create(){
      this.run(async()=>{
        if(this.mode!=='DB')return this.importFile();
        const data={...this.form};
        if(this.liveTable)data.format='LIVEDATA';
        if(data.format==='MAPPED'){
          data.columns=Object.fromEntries(Object.entries(this.columns).filter(([,v])=>v));
          if(this.linked)data.join=this.relation;
        }
        this.selected=await send('','POST',data);
        this.creating=false;this.receipt='';await this.refresh();
      });
    },
    inspect(row,queue=[]){
      this.run(async()=>{
        this.queue=queue;
        await this.openReview(row);
      });
    },
    async openReview(row){
        this.row=row;
        this.detail=await apiFetch(root+'/'+this.selected+'/items/'+row.id+'?revision='+row.revision);
        this.review={revision:row.revision,toolName:this.detail.name,gatewayId:'',readOnlyVerified:false};
        if(this.canRegister)this.gateways=(await assetsApi.listHttp()).filter(a=>a.enabled && ['GET','POST'].includes(a.method));
        this.reviewing=true;
    },
    register(){
      this.run(async()=>{
        await send('/'+this.selected+'/items/'+this.row.id+'/draft','POST',this.review);
        this.reviewing=false;
        this.$emit('registered');
        await this.list();
        if(this.queue.length)await this.openReview(this.queue.shift());
      });
    }
  }
};
