import { API_BASE } from '../../services/config';
import { apiFetch } from '../../services/http';
import { assetsApi } from '../../services/api';

const root = API_BASE + '/api-services/external-sources';
const send = (path, method, value) => apiFetch(root + path, { method, body: JSON.stringify(value) });

export default {
  name: 'ExternalApiMarket',
  props: { importing: Boolean, initialSource: String },
  emits: ['error', 'registered', 'source', 'import', 'market', 'test'],
  data() {
    return {
      busy:false, creating:false, reviewing:false, sources:[], databases:[], gateways:[],
      selected:this.initialSource, status:'', picks:[], queue:[], payload:'', receipt:'', minutes:0, page:1, query:'', total:0, items:[], form:{}, columns:{}, linked:false,
      relation:{}, detail:null, row:null, review:{},
      labels:{INCOMPLETE:'缺少 Skills 描述',REVIEW:'待审核', UNPUBLISHED:'源端未发布', MISSING:'源端缺失', INVALID:'定义不合规'},
      fields:{id:'唯一标识',name:'英文名称',title:'中文简称',description:'Skills 描述',state:'发布状态（0 已发布）',
        input:'参数（可选）',output:'返回字段（可选）',version:'版本（可选）'}
    };
  },
  computed:{
    push(){ return this.current?.config.format==='PUSH'; },
    endpoint(){ return root+'/'+this.selected+'/imports'; },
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
      this.payload=''; this.receipt=''; this.query=''; this.status=''; this.search();
    },
    receive(){
      this.run(async()=>{
        JSON.parse(this.payload);
        const count=await apiFetch(this.endpoint,{method:'POST',body:this.payload});
        this.payload='';
        this.receipt='已接收 '+count+' 条定义，请到 API 市场同步。';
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
        this.selected='';this.payload='';this.receipt='';this.page=1;this.items=[];this.query='';
        await this.refresh();await this.list();
      });
    },
    schedule(){this.run(async()=>{await send('/'+this.selected+'/schedule?minutes='+this.minutes,'PUT');await this.refresh();});},
    openSource(){
      this.run(async()=>{
        this.databases=[];
        this.form={name:'',datasourceId:'',format:'PUSH',tableName:'',intervalMinutes:0};
        this.linked=false; this.relation={};
        this.columns={id:'id',name:'api_id',title:'api_name',description:'description',state:'state'};
        this.creating=true;
      });
    },
    async preset(format){
      this.form.tableName=({STANDARD:'external_api'})[format] || '';
      if(format==='PUSH')this.form.intervalMinutes=0;
      else if(!this.databases.length)await this.run(async()=>{
        this.databases=(await assetsApi.listSql()).filter(a=>a.enabled);
      });
    },
    create(){
      this.run(async()=>{
        const data={...this.form};
        if(data.format==='MAPPED'){
          data.columns=Object.fromEntries(Object.entries(this.columns).filter(([,v])=>v));
          if(this.linked)data.join=this.relation;
        }
        this.selected=await send('','POST',data);
        this.creating=false;this.payload='';this.receipt='';await this.refresh();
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
