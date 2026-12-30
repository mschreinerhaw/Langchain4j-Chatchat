<template>
  <form v-if="!settled" class="chat-native-question" @submit.prevent="submit(false)">
    <header v-if="!workflow" role="status">
      <strong>需要你确认</strong>
      <small>可以选择建议项，也可以提供自己的判断或补充材料。</small>
    </header>
    <fieldset v-for="(field, index) in question.fields" :key="field.key" :disabled="busy || importing">
      <legend><span v-if="!workflow && question.fields.length > 1">{{ index + 1 }} / {{ question.fields.length }}　</span>{{ field.title }}</legend>
      <p>{{ field.description }}</p>
      <small v-if="!workflow && field.options.length">建议选项 · {{ field.type === 'multiselect' ? '可多选' : '单选' }}</small>
      <label v-for="option in field.options" :key="option.value" :class="{ muted: pending[field.key] }">
        <input v-if="field.type === 'multiselect'" type="checkbox"
          :disabled="pending[field.key]"
          :checked="(selections[field.key] || []).includes(option.value)"
          @change="selections[field.key] = $event.target.checked
            ? [...(selections[field.key] || []), option.value]
            : (selections[field.key] || []).filter(value => value !== option.value)" />
        <input v-else v-model="selections[field.key]" type="radio"
          :disabled="pending[field.key]"
          :name="question.id + field.key" :value="option.value" />
        <span>{{ option.label }}<small v-if="option.description">{{ option.description }}</small></span>
      </label>
      <template v-if="question.id.startsWith('frm_workflow_') && field.challenge">
        <div class="login-check">
          <img :src="'data:image/png;base64,' + field.challenge" alt="业务系统图片验证码" />
          <button v-if="field.refreshable" type="button" @click="submit(false,true)">换一张</button>
          <span v-if="field.remaining != null">{{ field.remaining > 0 ? '剩余 ' + field.remaining + ' 秒' : '正在更新' }}</span>
        </div>
        <input v-model.trim="extra[field.key]" type="text" maxlength="12" autocomplete="off"
          spellcheck="false" autocapitalize="none" pattern="[A-Za-z0-9]{1,12}"
          placeholder="填写图片验证码" aria-label="图片验证码" />
        <small>提交后助手会继续当前任务。请勿在聊天消息中发送验证码。</small>
      </template>
      <template v-if="!workflow">
        <button v-if="selections[field.key]?.length" type="button" class="link" :disabled="pending[field.key]"
          @click="delete selections[field.key]">清除选择</button>
        <textarea v-model="extra[field.key]" rows="3" maxlength="2000" :disabled="pending[field.key]"
          :aria-label="field.title + ' 自定义回答'" placeholder="写下你的判断，或粘贴指标定义、计算规则、材料摘录等" />
        <div class="excerpt">
          <label class="link">
            导入文本摘录
            <input type="file" accept=".txt,.md,.csv,.tsv" :disabled="pending[field.key]"
              @change="readExcerpt(field.key, $event.target)" />
          </label>
          <small v-if="!pending[field.key]" :class="{ limit: length(field.key) > 2000 }">{{ length(field.key) }} / 2000</small>
        </div>
        <small>提交时会发送选择和文本，不上传原文件。请先核对内容，移除敏感信息。</small>
        <small v-if="!pending[field.key] && length(field.key) > 2000" role="alert">选择和补充说明合计超过 2000 字，请精简后提交。</small>
        <small v-if="!pending[field.key] && selections[field.key]?.length === 20 && field.type === 'multiselect' && extra[field.key]?.trim()" role="alert">含补充说明最多 20 项，请减少一项。</small>
        <label class="defer">
          <input v-model="pending[field.key]" type="checkbox" />
          <span>暂不确定，标记为待补充<small>跳过本题的回答，继续其他可完成的分析。</small></span>
        </label>
      </template>
    </fieldset>
    <p v-if="error" role="alert">{{ error }}</p>
    <div class="chat-native-question-actions">
      <button type="submit" :disabled="busy || importing || !complete">{{ busy ? '提交中…' : question.fields.some(f => f.challenge) ? '验证并继续' : workflow ? '提交回答' : '提交并继续' }}</button>
      <button type="button" :disabled="busy || importing" @click="submit(true)">{{ workflow ? '结束本轮' : '停止整个任务' }}</button>
    </div>
  </form>
</template>
<script src="../js/components/NativeQuestionForm.js"></script>
<style scoped src="../styles/components/native-question-form.css"></style>
<style scoped>
.login-check { display:flex; align-items:center; gap:12px; flex-wrap:wrap; margin:8px 0; }
.login-check img { max-width:100%; border-radius:6px; }
.login-check button { cursor:pointer; color:#2863c1; background:none; border:0; padding:6px; }
.login-check span,.login-check ~ small { color:#69778d; font-size:12px; }
</style>
