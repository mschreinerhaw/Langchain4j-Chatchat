<script setup>
import { computed, onMounted, ref } from 'vue';
import { Braces, X, FileInput, Code2 } from '@lucide/vue';
import { parsePythonExecutionParameters } from '../../js/utils/pythonWorkbench';

const props = defineProps({
  initial: String, fileName: String, files: Array, params: String, schema: String, selected: String
});
const emit = defineEmits(['close','apply']);
const modal = ref(null);
const tab = ref(props.initial);
const draft = ref({params:props.params, schema:props.schema});
const selected = ref(props.selected);
const insert = ref(false);
const available = computed(() => props.files.filter(file => file.status === 'AVAILABLE'));

function validate(raw) {
  try { return { value:parsePythonExecutionParameters(raw) }; }
  catch (error) { return { error:error instanceof SyntaxError ? 'JSON 格式错误，请检查引号、逗号和括号。' : error.message }; }
}
const checks = computed(() => ({params:validate(draft.value.params),schema:validate(draft.value.schema)}));
const current = computed(() => checks.value[tab.value]);
function format() {
  if (!current.value.error) draft.value[tab.value] = JSON.stringify(current.value.value,null,2);
}
function bind(id) {
  const values = {...checks.value.params.value};
  if (id) values.source_file = id;
  else if (values.source_file === selected.value) delete values.source_file;
  selected.value = id;
  draft.value.params = JSON.stringify(values,null,2);
}
function apply() {
  for (const key of ['params','schema']) {
    if (checks.value[key].error) { tab.value = key; return; }
  }
  emit('apply',{...draft.value,selected:selected.value,insert:insert.value});
}
onMounted(() => modal.value.showModal());
</script>

<template>
  <Teleport to="body">
    <dialog ref="modal" class="run-params" aria-labelledby="run-params-title"
      @cancel.prevent="emit('close')" @keydown.stop>
      <header>
        <Braces :size="21" />
        <h2 id="run-params-title">运行参数</h2>
        <span>{{ fileName }}</span>
        <button type="button" aria-label="关闭" @click="emit('close')"><X :size="18" /></button>
      </header>
      <div class="workspace">
        <nav>
          <button v-for="(name,key) in {params:'本次运行参数',schema:'输入 Schema'}" :key="key"
            :aria-pressed="tab===key" @click="tab=key">{{ name }}<i v-if="checks[key].error"> ●</i></button>
          <button class="format" :disabled="!!current.error" @click="format"><Code2 :size="16" />格式化 JSON</button>
        </nav>
        <label v-if="tab==='params'" class="binding">
          <FileInput :size="16" />数据文件
          <select :value="selected" :disabled="!!current.error" @change="bind($event.target.value)">
            <option value="">不自动绑定</option>
            <option v-for="file in available" :key="file.id" :value="file.id">{{ file.fileName }}</option>
          </select>
          <small>选择后写入 source_file，保留其他字段</small>
        </label>
        <p v-else>用 FILE 类型声明文件参数，运行时系统会将文件 ID 解析为只读路径。</p>
        <textarea :key="tab" v-model="draft[tab]" :aria-label="tab==='params'?'本次运行参数':'输入参数 Schema'"
          :aria-invalid="!!current.error" spellcheck="false" autofocus placeholder="{}"></textarea>
        <small aria-live="polite" :class="{invalid:current.error}">
          {{ current.error || (tab==='schema' ? 'JSON 格式正确' : 'JSON 格式正确 · '+Object.keys(current.value).length+' 个字段') }}
        </small>
      </div>
      <footer>
        <label><input v-model="insert" type="checkbox" />同时插入 Python 读取示例</label>
        <button @click="emit('close')">取消</button>
        <button class="primary" @click="apply">应用参数</button>
      </footer>
    </dialog>
  </Teleport>
</template>

<style scoped>
.run-params { box-sizing:border-box; width:min(980px,94vw); height:min(760px,90dvh); max-height:94vh;
  margin:auto; padding:0; border:1px solid #dde5f1; border-radius:16px; color:#172841; background:white;
  box-shadow:0 24px 80px #10234535; font:14px/1.5 system-ui,sans-serif; overflow:auto; }
.run-params[open] { display:flex; flex-direction:column }
.run-params::backdrop { background:#10234066 }
header,footer,nav,label,button { display:flex; align-items:center; gap:9px }
header,footer { padding:16px 24px; flex:none }
header,nav { border-bottom:1px solid #e4eaf2 }
header { color:#2563d9 }
h2 { font-size:18px; color:#142843; margin:0; flex:none }
header span { color:#65758c; overflow:hidden; white-space:nowrap; text-overflow:ellipsis }
header button,.format { margin-left:auto }
button { cursor:pointer; padding:8px 15px; background:white; border:1px solid #d7dfed; border-radius:8px; color:#304360; font:inherit }
button:hover { background:#eff5ff }
button:disabled { opacity:.55; cursor:default }
header button,nav button { padding:6px; border:0; color:#5d6d85 }
.workspace { flex:1; min-height:290px; display:flex; flex-direction:column; gap:12px; padding:10px 24px 16px }
nav button[aria-pressed=true] { color:#1559d8; font-weight:600; box-shadow:inset 0 -2px #2563eb; border-radius:0 }
nav button { padding-block:10px }
.format { font-size:13px; color:#1559d8 }
.binding,p { margin:0; min-height:36px; font-size:13px }
select { min-width:0; width:min(40%,325px); font:inherit; padding:7px; background:white; color:#263e60; border:1px solid #ccd8e9; border-radius:7px }
textarea { flex:1; box-sizing:border-box; width:100%; min-height:150px; resize:none; padding:16px; border:1px solid #cbd8eb; border-radius:9px; background:#f8faff; color:#162f52; font:15px/1.65 Consolas,monospace; tab-size:2 }
textarea:focus { outline:2px solid #bad2ff; border-color:#3673e4 }
small,footer label { color:#556880; font-size:13px }
.invalid,i { color:#bd263f }
footer { border-top:1px solid #e4eaf2; justify-content:flex-end }
footer label { margin-right:auto }
.primary { color:white; background:#215ed7; border-color:#215ed7 }
.primary:hover { background:#184eb7 }
@media(max-width:620px) {
  header,footer,.workspace { padding:12px }
  footer,nav,.binding { flex-wrap:wrap }
  footer label,.binding small { width:100% }
  select { flex:1 }
  nav { gap:3px; font-size:13px }
}
</style>
