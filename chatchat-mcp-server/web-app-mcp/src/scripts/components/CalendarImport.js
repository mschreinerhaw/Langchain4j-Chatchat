import ImportDatabase from '../../components/ImportDatabase.vue';
import { API_BASE } from '../../services/config';
import { apiFetch } from '../../services/http';
import { getToken, getUser } from '../../services/session';

const root=API_BASE+'/dynamic-date-params/trading-calendar';
const post=(path,value)=>apiFetch(root+path,{method:'POST',body:JSON.stringify(value)});

export default {
  name:'CalendarImport',
  components:{ImportDatabase},
  emits:['error','notify'],
  data(){
    return {
      admin:getUser().toLowerCase()==='admin',busy:false,editing:false,mode:'DB',
      target:'',current:null,preview:null,assets:[],form:{},file:null,date:'',decision:null,
      functionName:'trade_date',value:'',
      functions:['trade_date','trade_date-1','trade_date+1','today','natural_date','month','month_start','month_end'],
      modes:{DB:'数据库同步',SQL:'SQL 文件',EXCEL:'Excel',NONE:'尚未导入'}
    };
  },
  computed:{
    extension(){return this.mode==='SQL'?'.sql':'.xlsx';},
    ready(){return this.mode==='DB'?this.form.assetId && this.form.database && Number.isInteger(this.form.minutes):!!this.file && !!this.target;}
  },
  watch:{
    target(){this.file=null;this.preview=null;},
    mode(){this.target='';this.file=null;this.preview=null;},
    form:{deep:true,handler(){this.preview=null;}}
  },
  mounted(){if(this.admin)this.refresh();},
  methods:{
    async run(fn){
      if(this.busy)return;
      this.busy=true;
      try{await fn();}catch(e){this.$emit('error',e);}finally{this.busy=false;}
    },
    refresh(){this.run(async()=>{this.current=await apiFetch(root+'/config');});},
    range(c){return c?.count ? c.start+' — '+c.end+' · '+c.count+' 条':'无数据';},
    open(){
      this.run(async()=>{
        this.form={...this.current.state.source};
        this.mode='DB';this.target='';this.file=null;this.preview=null;
        this.editing=true;
        this.assets=await apiFetch(API_BASE+'/sql/metadata-imports/assets');
      });
    },
    choose(files){
      const f=files[0], count=files.length;
      if(!count)return;
      this.file=null; this.preview=null;
      this.$refs.picker.value='';
      if(count!==1 || !f.name.toLowerCase().endsWith(this.extension) || !f.size || f.size>5000000){
        this.$emit('error',new Error('请选择一个不超过 5 MB 的非空 '+this.extension+' 文件'));
        return;
      }
      this.file=f;
    },
    submit(preview){
      this.run(async()=>{
        const params=new URLSearchParams({preview,revision:this.current.state.revision});
        const result=this.mode==='DB'?await post('/sync?'+params,this.form)
          :await apiFetch(root+'/file?'+params+'&format='+this.mode+'&table='+this.target,{method:'POST',body:this.file,headers:{'Content-Type':'application/octet-stream'}});
        if(preview){this.preview=result;return;}
        this.current=result;this.editing=false;this.file=null;this.decision=null;this.value='';
        this.$emit('notify',{type:'success',message:'日历已更新'});
      });
    },
    download(exportData,table){
      this.run(async()=>{
        const r=await fetch(root+'/excel?export='+exportData+(table?'&table='+table:''),{headers:{Authorization:'Bearer '+getToken()}});
        if(!r.ok || !r.headers.get('content-type')?.includes('spreadsheetml'))throw new Error('日历下载失败');
        const link=document.createElement('a');
        link.href=URL.createObjectURL(await r.blob());
        link.download=exportData?'交易日历与工作日历.xlsx':(table || '日历导入模板')+'.xlsx';
        link.click();
        setTimeout(()=>URL.revokeObjectURL(link.href),1000);
      });
    },
    check(){
      this.run(async()=>{
        this.decision=null;
        this.decision=await apiFetch(root+'/check'+(this.date?'?date='+this.date:''));
      });
    },
    test(){
      this.run(async()=>{
        this.value='';
        this.value=(await post('/function-test',{functionName:this.functionName})).value;
      });
    }
  }
};
