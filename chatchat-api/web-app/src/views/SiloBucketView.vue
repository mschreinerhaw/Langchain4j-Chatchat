<template>
  <section class="bucket" aria-label="Silo 文件管理">
    <header>
      <div><h2>存储桶 <span>{{ page.bucket }}</span></h2>
        <small>当前租户 · 文件更新支持版本校验<span v-if="page.limit"> · 单文件上限 {{ size(page.limit) }}</span></small>
      </div>
      <div class="row">
        <button :disabled="busy" @click="load()">刷新</button>
        <button v-if="!page.managed" :disabled="busy || !page.bucket" @click="show('folder')">新建文件夹</button>
        <button v-if="!page.managed" class="primary" :disabled="busy || !page.bucket" @click="choose()">上传文件</button>
        <input hidden ref="input" type="file" @change="picked" />
      </div>
    </header>
    <nav aria-label="存储桶路径">
      <button :disabled="busy" @click="go('')">根目录</button>
      <template v-for="(part,i) in parts" :key="i"><span>/</span>
        <button :disabled="busy" @click="go(parts.slice(0,i+1).join('/')+'/')">{{ part }}</button>
      </template>
    </nav>
    <p v-if="page.managed" class="hint">此目录由平台维护，仅可查看对象信息。请通过用户空间或共享空间操作原文件。</p>
    <p v-if="error && !mode" role="alert">{{ error }}</p>
    <p v-if="notice" role="status">{{ notice }}</p>
    <div class="table-scroll" ref="table">
      <table>
        <thead><tr><th>文件名</th><th>大小</th><th>修改时间</th><th>操作</th></tr></thead>
        <tbody><tr v-for="item in page.items" :key="item.name + item.folder">
          <td><button class="link filename" :disabled="busy" @click="open(item)">
            <svg viewBox="0 0 24 24" aria-hidden="true">
              <path v-if="item.folder" fill="#dfa330" d="M2 6a2 2 0 0 1 2-2h6l2 3h8a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2Z"/>
              <path v-else fill="none" stroke="currentColor" stroke-width="1.6" stroke-linejoin="round" d="M5 2h9l5 5v15H5z M14 2v6h5M8 12h8m-8 4h6"/>
            </svg><span>{{ item.name }}</span></button><small v-if="item.managed && !page.managed">平台托管</small></td>
          <td>{{ item.folder ? '—' : size(item.size) }}</td>
          <td>{{ item.modified ? new Date(item.modified).toLocaleString('zh-CN',{hour12:false}) : '—' }}</td>
          <td><div class="row actions">
            <button class="link" :disabled="busy" @click="open(item)">{{ item.folder ? '打开' : '查看' }}</button>
            <template v-if="!item.managed">
              <template v-if="!item.folder">
                <button class="link" :disabled="busy" @click="download(item)">下载</button>
                <button class="link" :disabled="busy" @click="show('rename',item)">重命名</button>
                <button class="link" :disabled="busy" @click="choose(item)">替换</button>
              </template>
              <button class="link danger" :disabled="busy" @click="show('remove',item)">删除</button>
            </template>
          </div></td>
        </tr>
        <tr v-if="!page.items.length"><td colspan="4" class="empty">{{ busy?'正在读取存储桶…':error?'目录读取失败':'当前目录为空' }}</td></tr>
        </tbody>
      </table>
    </div>
    <footer>
      <div class="row">
        <select aria-label="每页条数" :value="pageSize" :disabled="busy" @change="resize">
          <option v-for="n in [10,20,50,100]" :key="n" :value="n">每页 {{ n }} 项</option>
        </select>
        <small aria-live="polite">第 {{ history.length+1 }} 页 · 本页 {{ page.items.length }} 项</small>
      </div>
      <div class="row">
        <button :disabled="busy || !history.length" @click="go(page.prefix)">首页</button>
        <button :disabled="busy || !history.length" @click="prev">上一页</button>
        <button :disabled="busy || !page.next" @click="next">下一页</button>
      </div>
    </footer>
    <dialog ref="dialog" @cancel.prevent="close" aria-labelledby="bucket-title">
      <form @submit.prevent="save">
        <header><h3 id="bucket-title">{{ titles[mode] }}</h3><button type="button" :disabled="busy" @click="close">关闭</button></header>
        <p class="path">{{ page.bucket }}/{{ page.prefix }}{{ selected?.name }}</p>
        <label v-if="mode==='folder'||mode==='rename'">名称
          <input v-model.trim="name" required maxlength="240" placeholder="请输入名称" />
        </label>
        <template v-if="mode==='view'">
          <small>{{ size(selected.size) }} · ETag {{ selected.etag }}</small>
          <p v-if="busy">读取中…</p>
          <textarea v-else-if="text!==null" v-model="text" spellcheck="false" aria-label="文本内容"></textarea>
          <img v-else-if="image" :src="image" alt="图片预览"/>
          <p v-else>{{ selected.managed?'平台托管对象仅展示元数据。':'此文件不支持在线预览，可下载查看或替换。' }}</p>
        </template>
        <p v-if="mode==='replace'">确认用「{{ replacement?.name }}」替换原文件内容？原文件名保持不变。</p>
        <p v-if="mode==='remove'">{{ selected.folder?'只能删除空文件夹。':'删除后文件将从当前目录移除。' }}请确认是否继续。</p>
        <p v-if="error" role="alert">{{ error }}</p>
        <footer>
          <button type="button" :disabled="busy" @click="close">取消</button>
          <button v-if="mode!=='view'||text!==null" :disabled="busy || (mode==='view' && text===original)"
            :class="mode==='remove'?'red':'primary'" type="submit">{{ mode==='remove'?'确认删除':mode==='replace'?'确认替换':'保存' }}</button>
        </footer>
      </form>
    </dialog>
  </section>
</template>
<script setup>
import { ref, computed, onMounted, onUnmounted } from 'vue';
import { apiRequest } from '../services/api';
const page=ref({prefix:'',items:[]}), history=ref([]), after=ref('');
const busy=ref(false),error=ref(''),notice=ref(''),dialog=ref(),input=ref();
const mode=ref(''),selected=ref(),name=ref(''),replacement=ref(),text=ref(null),original=ref(''),image=ref('');
const titles={view:'文件详情',folder:'新建文件夹',remove:'删除确认',rename:'重命名',replace:'替换文件'};
const parts=computed(()=>page.value.prefix.split('/').filter(Boolean));
const size=n=>n<1024?n+' B':n<1048576?(n/1024).toFixed(1)+' KiB':(n/1048576).toFixed(1)+' MiB';
const call=(path,options={})=>apiRequest('/shared-spaces/silo/'+path,{cache:'no-store',...options});
const key=item=>page.value.prefix+item.name+(item.folder?'/':'');
const content=item=>call('content?'+new URLSearchParams({path:key(item),etag:item.etag}),{responseType:'blob'});
async function run(fn){
  if(busy.value)return;
  busy.value=true;error.value='';notice.value='';
  try{await fn()}catch(e){error.value=e.message||'操作失败，请刷新后再试'}finally{busy.value=false}
}
const pageSize=ref(20),table=ref();
async function list(prefix,cursor,stack,count=pageSize.value){
  const result=await call('objects?'+new URLSearchParams({prefix,after:cursor,pageSize:count}));
  if(!result.items.length && !result.next && stack.length){
    return list(prefix,stack.at(-1),stack.slice(0,-1),count);
  }
  page.value=result;after.value=cursor;history.value=stack;pageSize.value=count;
  table.value?.scrollTo?.(0,0);
}
async function resize(event){
  const select=event.target;
  await run(()=>list(page.value.prefix,'',[],Number(select.value)));
  select.value=String(pageSize.value);
}
const load=()=>run(()=>list(page.value.prefix,after.value,history.value));
const go=prefix=>run(()=>list(prefix,'',[]));
const next=()=>run(()=>list(page.value.prefix,page.value.next,[...history.value,after.value]));
const prev=()=>run(()=>list(page.value.prefix,history.value.at(-1),history.value.slice(0,-1)));
onMounted(load);
function dispose(){if(image.value)URL.revokeObjectURL(image.value);image.value=''}
onUnmounted(dispose);
function close(){if(!busy.value){dialog.value.close();mode.value='';error.value='';dispose()}}
function show(type,item){
  mode.value=type;selected.value=item;name.value=item?.name||'';error.value='';notice.value='';
  text.value=null;dispose();dialog.value.showModal();
}
function open(item){
  if(item.folder)return go(key(item));
  show('view',item);
  if(item.managed)return;
  return run(async()=>{
    if(item.size<=1048576 && /\.(txt|md|json|csv|sql|xml|log|yaml|yml|js|css|html|py|properties)$/i.test(item.name)){
      const blob=await content(item);
      const value=new TextDecoder('utf-8',{fatal:true,ignoreBOM:true}).decode(await blob.arrayBuffer());
      if(!value.includes('\0'))text.value=original.value=value;
    }else if(item.size<=8388608 && /\.(png|jpg|jpeg|webp|gif)$/i.test(item.name)){
      image.value=URL.createObjectURL(await content(item));
    }
  });
}
function download(item){
  return run(async()=>{
    const url=URL.createObjectURL(await content(item));
    const a=document.createElement('a');a.href=url;a.download=item.name;a.click();
    setTimeout(()=>URL.revokeObjectURL(url),30000);
  });
}
function choose(item){selected.value=item;input.value.value='';input.value.click()}
function picked(event){
  const file=event.target.files[0];if(!file)return;
  replacement.value=file;
  if(selected.value)show('replace',selected.value);
  else run(async()=>{await put(file,file.name);await refreshed('文件已上传')});
}
async function put(file,filename,etag=''){
  if(file.size>page.value.limit)throw Error('超过单文件上限 '+size(page.value.limit));
  const body=new FormData();
  body.append('path',page.value.prefix+filename);body.append('etag',etag);body.append('file',file,filename);
  await call('content',{method:'POST',body});
}
async function refreshed(message){
  if(mode.value){dialog.value.close();mode.value='';dispose()}
  await list(page.value.prefix,after.value,history.value);notice.value=message;
}
function save(){
  return run(async()=>{
    const item=selected.value;
    if(mode.value==='replace'||mode.value==='view'){
      await put(mode.value==='replace'?replacement.value:new Blob([text.value]),item.name,item.etag);
    }else{
      if(mode.value!=='remove'&&(!name.value||/[\\/]/.test(name.value)))throw Error('请输入不含路径分隔符的名称');
      const path=item?key(item):page.value.prefix+name.value+'/';
      await call(mode.value,{method:'POST',body:JSON.stringify({path,etag:item?.etag,name:name.value})});
    }
    await refreshed(mode.value==='remove'?'已删除':'已保存');
  });
}
</script>
<style scoped>
.bucket{background:var(--surface-bg,#fff);border:1px solid var(--border-color,#dbe4ef);border-radius:14px;padding:21px;min-width:0}
header,footer,nav,.row{display:flex;align-items:center;flex-wrap:wrap;gap:10px}
header,footer{justify-content:space-between}
h2,h3{margin:0}h2{font-size:20px;margin-bottom:5px}h2 span{font-weight:500;color:#285ab8}
small,.hint,.path{font-size:13px;color:#667895;overflow-wrap:anywhere}
nav{margin:18px 0 12px;padding:9px 12px;border-radius:8px;background:#f4f7fc}
button{font:inherit;font-size:14px;cursor:pointer;padding:8px 13px;border:1px solid #d6e1f2;border-radius:8px;background:white;color:#224476}
button:hover{background:#edf4ff}button:disabled{opacity:.5;cursor:default}
.primary,.red{background:#2663ed;color:white;border-color:transparent}
.bucket button.primary:enabled:hover{background:#184dba;border-color:transparent}
.bucket button.primary:enabled:active{background:#143e96}
.red{background:#c83444}
.bucket button.red:enabled:hover{background:#ac2535;border-color:transparent}
.bucket button.red:enabled:active{background:#901c2b}
.link,nav button{border:0;background:transparent;color:#215bc4;padding:4px;overflow-wrap:anywhere}
.filename{display:inline-flex;gap:8px;text-align:left;align-items:center;max-width:100%}
svg{width:21px;flex:none}.filename span{overflow-wrap:anywhere;min-width:0}
.danger,[role=alert]{color:#bf3143}[role=status]{color:#077454}
select{font:inherit;font-size:14px;padding:8px;border:1px solid #d6e1f2;border-radius:8px;color:#224476;background:white}
.table-scroll{overflow:auto;max-height:55vh}th{position:sticky;top:0;background:var(--surface-bg,#fff)}
table{width:100%;border-collapse:collapse;table-layout:fixed;min-width:800px}
td,th{border-bottom:1px solid #e8edf5;text-align:left;padding:12px 7px;font-size:14px;overflow-wrap:anywhere}
th{color:#60738e;font-weight:500}th:nth-child(2){width:100px}th:nth-child(3){width:175px}th:last-child{width:290px}
.actions{gap:6px}footer{margin-top:16px}.empty{text-align:center;padding:46px;color:#6c7f99}
dialog{box-sizing:border-box;width:min(760px,90vw);max-height:86vh;padding:22px;background:white;color:#152546;border:none;border-radius:14px;box-shadow:0 18px 60px #17284921}
dialog::backdrop{background:#15203966}dialog footer{justify-content:flex-end}dialog img{display:block;max-width:100%;max-height:50vh;margin:15px auto}
textarea,input:not([type=file]){box-sizing:border-box;display:block;width:100%;padding:12px;border:1px solid #cbd7e9;border-radius:8px;margin-top:10px}
textarea{height:42vh;font:14px/1.6 monospace;resize:vertical}
</style>
