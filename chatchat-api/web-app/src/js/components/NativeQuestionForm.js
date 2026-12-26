import { computed, reactive, ref } from 'vue';

export default {
  props: {
    question: { type: Object, required: true },
    respond: { type: Function, required: true },
  },
  setup(props) {
    const selections = reactive({});
    const extra = reactive({});
    const busy = ref(false);
    const settled = ref(false);
    const error = ref('');
    const answer = computed(() => Object.fromEntries(props.question.fields.map(field => {
      const custom = extra[field.key]?.trim();
      const selected = selections[field.key];
      if (field.type === 'multiselect')
        return [field.key, [...new Set([...(selected || []), ...(custom ? [custom] : [])])]];
      return [field.key, custom || selected || ''];
    })));
    const complete = computed(() => Object.values(answer.value).every(value => value.length > 0));

    async function submit(dismiss, refresh = false) {
      if (busy.value || settled.value || (!dismiss && !refresh && !complete.value)) return;
      busy.value = true;
      error.value = '';
      try {
        await props.respond({ id: props.question.id, dismiss,
          ...(dismiss ? {} : {answer:refresh ? {refresh:true} : answer.value}) });
        for (const key of Object.keys(extra)) delete extra[key];
        settled.value = true;
      } catch (failure) {
        error.value = [404,409].includes(failure?.status)
          ? '这个问题已结束或任务状态有变，请刷新查看。'
          : '回复提交失败，请检查连接后重试。';
      } finally {
        busy.value = false;
      }
    }

    return { selections, extra, busy, settled, error, complete, submit };
  },
};
