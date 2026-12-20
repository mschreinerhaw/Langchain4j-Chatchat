import { ref, watch, onBeforeUnmount } from 'vue';
import { Paperclip, FileSpreadsheet, FileText, FileCode2, Image, Download, PanelRight, X } from '@lucide/vue';
import { apiRequest } from '../../services/api';
import { archivedPngUrl } from '../utils/chatReportImages';

import HtmlReportFrame from '../../components/HtmlReportFrame.vue';

export default {
  components: {HtmlReportFrame, Paperclip, Download, PanelRight, X},
  props: {files: {type:Array, required:true}, allowed:Boolean, workspaceContext:Object},
  emits: ['download'],
  setup(props) {
    const drawer=ref(null), preview=ref(null);
    const selected=ref(null), url=ref(''), text=ref(''), sheet=ref(null), notice=ref('');
    let request;
    const extension=file=>file.fileName.split('.').at(-1).toLowerCase();
    const icon=file=>({xlsx:FileSpreadsheet,xls:FileSpreadsheet,csv:FileSpreadsheet,html:FileCode2,png:Image}[extension(file)] || FileText);
    const size=n=>n>=1048576 ? (n/1048576).toFixed(1)+' MB' : n ? Math.ceil(n/1024)+' KB' : '';
    function close(){
      if(preview.value?.open) preview.value.close();
      request?.abort();
      if(url.value) URL.revokeObjectURL(url.value);
      selected.value=sheet.value=null;
      text.value=url.value=notice.value='';
    }
    watch(()=>props.files, files=>{
      if(selected.value && !files.some(f=>f.id===selected.value.id)) close();
    });

    onBeforeUnmount(close);
    async function browse(file) {
      close();
      selected.value=file;
      preview.value.showModal();
      if(file.report) return;
      const ext=extension(file);
      const limit={png:8388608,xlsx:4194304,md:262144,json:262144,txt:262144,csv:262144}[ext];
      if(!limit || file.size>limit){notice.value='该文件暂不支持在线预览。';return;}
      const current=new AbortController();
      request=current;
      notice.value='正在加载预览…';
      try {
        const blob=await apiRequest('/coding/tasks/runs/'+file.runId+'/'+file.taskId+'/delivery/'+file.id+'/content?preview=true',
          {responseType:'reportPreview',workspaceContext:props.workspaceContext,cache:'no-store',signal:current.signal});
        if(current.signal.aborted) return;
        if(ext==='png'){
          const src=await archivedPngUrl(blob);
          if(current.signal.aborted){URL.revokeObjectURL(src);return;}
          url.value=src;
        }else{
          const source=await blob.text();
          if(current.signal.aborted)return;
          if(ext==='xlsx')sheet.value=JSON.parse(source);
          else text.value=source;
        }
        notice.value='';
      }catch{
        if(!current.signal.aborted)notice.value='文件预览失败，请重新打开。';
      }
    }
    return {drawer,preview,selected,url,text,sheet,notice,extension,icon,size,browse,close};
  }
};
