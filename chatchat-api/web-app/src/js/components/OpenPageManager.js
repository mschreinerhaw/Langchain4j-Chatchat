import { computed, onMounted, ref } from "vue";
import { apiRequest } from "../../services/api";

const path = "/enterprise/open-pages";

export default {
  name: "OpenPageManager",
  setup() {
    const applications = ref([]);
    const tenants = ref([]);
    const users = ref([]);
    const tenantRoles = ref([]);
    const allowed = ref([]);
    const draft = ref(null);
    const code = ref("");
    const selected = ref(null);
    const issued = ref("");
    const busy = ref(false);
    const error = ref("");
    const user = computed(() => users.value.find(item => item.id === draft.value?.userId));
    const roles = computed(() => tenantRoles.value.filter(role => user.value?.roleIds.includes(role.id)));
    const permissions = computed(() => allowed.value.filter(permission => user.value?.permissionCodes.includes(permission)));
    const platform = window.location.origin;
    const tokenExample = computed(() => [
      "POST " + platform + "/api/v1/open-pages/token",
      "Content-Type: application/json",
      JSON.stringify({ appId: selected.value?.appId, appSecret: "<后端保管的 App Secret>" }, null, 2),
      "响应数据", JSON.stringify({ token: "<短期访问 Token>", resumeToken: "<仅后端保存>", expiresAt: "<UTC 时间>" }, null, 2),
    ].join("\n"));
    const portalExample = computed(() => [
      '<iframe id="lingdong" title="灵动智策" src="' + platform + "/embed/" + code.value + '"></iframe>',
      "const frame = document.getElementById('lingdong');",
      "const platformOrigin = " + JSON.stringify(platform) + ";",
      "window.addEventListener('message', async ({ origin, source, data }) => {",
      "  if (origin !== platformOrigin || source !== frame.contentWindow ||",
      "      data?.providerCode !== " + JSON.stringify(code.value) + " || !/^[a-f0-9]{32}$/.test(data.nonce) ||",
      "      !['lingdong:login-ready', 'lingdong:refresh-required'].includes(data.type)) return;",
      "  const response = await fetch('/portal/api/lingdong-token', { method: 'POST' });",
      "  if (!response.ok) return;",
      "  const { token } = await response.json();",
      "  frame.contentWindow.postMessage({ type: 'lingdong:session-token',",
      "    providerCode: data.providerCode, nonce: data.nonce, token }, platformOrigin);",
      "});",
    ].join("\n"));

    async function run(operation) {
      busy.value = true;
      error.value = "";
      try { await operation(); }
      catch (failure) { error.value = failure.message || "开放应用操作失败"; }
      finally { busy.value = false; }
    }
    async function reload() {
      applications.value = await apiRequest(path);
    }
    async function loadTenant(id) {
      users.value = [];
      tenantRoles.value = [];
      if (!id) return;
      const query = "?tenantId=" + encodeURIComponent(id);
      const [accounts, allRoles] = await Promise.all([
        apiRequest("/enterprise/users" + query), apiRequest("/enterprise/roles" + query),
      ]);
      if (draft.value?.tenantId !== id) return;
      users.value = accounts.filter(item => !item.protectedAccount && item.status === "enabled");
      tenantRoles.value = allRoles;
    }
    function selectUser() {
      draft.value.roleIds = [];
      draft.value.permissionCodes = [];
    }
    function selectTenant() {
      draft.value.userId = "";
      selectUser();
      return run(() => loadTenant(draft.value.tenantId));
    }
    function edit(application = null) {
      return run(async () => {
        selected.value = application;
        issued.value = "";
        code.value = application?.code || "";
        draft.value = application ? structuredClone(JSON.parse(JSON.stringify(application.settings))) : {
          name: "", workspace: "zhice", page: "chat", tenantId: tenants.value[0]?.id || "", userId: "",
          roleIds: [], permissionCodes: [], portalOrigin: "", ttlSeconds: 120, enabled: false,
          layout: { hideNavigation: true, hideSidebar: false, hideLogout: true },
        };
        await loadTenant(draft.value.tenantId);
      });
    }
    function save() {
      return run(async () => {
        const settings = { ...draft.value, page: draft.value.workspace === "business" ? "businessHome" : "chat" };
        const existing = selected.value;
        const result = await apiRequest(existing ? path + "/" + code.value : path, {
          method: existing ? "PUT" : "POST",
          body: JSON.stringify(existing ? { revision: existing.revision, settings } : { code: code.value, settings }),
        });
        selected.value = result.application || result;
        issued.value = result.appSecret || "";
        draft.value = { ...settings };
        await reload();
      });
    }
    function action(name) {
      return run(async () => {
        const result = await apiRequest(path + "/" + code.value + "/" + name, {
          method: "POST", body: JSON.stringify({ revision: selected.value.revision }),
        });
        selected.value = result.application || result;
        issued.value = result.appSecret || "";
        await reload();
      });
    }
    onMounted(() => run(async () => {
      const [, availableTenants, availablePermissions] = await Promise.all([
        reload(), apiRequest("/enterprise/auth-management/tenants"), apiRequest(path + "/permissions"),
      ]);
      tenants.value = availableTenants;
      allowed.value = availablePermissions;
    }));
    return { applications, tenants, users, draft, code, selected, issued, busy, error, roles, permissions,
      tokenExample, portalExample, edit, save, action, selectTenant, selectUser };
  },
};
