import {computed,inject,ref,watch,onBeforeUnmount} from 'vue';
import {loadHtmlReport,loadOriginalHtmlReport} from '../utils/htmlReport';
import canvasTheme from '../../styles/components/embedded-report.css.txt?raw';
export default {props:{report:{type:Object,required:true},embedded:Boolean,versions:Array},emits:['image-paths','select-version'],setup(props,{emit}){
  const frame=ref(null),viewer=ref(null),frameHeight=ref(480);const document=ref(''),loading=ref(false),error=ref('');let controller;
  const source=ref(null),sourceError=ref(''),loadingSource=ref(false);
  let sourceRequest;
  const businessCanvasReport = inject('businessCanvasReport', null);
  watch(()=>props.report,async report=>{controller?.abort();const current=new AbortController();controller=current;document.value='';error.value='';loading.value=true;
    sourceRequest?.abort();source.value=null;sourceError.value='';loadingSource.value=false;
    frameHeight.value=480;
    try{
      let images=[];
      const html=await loadHtmlReport(report,current.signal,paths=>{images=paths;});
      if(!current.signal.aborted){document.value=html;emit('image-paths',images,true);}
    }
    catch(e){if(!current.signal.aborted){error.value=e.message||'报告暂时无法展示';emit('image-paths',[],false);}}
    finally{if(!current.signal.aborted)loading.value=false;}
  },{immediate:true});
  const frameDocument = computed(() => {
    if ((!props.embedded && !businessCanvasReport?.value) || !document.value) return document.value;
    const html = new DOMParser().parseFromString(document.value, 'text/html');
    const style = html.createElement('style');
    style.textContent = canvasTheme;
    html.head.append(style);
    return '<!doctype html>\n' + html.documentElement.outerHTML;
  });
  const onMessage=event=>{
    if(!frame.value||event.source!==frame.value.contentWindow)return;
    if(event.data?.type==='runtime-html-report-error')error.value='报告暂时无法正常展示，请重新加载或查看已归档文件。';
    if(event.data?.type==='runtime-html-report-size'&&Number.isSafeInteger(event.data.height)&&event.data.height>0&&event.data.height<=200000)frameHeight.value=Math.max(240,event.data.height);
  };
  async function fullscreen(){try{await viewer.value?.requestFullscreen?.();}catch{/* The report remains available when fullscreen is declined. */}}
  async function toggleSource() {
    if (source.value !== null) { source.value=null;return; }
    const request=new AbortController();
    sourceRequest=request;loadingSource.value=true;sourceError.value='';
    try {
      const html=await loadOriginalHtmlReport(props.report,request.signal);
      if (!request.signal.aborted) source.value=html;
    } catch (failure) {
      if (!request.signal.aborted) sourceError.value=failure.message;
    } finally {
      if (!request.signal.aborted) loadingSource.value=false;
    }
  }
  window.addEventListener('message',onMessage);onBeforeUnmount(()=>{controller?.abort();sourceRequest?.abort();window.removeEventListener('message',onMessage);});
  return {document,frameDocument,loading,error,frame,viewer,frameHeight,fullscreen,source,sourceError,loadingSource,toggleSource};
}};
