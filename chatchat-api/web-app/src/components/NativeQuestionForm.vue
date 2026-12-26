<template>
  <form v-if="!settled" class="chat-native-question" @submit.prevent="submit(false)">
    <fieldset v-for="field in question.fields" :key="field.key" :disabled="busy">
      <legend>{{ field.title }}</legend>
      <p>{{ field.description }}</p>
      <label v-for="option in field.options" :key="option.value">
        <input v-if="field.type === 'multiselect'" type="checkbox"
          :checked="(selections[field.key] || []).includes(option.value)"
          @change="selections[field.key] = $event.target.checked
            ? [...(selections[field.key] || []), option.value]
            : (selections[field.key] || []).filter(value => value !== option.value)" />
        <input v-else v-model="selections[field.key]" type="radio"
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
      <input v-if="!question.id.startsWith('frm_workflow_')" v-model="extra[field.key]" type="text" maxlength="2000"
        :aria-label="field.title + ' 自定义回答'" placeholder="输入自定义回答" />
    </fieldset>
    <p v-if="error" role="alert">{{ error }}</p>
    <div class="chat-native-question-actions">
      <button type="submit" :disabled="busy || !complete">{{ question.fields.some(f => f.challenge) ? '验证并继续' : '提交回答' }}</button>
      <button type="button" :disabled="busy" @click="submit(true)">结束本轮</button>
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
