import { UsersRound } from "@lucide/vue";
import { computed, ref } from "vue";
import ExternalIdentityBindings from "../../components/ExternalIdentityBindings.vue";
import { apiRequest } from "../../services/api";

export default {
  name: "ExternalAccountMapping",
  components: { ExternalIdentityBindings, UsersRound },
  props: { providers: { type: Array, required: true } },
  setup(props) {
    const code = ref("");
    const source = computed(() => props.providers.find(provider => provider.code === code.value));
    const query = ref("");
    const submitted = ref("");
    const page = ref(0);
    const accounts = ref(null);
    const selected = ref(null);
    const busy = ref(false);
    const error = ref("");

    async function search(targetPage = 0, lookup = query.value) {
      if (!source.value || busy.value) return;
      busy.value = true;
      error.value = "";
      try {
        const params = new URLSearchParams({ tenantId: source.value.tenantId, query: lookup, page: targetPage });
        accounts.value = await apiRequest("/enterprise/auth-management/users?" + params);
        page.value = targetPage;
        submitted.value = lookup;
      } catch (exception) {
        error.value = exception.message;
      } finally {
        busy.value = false;
      }
    }

    function selectSource() {
      selected.value = null;
      accounts.value = null;
      query.value = "";
      error.value = "";
      search();
    }

    return { code, source, query, submitted, page, accounts, selected, busy, error, search, selectSource };
  }
};
