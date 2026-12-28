import { computed, onMounted, ref, watch } from "vue";
import { apiRequest } from "../../services/api.js";
import "../../styles/pages/permission-workspace.css";

export default {
  setup() {
    const endpoint = "/permission-center/report-exports";
    const tab = ref("settings");
    const policy = ref(null);
    const roles = ref([]);
    const roleQuery = ref("");
    const rolePage = ref(1);
    const rolesPerPage = 20;
    const filteredRoles = computed(() => {
      const keyword = roleQuery.value.trim().toLowerCase();
      return roles.value.filter((role) => role.name.toLowerCase().includes(keyword));
    });
    const rolePageCount = computed(() => Math.max(1, Math.ceil(filteredRoles.value.length / rolesPerPage)));
    const visibleRoles = computed(() => {
      const offset = (rolePage.value - 1) * rolesPerPage;
      return filteredRoles.value.slice(offset, offset + rolesPerPage);
    });
    watch(roleQuery, () => { rolePage.value = 1; });
    watch(rolePageCount, (count) => { rolePage.value = Math.min(rolePage.value, count); });
    const audit = ref({ items: [], total: 0, pages: 0 });
    const page = ref(1);
    const busy = ref(false);
    const error = ref("");
    const success = ref("");

    async function request(operation) {
      busy.value = true;
      error.value = success.value = "";
      try { await operation(); }
      catch (failure) { error.value = failure.message; }
      finally { busy.value = false; }
    }

    function loadSettings() {
      return request(async () => {
        const result = await apiRequest(endpoint);
        policy.value = result.policy;
        roles.value = result.roles;
      });
    }

    function save() {
      return request(async () => {
        policy.value = await apiRequest(endpoint, { method: "PUT", body: JSON.stringify(policy.value) });
        success.value = "报告导出设置已保存";
      });
    }

    function loadAudit(next) {
      return request(async () => {
        audit.value = await apiRequest(`${endpoint}/audits?page=${next}`);
        page.value = next;
      });
    }

    function select(next) {
      tab.value = next;
      if (next === "audit") return loadAudit(1);
      return loadSettings();
    }

    const actions = { "policy-change": "修改设置", "file-download": "下载成果文件", pdf: "导出 PDF" };
    const results = { success: "成功", authorized: "已授权", denied: "已拒绝", failure: "失败" };
    const reasons = { ROLE_NOT_ALLOWED: "角色未授权", POLICY_CHANGED: "导出规则已更新", RENDER_FAILED: "PDF 生成失败" };
    const formatDetail = value => reasons[value] || (value || "—").replace(/^policyVersion=(\d+)$/, "策略版本 v$1");
    const shortId = id => id.length > 18 ? id.slice(0, 8) + "…" + id.slice(-6) : id;
    const time = new Intl.DateTimeFormat("sv-SE", { dateStyle: "short", timeStyle: "medium" });
    function formatTime(value) {
      const date = new Date(value);
      return value != null && Number.isFinite(date.getTime()) ? time.format(date) : "—";
    }
    const copied = ref({});
    async function copyId(row) {
      try {
        await navigator.clipboard.writeText(row.resourceId);
        copied.value = { id: row.id, message: "已复制" };
      } catch {
        copied.value = { id: row.id, message: "请手动复制上方标识" };
      }
    }
    onMounted(loadSettings);
    return {
      tab, policy, roles, roleQuery, rolePage, rolePageCount, filteredRoles, visibleRoles,
      actions, results, formatDetail, shortId, formatTime, copyId, copied,
      audit, page, busy, error, success, save, loadAudit, select,
    };
  }
};
