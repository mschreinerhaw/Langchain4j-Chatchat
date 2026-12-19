import { ElMessage, ElMessageBox } from 'element-plus';
import { API_BASE } from '../../services/config';
import { apiFetch } from '../../services/http';

export default {
  name: 'TemplateGrants',
  emits: ['changed'],
  data(){
    return { visible:false, busy:false, error:'', tab:'items', path:'', view:null, search:'', filter:'all',
      page:1, generation:0, selected:[], logs:[], logPage:1 };
  },
  computed:{
    granted(){return this.view.items.filter(r=>r.granted).length;},
    notice(){
      if(this.view.unrestricted)return '当前未设置白名单，资产未额外限制 SQL 模板。首次授权后，仅名单内的模板可通过此项检查。';
      if(!this.granted)return '全部拒绝。当前资产未授权任何 SQL 模板。';
      return '已授权 '+this.granted+' 项。仅管理 SQL 模板白名单，执行仍需通过用户、租户和数据权限校验。草稿授权仅用于受控测试。';
    },
    filtered(){
      const q=this.search.trim().toLowerCase();
      return this.view.items.filter(r=>(this.filter==='all' || r.granted===(this.filter==='yes'))
        && (r.title+' '+r.code).toLowerCase().includes(q));
    },
    pageRows(){return this.filtered.slice((this.page-1)*10,this.page*10);},
    adds(){return this.selected.filter(r=>!r.granted && r.grantable);},
    revokes(){return this.selected.filter(r=>r.granted);}
  },
  watch:{
    search(){this.reset();},
    filter(){this.reset();}
  },
  methods:{
    reset(){this.page=1;this.selected=[];this.generation++;},
    close(done){if(!this.busy)done();},
    open(id){
      this.path=API_BASE+'/sql/datasources/'+encodeURIComponent(id)+'/template-grants';
      this.view=null;this.tab='items';this.search='';this.filter='all';this.logs=[];this.visible=true;
      this.reload();
    },
    async run(fn){
      if(this.busy)return;
      this.error='';this.busy=true;
      try{await fn();}catch(e){this.error=e.message || '请求失败，请刷新后重试';}finally{this.busy=false;}
    },
    reload(){this.run(async()=>{this.view=await apiFetch(this.path);this.reset();});},
    switchTab(tab){if(tab==='audit')this.history(1);},
    history(n){this.run(async()=>{this.logs=await apiFetch(this.path+'/history?page='+n);this.logPage=n;});},
    apply(grant){
      const rows=grant?this.adds:this.revokes;
      const body={version:this.view.version,grant,codes:rows.map(r=>r.code),enableAllowlist:this.view.unrestricted};
      const impact=this.view.unrestricted?'将启用白名单，未选中的模板将无法通过该资产执行。':
        !grant && rows.length===this.granted?'撤销后将拒绝全部 SQL 模板。':'';
      const names=rows.slice(0,5).map(r=>r.title).join('、')+(rows.length>5?'等':'');
      this.run(async()=>{
        try{
          await ElMessageBox.confirm(impact+'确认在「'+this.view.name+'」'+(grant?'授权':'撤销')+' '+rows.length+' 项模板（'+names+'）？',
            '确认模板授权变更',{type:'warning',confirmButtonText:grant?'确认授权':'确认撤销',cancelButtonText:'取消'});
        }catch{return;}
        this.view=await apiFetch(this.path,{method:'POST',body:JSON.stringify(body)});
        this.reset();this.$emit('changed');ElMessage.success('模板授权已更新');
      });
    }
  }
};
