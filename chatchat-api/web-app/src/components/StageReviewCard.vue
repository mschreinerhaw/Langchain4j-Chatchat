<template>
  <form class="chat-stage-confirmation" :aria-labelledby="titleId" :aria-busy="busy"
    @submit.prevent="submitEdit">
    <div class="review-heading">
      <span class="review-icon" aria-hidden="true">
        <Pencil v-if="editing" :size="18" />
        <MessageCircleQuestion v-else :size="19" />
      </span>
      <div>
        <h4 :id="titleId">{{ editing ? '修改需求' : prompt[0] }}</h4>
        <p>{{ editing ? '提交后，我会按新需求重新开始。' : prompt[1] }}</p>
      </div>
    </div>
    <div v-if="editing" class="chat-stage-correction">
      <textarea ref="editor" v-model="draft" rows="4" maxlength="200000" aria-label="修改需求"
        :disabled="busy" placeholder="请填写完整的需求"
        @keydown.enter.exact="submitEdit" @keydown.esc.stop="cancelEdit" />
      <div class="review-edit-actions">
        <span class="review-hint">Enter 提交，Shift + Enter 换行</span>
        <button type="button" :disabled="busy" @click="cancelEdit">取消</button>
        <button type="submit" class="primary chat-stage-correction-submit" :disabled="busy || !changed">
          <LoaderCircle v-if="busy" class="spinner" :size="16" aria-hidden="true" />
          {{ busy ? '正在提交' : '提交修改' }}
        </button>
      </div>
    </div>
    <div v-else class="chat-stage-choices">
      <button type="button" class="stop" :disabled="busy" @click="decide('STOP')">
        <LoaderCircle v-if="busy && pending === 'STOP'" class="spinner" :size="16" aria-hidden="true" />
        <Square v-else :size="13" aria-hidden="true" />
        {{ busy && pending === 'STOP' ? '正在停止' : '停止任务' }}
      </button>
      <button ref="editButton" type="button" :disabled="busy" @click="edit">
        <Pencil :size="15" aria-hidden="true" />修改需求
      </button>
      <button ref="confirmButton" type="button" class="primary" :disabled="busy" @click="decide('CONTINUE')">
        <LoaderCircle v-if="busy && pending === 'CONTINUE'" class="spinner" :size="16" aria-hidden="true" />
        {{ busy && pending === 'CONTINUE' ? '正在确认' : stage === 'DELIVER' ? '确认交付' : '确认继续' }}
        <Check v-if="!busy && stage === 'DELIVER'" :size="16" aria-hidden="true" />
        <ArrowRight v-else-if="!busy" :size="16" aria-hidden="true" />
      </button>
    </div>
    <p v-if="error" role="alert">操作未完成，请重试。若任务状态已改变，请刷新会话。</p>
  </form>
</template>

<script setup>
import { computed, nextTick, onMounted, ref, useId } from 'vue';
import { ArrowRight, Check, LoaderCircle, MessageCircleQuestion, Pencil, Square } from '@lucide/vue';

const props = defineProps({
  stage: { type: String, required: true },
  question: { type: String, default: '' },
  busy: Boolean,
  error: String
});
const emit = defineEmits(['decision']);
const titleId = useId();
const prompts = {
  UNDERSTAND: ['我理解得对吗？', '确认后，我会根据上面的需求制定分析计划。'],
  PLAN: ['按这个计划继续吗？', '确认后，我会按计划查找并核对所需数据。'],
  EXPLORE: ['使用这些数据进行分析吗？', '确认后，我会根据上面的数据开展分析。'],
  ANALYZE: ['继续整理分析结果吗？', '确认后，我会把分析结果整理成最终答复。'],
  DELIVER: ['确认交付这份结果吗？', '确认后，本次任务将结束，结果会保留在对话中。']
};
const prompt = computed(() => prompts[props.stage] || ['继续下一步吗？', '请先核对上面的内容。']);
const editing = ref(false);
const pending = ref('');
const draft = ref('');
const editor = ref(null);
const editButton = ref(null);
const confirmButton = ref(null);
const changed = computed(() => draft.value.trim() && draft.value.trim() !== props.question.trim());

onMounted(() => {
  if (document.activeElement === document.body) confirmButton.value?.focus({ preventScroll: true });
});
async function edit() {
  draft.value = props.question;
  editing.value = true;
  await nextTick();
  editor.value?.focus();
}
async function cancelEdit(event) {
  if (props.busy || event.isComposing) return;
  editing.value = false;
  await nextTick();
  editButton.value?.focus({ preventScroll: true });
}
function decide(choice) {
  if (props.busy) return;
  pending.value = choice;
  emit('decision', choice === 'REVISE' ? { choice, correctedQuestion: draft.value.trim() } : { choice });
}
function submitEdit(event) {
  if (event.isComposing || event.keyCode === 229) return;
  event.preventDefault();
  if (editing.value && changed.value && !event.repeat) decide('REVISE');
}
</script>

<style scoped>
.chat-stage-confirmation {
  box-sizing: border-box;
  width: min(100%, 38rem);
  margin-top: 1rem;
  padding: 1.125rem;
  border: 1px solid #dfe3e9;
  border-radius: 1rem;
  background: #fff;
  color: #192234;
  box-shadow: 0 2px 6px #172b4608, 0 1px 2px #172b4605;
  container-type: inline-size;
}
.review-heading { display: flex; align-items: flex-start; gap: .75rem; }
.review-icon {
  flex: none; display: grid; place-items: center; width: 2.25rem; height: 2.25rem;
  border-radius: .75rem; color: #2459b9; background: #eff5ff;
}
.review-heading h4 { margin: 0; font-size: 1rem; line-height: 1.45; font-weight: 600; color: #172033; }
.review-heading p { margin: .28rem 0 0; color: #586477; font-size: .875rem; line-height: 1.6; }
.chat-stage-choices, .review-edit-actions {
  display: flex; align-items: center; justify-content: flex-end; gap: .5rem; margin-top: 1.1rem;
}
button {
  display: inline-flex; align-items: center; justify-content: center; gap: .4rem;
  min-height: 2.375rem; padding: .5rem .9rem; border: 1px solid #d9dfe7;
  border-radius: 999px; font: inherit; font-size: .875rem; font-weight: 500;
  line-height: 1.35; color: #263347; background: white; cursor: pointer;
}
button:hover:not(:disabled) { background: #f5f7fa; }
button.primary { background: #2056b5; border-color: transparent; color: white; }
button.primary:hover:not(:disabled) { background: #174498; }
button.stop { margin-right: auto; padding-inline: .55rem; border-color: transparent; color: #596474; }
button.stop:hover:not(:disabled) { color: #ae2838; background: #fff1f2; }
button:disabled { opacity: .55; cursor: not-allowed; }
button:focus-visible, textarea:focus-visible { outline: 2px solid #5487dc; outline-offset: 2px; }
textarea {
  display: block; box-sizing: border-box; width: 100%; margin-top: 1rem;
  resize: vertical; min-height: 6rem; max-height: 40vh; padding: .75rem;
  border: 1px solid #cfd7e2; border-radius: .75rem; background: white;
  color: #172033; font: inherit; font-size: .9375rem; line-height: 1.6;
}
.review-hint { margin-right: auto; font-size: .75rem; color: #637083; }
[role="alert"] { margin: .75rem 0 0; font-size: .875rem; color: #aa2534; }
@media (prefers-reduced-motion: no-preference) {
  .spinner { animation: spin 1s linear infinite; }
  @keyframes spin { to { transform: rotate(360deg); } }
}
@container (max-width: 24rem) {
  .chat-stage-choices { display: grid; grid-template-columns: 1fr 1fr; }
  .chat-stage-choices .primary { grid-column: 1 / -1; }
  .chat-stage-choices button { margin: 0; padding-inline: .25rem; min-height: 2.75rem; }
  .review-hint { display: none; }
  .review-edit-actions button { flex: 1; }
}
@container (max-width: 17rem) {
  .review-heading { gap: .5rem; }
  .review-icon { width: 1.75rem; height: 1.75rem; border-radius: .55rem; }
  .chat-stage-choices button:not(.primary) svg:not(.spinner) { display: none; }
  .review-edit-actions button { padding-inline: .25rem; }
}
@container (max-width: 10rem) {
  .chat-stage-choices { grid-template-columns: 1fr; }
  .review-edit-actions { flex-direction: column; align-items: stretch; }
}
</style>
