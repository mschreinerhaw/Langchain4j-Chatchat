import {ref,watch} from 'vue';
import {sqlMetadataOperation} from '../../../services/sqlStudioApi';
export default {
  props:{projectId:String,evidence:Object,locked:Boolean},
  emits:['reference'],
  setup(props){
    const loading=ref(false),error=ref(''),detail=ref(null);let epoch=0;
    const selected=ref(null),references=ref(null),filter=ref('');
    watch(()=>[props.projectId,props.evidence],()=>{epoch++;detail.value=null;references.value=null;error.value='';loading.value=false;});
    async function inspect(table){const turn=++epoch;loading.value=true;error.value='';detail.value=null;
      selected.value=table; references.value=null; filter.value='';
      try{const args={operation:'DESCRIBE',tableName:table.tableName,expectedSnapshotId:table.expectedSnapshotId};for(const key of ['database','schema'])if(table[key]!=null)args[key]=table[key];
        const result=await sqlMetadataOperation(props.projectId,table.discoveryId,table.bindingId,args);if(turn!==epoch)return;
        const metadata=result?.metadata,described=metadata?.items?.[0];
        if(metadata?.status!=='SUCCEEDED'||metadata.snapshotId!==table.expectedSnapshotId||metadata.items?.length!==1
          || ['tableName','tableRef','database','schema'].some(key=>table[key]!=null && table[key]!==described?.[key]))
          throw new Error('结构快照已变化或当前字段不可用，请重新探索。');detail.value=described;
      }catch(failure){if(turn===epoch)error.value=failure.message||'无法读取当前授权字段';}finally{if(turn===epoch)loading.value=false;}
    }
    async function incoming(page=1){
      const table=selected.value, turn=++epoch;
      loading.value=true;error.value='';references.value=null;
      try {
        const args={operation:'GET_REFERENCES',tableName:table.tableName,expectedSnapshotId:table.expectedSnapshotId,page,pageSize:10};
        for(const key of ['database','schema'])if(table[key]!=null)args[key]=table[key];
        const {metadata}=await sqlMetadataOperation(props.projectId,table.discoveryId,table.bindingId,args);
        if(turn!==epoch)return;
        if(metadata?.status!=='SUCCEEDED'||metadata.snapshotId!==table.expectedSnapshotId||metadata.tableFound!==true
          || !Array.isArray(metadata.items)||metadata.page!==page)throw new Error('结构或授权已变化，请重新探索。');
        const pairs=[];
        for(const row of metadata.items){
          if(!row.foreignKeys?.length || !row.foreignKeys.every(key=>key.source==='JDBC_IMPORTED_KEYS'
            && key.referencedTable===table.tableName && (key.referencedSchema??null)===(detail.value.schema??null)
            && (key.referencedDatabase??null)===(detail.value.database??null)))continue;
          for(const key of row.foreignKeys)
            pairs.push([row.database,row.schema,row.tableName,key.column].filter(Boolean).join('.')+' → '+key.referencedColumn);
        }
        references.value={page,pairs,more:metadata.hasMore===true};
      }catch(failure){
        if(turn===epoch){detail.value=null;error.value='无法核对当前授权或结构快照，请重新探索。';}
      }finally{if(turn===epoch)loading.value=false;}
    }
    function visibleColumns(){
      const term=filter.value.trim().toLowerCase();
      return detail.value.columns.filter(c=>[c.name,c.columnType,c.dataType,c.comment].some(v=>v?.toLowerCase().includes(term)));
    }
    return {loading,error,detail,inspect,incoming,references,filter,visibleColumns};
  }
};
