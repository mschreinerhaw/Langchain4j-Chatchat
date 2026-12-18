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
          <select :value="bindingId" :disabled="!!current.error" @change="bind($event.target.value)">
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
<script src="../../js/components/editor/PythonRunParameters.js"></script>
<style scoped src="../../styles/components/editor/python-run-parameters.css"></style>
