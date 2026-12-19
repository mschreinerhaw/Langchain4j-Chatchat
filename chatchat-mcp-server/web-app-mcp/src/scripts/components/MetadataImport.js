import ImportDatabase from '../../components/ImportDatabase.vue';
import { API_BASE } from '../../services/config';
import { apiFetch } from '../../services/http';
import { getToken } from '../../services/session';

const root=API_BASE+'/sql/metadata-imports';
const send=(path,method='GET',value)=>apiFetch(root+path,{method,body:JSON.stringify(value)});

export default {
  components: { ImportDatabase },
  name:'MetadataImport',
  emits:['assets','error','notify'],
  data(){
    return {
      busy:false, batches:[], id:'', sources:[], sid:'', rows:[], page:1, query:'', minutes:0,
      assets:[], editing:false, replacing:false, binding:false, form:{}, file:null, credentials:{},
      formats:{DB:'数据库同步',SQL:'SQL 文件',EXCEL:'Excel'},
      tableLabels:['数据源表','数据表目录','字段目录']
    };
  },
  computed:{
    current(){ return this.batches.find(b=>b.id===this.id); },
    source(){ return this.sources.find(s=>s.sid===this.sid); },
    extension(){ return this.form.format==='SQL'?'.sql':'.xlsx'; },
    path(){return '/'+this.id+'/'+this.sid;},
    ready(){return this.form.name && (this.form.format==='DB'?this.form.assetId && this.form.database && this.form.tables.every(t=>t):this.form.target && this.file);}
  },
  mounted(){this.run(()=>this.load());},
  methods:{
    async run(fn){
      if(this.busy)return;
      this.busy=true;
      try{await fn();}catch(e){this.$emit('error',e);}finally{this.busy=false;}
    },
    notify(message){this.$emit('notify',{type:'success',message});},
    async load(){
      this.batches=await send('');
      if(!this.current)this.id=this.batches[0]?.id || '';
      this.minutes=this.current?.config.minutes || 0;
      this.sources=this.id?await send('/'+this.id):[];
      if(!this.source)this.sid=this.sources[0]?.sid || '';
      this.query='';
      await this.search(1);
    },
    async search(page){
      this.page=page;
      this.rows=[];
      if(this.source)this.rows=await send(this.path+'/tables?'+new URLSearchParams({q:this.query,page}));
    },
    async open(replace){
      this.replacing=replace;
      this.file=null;
      this.form={name:replace?this.current.config.name:'',format:replace?this.current.config.format:'DB',
        target:replace?'':'ld_datasource',assetId:'',database:'',minutes:0,tables:['ld_datasource','ld_rs_table','ld_rs_table_column']};
      this.editing=true;
      if(!replace)this.run(async()=>{this.assets=await send('/assets');});
    },
    choose(files){
      const f=files[0], count=files.length;
      if(!count)return;
      this.file=null;
      this.$refs.picker.value='';
      if(count!==1 || !f.name.toLowerCase().endsWith(this.extension) || !f.size || f.size>5000000){
        this.$emit('error',new Error('请选择一个不超过 5 MB 的非空 '+this.extension+' 文件'));
        return;
      }
      this.file=f;
    },
    template(table){
      this.run(async()=>{
        const r=await fetch(root+'/template'+(table?'?table='+table:''),{headers:{Authorization:'Bearer '+getToken()}});
        if(!r.ok || !r.headers.get('content-type')?.includes('spreadsheetml'))throw new Error('下载模板失败');
        const link=document.createElement('a');
        link.href=URL.createObjectURL(await r.blob());
        link.download=(table || '元数据导入模板')+'.xlsx';
        link.click();
        setTimeout(()=>URL.revokeObjectURL(link.href),1000);
      });
    },
    submit(){
      this.run(async()=>{
        const f=this.form;
        if(f.format==='DB')this.id=await send('/database','POST',{...f,target:undefined});
        else{
          const params=new URLSearchParams({format:f.format,name:f.name,table:f.target});
          if(this.replacing)params.set('id',this.id);
          this.id=await apiFetch(root+'/file?'+params,{method:'POST',body:this.file,headers:{'Content-Type':'application/octet-stream'}});
        }
        this.editing=false;
        this.file=null;
        await this.load();
        this.notify('元数据已导入并建立索引');
      });
    },
    action(path,method){
      this.run(async()=>{
        await send('/'+this.id+path,method);
        await this.load();
        this.notify('操作完成');
      });
    },
    bindDialog(){
      this.run(async()=>{
        this.assets=await send('/assets');
        this.credentials={assetId:'',password:'',revision:this.current.revision};
        this.binding=true;
      });
    },
    bind(){
      this.run(async()=>{
        try{await send(this.path+'/binding','PUT',this.credentials);}
        finally{this.credentials.password='';}
        this.binding=false;
        await this.load();
        this.notify('已绑定至数据库资产，探索时继续校验授权');
      });
    }
  }
};
