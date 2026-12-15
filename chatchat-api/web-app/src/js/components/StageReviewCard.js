import { computed, nextTick, onMounted, ref, useId } from 'vue';
import { ArrowRight, Check, LoaderCircle, MessageCircleQuestion, Pencil, Square } from '@lucide/vue';

export default {
  name: 'StageReviewCard',
  components: { ArrowRight, Check, LoaderCircle, MessageCircleQuestion, Pencil, Square },
  props: {
    stage: { type: String, required: true },
    question: { type: String, default: '' },
    busy: Boolean,
    error: String
  },
  emits: ['decision'],
  setup(props, { emit }) {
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
    return { titleId, prompt, editing, pending, draft, editor, editButton, confirmButton, changed,
      edit, cancelEdit, decide, submitEdit };
  }
};
