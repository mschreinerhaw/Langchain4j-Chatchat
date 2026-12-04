import { computed, onMounted, ref } from "vue";
import { apiRequest } from "../../services/api";

export default {
  name: "ExternalIdentityBindings",
  props: {
    userId: { type: String, required: true },
    tenantId: { type: String, required: true },
    providerCode: { type: String, default: "" },
    availableProviders: { type: Array, default: null },
  },
  setup(props) {

    const base = "/enterprise/auth-management";
    const path = base + "/users/" + encodeURIComponent(props.userId) + "/bindings";
    const items = ref([]);
    const sources = ref([]);
    const blank = () => ({ id: null, code: props.providerCode, externalId: "", enabled: true });
    const draft = ref(blank());
    const busy = ref(false);
    const error = ref("");
    const loaded = ref(false);
    const sourceNames = computed(() => new Map(sources.value.map(item => [item.code, item.draft.name])));

    async function run(work) {
      busy.value = true;
      error.value = "";
      try {
        await work();
      } catch (exception) {
        error.value = exception.message;
      } finally {
        busy.value = false;
      }
    }

    async function reload() {
      const bindings = await apiRequest(path);
      items.value = props.providerCode ? bindings.filter(item => item.providerCode === props.providerCode) : bindings;
    }

    onMounted(() => run(async () => {
      const providers = props.availableProviders || (await apiRequest(base + "/settings")).providers;
      sources.value = providers.filter(item => item.tenantId === props.tenantId
        && (!props.providerCode || item.code === props.providerCode));
      await reload();
      loaded.value = true;
    }));

    function edit(item) {
      draft.value = { id: item.id, code: item.providerCode, externalId: item.externalUserId, enabled: item.enabled };
    }

    async function save() {
      if (!draft.value.code || !draft.value.externalId) {
        error.value = "请选择认证源并填写外部用户 ID";
        return;
      }
      await run(async () => {
        await apiRequest(path, { method: "PUT", body: JSON.stringify(draft.value) });
        draft.value = blank();
        await reload();
      });
    }

    async function remove(item) {
      if (!window.confirm("解除绑定会撤销该身份的本地会话。继续解绑？")) return;
      await run(async () => {
        await apiRequest(path + "/" + encodeURIComponent(item.id), { method: "DELETE" });
        if (draft.value.id === item.id) draft.value = blank();
        await reload();
      });
    }
    return { items, sources, draft, busy, error, loaded, sourceNames, blank, edit, save, remove };
  }
};
