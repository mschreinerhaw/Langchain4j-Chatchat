import { computed, reactive, ref } from 'vue';

export default {
  props: {
    question: { type: Object, required: true },
    respond: { type: Function, required: true },
  },
  setup(props) {
    const workflow = computed(() => props.question.id.startsWith('frm_workflow_'));
    const selections = reactive({});
    const extra = reactive({});
    const pending = reactive({});
    const importing = ref(false);
    const busy = ref(false);
    const settled = ref(false);
    const error = ref('');
    const answer = computed(() => Object.fromEntries(props.question.fields.map(field => {
      const custom = extra[field.key]?.trim();
      const selected = selections[field.key];
      if (!workflow.value && pending[field.key]) {
        const note = '暂不确定。请将依赖此信息的内容标记为未知（待补充），不执行依赖该决定的操作，继续其他可完成的分析。';
        return [field.key, field.type === 'multiselect' ? [note] : note];
      }
      if (field.type === 'multiselect')
        return [field.key, [...new Set([...(selected || []), ...(custom ? [custom] : [])])]];
      if (!workflow.value && selected && custom)
        return [field.key, selected + '\n补充说明：' + custom];
      return [field.key, custom || selected || ''];
    })));
    const length = key => {
      const value = answer.value[key];
      return Array.isArray(value) ? extra[key]?.trim().length || 0 : value.length;
    };
    const complete = computed(() => Object.entries(answer.value).every(([key, value]) =>
      value.length > 0 && length(key) <= 2000 && (!Array.isArray(value) || value.length <= 20)));

    async function readExcerpt(key, input) {
      const file = input.files?.[0];
      if (!file || workflow.value || importing.value || busy.value || settled.value) return;
      importing.value = true;
      error.value = '';
      try {
        if (!/\.(txt|md|csv|tsv)$/i.test(file.name) || file.size > 8192)
          throw Error();
        const text = new TextDecoder('utf-8', { fatal:true }).decode(await file.arrayBuffer()).trim();
        if (!text || text.includes('\0')) throw Error();
        const combined = [extra[key], text].filter(Boolean).join('\n');
        if (combined.length > 2000) {
          error.value = '材料超过 2000 字，请摘取与问题相关的部分后粘贴。';
          return;
        }
        extra[key] = combined;
      } catch {
        error.value = '请使用 8 KB 以内的 UTF-8 文本文件（TXT、MD、CSV、TSV），或直接粘贴摘录。';
      } finally {
        input.value = '';
        importing.value = false;
      }
    }

    async function submit(dismiss, refresh = false) {
      if (busy.value || importing.value || settled.value || (!dismiss && !refresh && !complete.value)) return;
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

    return { workflow, selections, extra, pending, busy, importing, settled, error, complete, submit, length, readExcerpt };
  },
};
