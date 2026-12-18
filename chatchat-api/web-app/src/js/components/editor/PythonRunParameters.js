import { computed, onMounted, ref } from 'vue';
import { Braces, X, FileInput, Code2 } from '@lucide/vue';
import { parsePythonExecutionParameters } from '../../utils/pythonWorkbench';

export default {
  name: 'PythonRunParameters',
  components: { Braces, X, FileInput, Code2 },
  props: {
    initial: String, fileName: String, files: Array, params: String, schema: String, selected: String
  },
  emits: ['close', 'apply'],
  setup(props, { emit }) {
    const modal = ref(null);
    const tab = ref(props.initial);
    const draft = ref({params:props.params, schema:props.schema});
    const bindingId = ref(props.selected);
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
      else if (values.source_file === bindingId.value) delete values.source_file;
      bindingId.value = id;
      draft.value.params = JSON.stringify(values,null,2);
    }
    function apply() {
      for (const key of ['params','schema']) {
        if (checks.value[key].error) { tab.value = key; return; }
      }
      emit('apply',{...draft.value,selected:bindingId.value,insert:insert.value});
    }
    onMounted(() => modal.value.showModal());
    return { modal, tab, draft, bindingId, insert, available, checks, current, format, bind, apply, emit };
  }
};
