import { onBeforeUnmount, onMounted, ref } from "vue";
import ExplorationDataTable from "../../components/ExplorationDataTable.vue";
import { apiRequest } from "../../services/api";

export default {
  name: "AssetDataPreview",
  components: { ExplorationDataTable },
  props: {
    assetId: { type: String, required: true },
    mode: { type: String, required: true },
    requestOptions: { type: Object, default: () => ({}) },
  },
  setup(props) {
    const busy = ref(false);
    const result = ref(null);
    const error = ref("");
    const page = ref(0);
    const cursors = [0];
    const controller = new AbortController();

    async function load(target) {
      busy.value = true;
      error.value = "";
      page.value = target;
      result.value = null;
      const id = encodeURIComponent(props.assetId);
      const path = props.mode === "rows" ? `/${id}/rows` : `/knowledge/${id}/text`;
      try {
        result.value = await apiRequest(`/data-science/user-assets${path}?cursor=${cursors[target]}`, {
          ...props.requestOptions,
          signal: controller.signal,
        });
      } catch (failure) {
        if (!controller.signal.aborted) error.value = failure.message || "读取数据失败。";
      } finally {
        busy.value = false;
      }
    }

    function next() {
      if (busy.value || result.value?.nextCursor == null) return;
      const target = page.value + 1;
      cursors[target] = result.value.nextCursor;
      load(target);
    }

    function previous() {
      if (!busy.value && page.value > 0) load(page.value - 1);
    }

    onMounted(() => load(0));
    onBeforeUnmount(() => controller.abort());
    return { busy, result, error, page, load, next, previous };
  },
};
