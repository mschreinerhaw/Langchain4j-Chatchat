import { computed, onMounted, ref } from "vue";
import { ArrowLeft, ChevronRight, CodeXml, Copy, KeyRound, LayoutPanelTop, PanelTop, Plus, Settings2, ShieldCheck, X } from "@lucide/vue";
import { apiRequest } from "../../services/api";
import AppConfirmDialog from "../../components/AppConfirmDialog.vue";
import { useAppConfirmation } from "../utils/useAppConfirmation";
import "../../styles/components/open-page-manager.css";

const path = "/enterprise/open-pages";
const workspaceLabels = { zhice: "智能对话", business: "业务工作空间" };
const permissionLabels = {
  "account:self:read": "读取当前账户",
  workspace: "工作空间",
  "workspace:access": "访问工作空间",
  "workspace:api:access": "读取与配置工作空间",
  "workspace:zhice:access": "访问灵动智策工作空间",
  "workspace:business:access": "访问业务工作空间",
  "workspace:chat": "访问智能对话",
  "workspace:chat:interact": "提交对话和分析",
  "workspace:chat:conversation": "管理会话记录",
  "workspace:business:knowledge": "检索业务知识",
  "capability:data-science": "使用数据科学",
  "capability:data-science:images": "上传及分析图片",
  "capability:library": "访问资源库",
  "capability:mcp:query": "查询 MCP 数据",
};

export default {
  name: "OpenPageManager",
  components: { AppConfirmDialog, ArrowLeft, ChevronRight, CodeXml, Copy, KeyRound, LayoutPanelTop, PanelTop, Plus, Settings2, ShieldCheck, X },
  setup() {
    const { confirmation, confirmAction, settleConfirmation } = useAppConfirmation();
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
    const panel = ref("settings");
    const tenantLoading = ref(false);
    const copied = ref("");
    const copyNotice = ref("");
    const secretInput = ref(null);
    const appIdInput = ref(null);
    const tokenInput = ref(null);
    const portalInput = ref(null);
    const copyFields = { secret: secretInput, appId: appIdInput, token: tokenInput, portal: portalInput };
    const user = computed(() => users.value.find(item => item.id === draft.value?.userId));
    const roles = computed(() => {
      const now = Date.now();
      const assigned = new Set(user.value?.roleIds ?? []);
      return tenantRoles.value.map(role => {
        let unavailable = "";
        if (role.status?.toLowerCase() !== "enabled") unavailable = "已停用";
        else if (role.effectiveAt && Date.parse(role.effectiveAt) > now) unavailable = "尚未生效";
        else if (role.expiresAt && Date.parse(role.expiresAt) <= now) unavailable = "已到期";
        else if (user.value && !assigned.has(role.id)) unavailable = "未分配给当前用户";
        return { ...role, unavailable, selectable: Boolean(user.value) && !unavailable };
      });
    });
    const permissions = computed(() => allowed.value.filter(permission => user.value?.permissionCodes?.includes(permission)));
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
      tenantLoading.value = true;
      try {
        const query = "?tenantId=" + encodeURIComponent(id);
        const [accounts, allRoles] = await Promise.all([
          apiRequest("/enterprise/users" + query), apiRequest("/enterprise/roles" + query),
        ]);
        if (draft.value?.tenantId !== id) return;
        users.value = accounts.filter(item => !item.protectedAccount && item.status === "enabled");
        tenantRoles.value = allRoles;
      } finally {
        tenantLoading.value = false;
      }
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
        panel.value = "settings";
        selected.value = application;
        issued.value = "";
        copied.value = "";
        copyNotice.value = "";
        code.value = application?.code || "";
        draft.value = application ? editSettings(application.settings) : {
          name: "", workspace: "zhice", page: "chat",
          tenantId: (tenants.value.find(tenant => tenant.current) ?? tenants.value[0])?.id || "", userId: "",
          roleIds: [], permissionCodes: [], portalOrigin: "", ttlSeconds: 120, enabled: false,
          layout: { hideNavigation: true, hideSidebar: false, hideLogout: true },
        };
        await loadTenant(draft.value.tenantId);
      });
    }
    function editSettings(settings) {
      return { ...settings, roleIds: [...settings.roleIds], permissionCodes: [...settings.permissionCodes],
        layout: { ...settings.layout } };
    }
    function closeEditor() {
      draft.value = null;
      selected.value = null;
      issued.value = "";
      copied.value = "";
      copyNotice.value = "";
      error.value = "";
    }
    async function copyValue(key) {
      const field = copyFields[key].value;
      if (!field?.value) return;
      copied.value = "";
      let success = false;
      try {
        await navigator.clipboard.writeText(field.value);
        success = true;
      } catch {
        field.focus();
        field.select();
        try { success = document.execCommand?.("copy") === true; }
        catch { /* Keep the text selected for manual copy. */ }
      }
      copied.value = success ? key : "";
      copyNotice.value = success ? "已复制到剪贴板。" : "已选中文字，请使用系统复制快捷键。";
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
        draft.value = editSettings(selected.value.settings);
        if (!existing) panel.value = "integration";
        await reload();
      });
    }
    async function remove(application) {
      if (busy.value || !await confirmAction(
        "确定删除「" + application.settings.name + "」（" + application.code + "）的开放配置吗？原接入密钥和现有会话将失效。此操作不可撤销。",
        { title: "删除开放应用", confirmLabel: "确认删除", tone: "danger" }
      )) return;
      return run(async () => {
        const query = new URLSearchParams({ appId: application.appId, revision: application.revision });
        await apiRequest(path + "/" + encodeURIComponent(application.code) + "?" + query, { method: "DELETE" });
        applications.value = applications.value.filter(item => item.appId !== application.appId);
      });
    }
    function action(name) {
      return run(async () => {
        const result = await apiRequest(path + "/" + code.value + "/" + name, {
          method: "POST", body: JSON.stringify({ revision: selected.value.revision }),
        });
        selected.value = result.application || result;
        issued.value = result.appSecret || "";
        if (name === "disable") draft.value.enabled = false;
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
      panel, tenantLoading, copied, copyNotice, secretInput, appIdInput, tokenInput, portalInput,
      remove, confirmation, settleConfirmation,
      workspaceName: value => workspaceLabels[value] || value,
      permissionName: value => permissionLabels[value] || value,
      tokenExample, portalExample, edit, save, action, selectTenant, selectUser, closeEditor, copyValue };
  },
};
